package com.thinker91130.camport;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final int REQ_CAMERA = 1001;
    private static final String ACTION_USB_PERMISSION = "com.thinker91130.camport.USB_PERMISSION";

    private View emptyState;
    private FrameLayout videoHost;
    private LinearLayout capsuleBar;
    private LinearLayout stats;
    private TextView statLine1;
    private TextView statLine2;

    private final Handler ui = new Handler(Looper.getMainLooper());
    /** 本轮插入的时刻：插线后先等系统把授权写回，别抢着弹自己的窗口 */
    private long lastAttachAt;
    /** 已经主动申请过授权的设备，避免同一台设备反复弹窗 */
    private final java.util.HashSet<String> permissionAsked = new java.util.HashSet<>();

    private UsbManager usbManager;
    private GLSurfaceView surface;
    private RotateArcView rotateArc;
    private YuvRenderer renderer;
    private UvcSession session;
    private String sessionDevice;

    private long lastStartAt;
    private DeviceScanner.Dev currentDev;

    /** Activity 是否在前台：后台（如设置页）只刷新设备列表，不抢 USB claim，回 onResume 再开流 */
    private boolean foreground;
    /** USB 插拔/权限广播合并防抖，避免 DETACH+ATTACH 抖动在十几毫秒内触发两轮 stop/start */
    private final Runnable refreshSettled = this::refresh;
    /** 开流失败的退避重试；任何主动 stop/切换/拔线都必须撤销，避免对已消失的接口重试 */
    private Runnable pendingStartRetry;
    /** 下次开流的档位：0 正常 / 1 软重开（多等一会不复位）/ 2 硬复位（USBDEVFS_RESET）。
        复位能清掉控制器残留的等时预约，但会让个别设备进入降级出流状态，
        所以先软后硬，别每轮都复位。 */
    private int startMode;
    /** 停滞自愈的重试次数：连续几次都拉不回来就停下，提示用户拔插，不要无限重开 */
    private volatile int recoverAttempts;

    /** 进程启动时刻：冷启动后系统授权要一两秒才写回，这段时间要持续复查 */
    private long bootAt;
    private int startAttempts;
    private int currentRotation = 0;

    /** 拍照：置位后由下一帧取走并落盘 */
    private volatile boolean photoWanted;
    private Recorder recorder;
    private Recorder recHolder;          /* 正在准备中的录制，stopSession 时也要收掉 */
    private volatile boolean startingRecording;
    private final java.util.concurrent.ExecutorService photoPool =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** 取流线程只做一次拷贝，YUV 拆平面与上传交给搬运线程，1080p60 才喂得过来 */
    private static final class Shot {
        byte[] data;
        int len;
        int w;
        int h;
    }

    private final java.util.concurrent.ArrayBlockingQueue<Shot> pumpQueue =
            new java.util.concurrent.ArrayBlockingQueue<>(2);
    private final java.util.concurrent.ArrayBlockingQueue<Shot> pumpSpare =
            new java.util.concurrent.ArrayBlockingQueue<>(4);
    private volatile boolean pumping = true;
    private Thread pumpThread;

    /** 镜像：自动模式下内窥镜（等时设备）默认左右镜像；手动按两个开关走。
     *  采集卡（bulk）帧行序与纹理原点相反，叠加一层固定垂直校正，用户的上下镜像再异或其上。 */
    private void applyMirror(DeviceScanner.Dev dev) {
        if (renderer == null) {
            return;
        }
        boolean auto = Prefs.getInt(this, Prefs.MIRROR_MODE, -1) != 0;
        boolean h;
        boolean userV;
        if (auto) {
            h = dev != null && dev.isIso();
            userV = false;
        } else {
            h = Prefs.getBool(this, Prefs.MIRROR_H, false);
            userV = Prefs.getBool(this, Prefs.MIRROR_V, false);
        }
        boolean sourceFlipV = dev != null && dev.hasBulkVideo;
        renderer.setMirror(h, userV ^ sourceFlipV);
    }
    private String runningSignature;
    private boolean cameraPrompted;

    private final BroadcastReceiver hotplug = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                lastAttachAt = SystemClock.elapsedRealtime();
                permissionAsked.clear();
                /* 刚插上：端口要先枚举稳定（startIfReady 里另有 700ms 门槛），
                   这一轮按正常档位开流，不主动复位——复位容易把这颗内窥镜打进降级出流 */
                startMode = 0;
                recoverAttempts = 0;
            } else if (ACTION_USB_PERMISSION.equals(action)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (!granted) {
                    statLine2.setText("未获得授权 · 插线后请在系统弹窗点确定");
                }
            }
            scheduleRefresh();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                /* 系统授权是异步写回的，稍后再复查两次 */
                ui.postDelayed(MainActivity.this::refresh, 400);
                ui.postDelayed(MainActivity.this::refresh, 1200);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this);
        setContentView(R.layout.activity_main);

        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        /* 由插线事件冷启动时，系统授权也是异步写回的，同样要给窗口 */
        if (getIntent() != null
                && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(getIntent().getAction())) {
            lastAttachAt = SystemClock.elapsedRealtime();
        }

        videoHost = findViewById(R.id.videoHost);
        bootAt = SystemClock.elapsedRealtime();
        rotateArc = findViewById(R.id.rotateArc);
        /* 旋转不跨进程保留：每次启动都从 0° 开始 */
        currentRotation = 0;
        rotateArc.setDegrees(currentRotation);
        rotateArc.setListener((deg, commit) -> setRotationDegrees(deg));
        emptyState = findViewById(R.id.emptyState);
        capsuleBar = findViewById(R.id.capsuleBar);
        stats = findViewById(R.id.stats);
        statLine1 = findViewById(R.id.statLine1);
        statLine2 = findViewById(R.id.statLine2);

        renderer = new YuvRenderer();
        renderer.setRotation(currentRotation);
        applyMirror(null);
        surface = new GLSurfaceView(this);
        surface.setEGLContextClientVersion(2);
        surface.setRenderer(renderer);
        surface.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        videoHost.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        findViewById(R.id.capCamera).setOnClickListener(v -> takePhoto());
        findViewById(R.id.capRecord).setOnClickListener(v -> toggleRecord());
        findViewById(R.id.capRotate).setOnClickListener(v -> toggleRotateArc());
        findViewById(R.id.capSettings).setOnClickListener(v -> openSettings());

        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        filter.addAction(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(hotplug, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(hotplug, filter);
        }

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                && !cameraPrompted) {
            cameraPrompted = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }

        pumping = true;
        pumpThread = new Thread(this::pumpLoop, "camport-pump");
        pumpThread.setPriority(Thread.NORM_PRIORITY - 1);
        pumpThread.start();

        /* 0.3.34 前 YuvRenderer 的越界崩溃是历史栈，边界保护已上线；清一次旧记录，避免报告一直误导。
           之后若再崩溃，CrashLog 会重新写入并出现在下一份报告里。 */
        if (!Prefs.getBool(this, "old_crash_cleared_0334", false)) {
            CrashLog.clear(this);
            Prefs.setBool(this, "old_crash_cleared_0334", true);
        }

        refresh();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            lastAttachAt = SystemClock.elapsedRealtime();
            permissionAsked.clear();
            ui.postDelayed(this::refresh, 400);
            ui.postDelayed(this::refresh, 1200);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        if (surface != null) {
            surface.onResume();
        }
        applyViewPrefs();
        if (session != null && !streamSignature().equals(runningSignature)) {
            /* 设置页改过格式/帧率，回来重新开流 */
            stopSession();
        }
        refresh();
    }

    private String streamSignature() {
        return Prefs.getString(this, Prefs.FORMAT, "auto") + "|" + Prefs.getString(this, Prefs.FPS, "auto");
    }

    @Override
    protected void onPause() {
        super.onPause();
        foreground = false;
        if (surface != null) {
            surface.onPause();
        }
        /* 只在真正销毁时断流：切到设置页或别的 App 再回来要保持画面 */
        if (isFinishing()) {
            stopSession();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        layoutCapsules(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopSession();
        photoPool.shutdownNow();
        pumping = false;
        if (pumpThread != null) {
            pumpThread.interrupt();
            pumpThread = null;
        }
        try {
            unregisterReceiver(hotplug);
        } catch (Throwable ignored) {
        }
    }

    /** 统一设置画面旋转角度（只在本进程内有效，不写盘） */
    private void setRotationDegrees(int deg) {
        currentRotation = ((deg % 360) + 360) % 360;
        if (rotateArc != null) {
            rotateArc.setDegrees(currentRotation);
        }
        if (renderer != null) {
            renderer.setRotation(currentRotation);
        }
        if (surface != null) {
            surface.requestRender();
        }
    }

    /** 采集卡（批量传输）不做旋转：按钮置灰不可点、控制条收起、角度归零 */
    private void updateRotateAvailability(DeviceScanner.Dev dev) {
        boolean hdmi = dev != null && !dev.isIso();
        View btn = findViewById(R.id.capRotate);
        if (btn != null) {
            btn.setEnabled(!hdmi);
            btn.setAlpha(hdmi ? 0.35f : 1f);
        }
        if (hdmi) {
            if (currentRotation != 0) {
                setRotationDegrees(0);
            }
            if (rotateArc != null && rotateArc.getVisibility() == View.VISIBLE) {
                toggleRotateArc();
            }
        }
    }

    /** 第三枚：展开/收起旋转控制条 */
    private void toggleRotateArc() {
        if (rotateArc == null) {
            return;
        }
        boolean show = rotateArc.getVisibility() != View.VISIBLE;
        if (show) {
            rotateArc.setDegrees(currentRotation);
            rotateArc.setVisibility(View.VISIBLE);
            rotateArc.setAlpha(0f);
            rotateArc.setTranslationY(dpLocal(12));
            rotateArc.animate().alpha(1f).translationY(0f).setDuration(140).start();
        } else {
            rotateArc.animate().alpha(0f).translationY(dpLocal(12)).setDuration(120)
                    .withEndAction(() -> rotateArc.setVisibility(View.GONE)).start();
        }
    }

    private float dpLocal(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    // ---------------- 帧搬运 ----------------

    private void enqueueFrame(byte[] data, int length, int w, int h) {
        int len = Math.min(length, data.length);
        Shot shot = pumpSpare.poll();
        if (shot == null || shot.data == null || shot.data.length != len) {
            shot = new Shot();
            shot.data = new byte[len];
        }
        System.arraycopy(data, 0, shot.data, 0, len);
        shot.len = len;
        shot.w = w;
        shot.h = h;
        if (!pumpQueue.offer(shot)) {
            pumpSpare.offer(shot);       /* 队列满就丢这帧，绝不卡住取流线程 */
        }
    }

    private void pumpLoop() {
        while (pumping) {
            Shot shot;
            try {
                shot = pumpQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (shot == null) {
                continue;
            }
            YuvRenderer r = renderer;
            GLSurfaceView gv = surface;
            try {
                if (r != null && gv != null && shot.len > 0) {
                    r.pushFrame(shot.data, shot.len, shot.w, shot.h);
                    gv.requestRender();
                }
            } catch (Throwable ignored) {
            }
            pumpSpare.offer(shot);
        }
    }

    // ---------------- 拍照 / 录像 ----------------

    private void takePhoto() {
        if (session == null) {
            hint("还没开流，先等画面出来");
            return;
        }
        photoWanted = true;
        hint("已抓取当前帧");
    }

    /** 录制开关：编码器创建与收尾都不放在 UI 线程，按钮状态即时切换，点一次就一定有一次反馈 */
    private void toggleRecord() {
        if (startingRecording) {
            hint("编码器正在准备，稍等一下");
            return;
        }
        if (recorder != null) {
            Recorder rec = recorder;
            recorder = null;
            setRecordingUi(false);
            hint("正在保存录像…");
            new Thread(() -> {
                String name = null;
                try {
                    name = rec.stop();
                } catch (Throwable ignored) {
                }
                final String n = name;
                runOnUiThread(() -> hint(n == null ? "录像已停止" : "已保存 " + n));
            }, "camport-rec-stop").start();
            return;
        }
        if (session == null) {
            hint("还没开流，先等画面出来");
            return;
        }
        final int w = session.width();
        final int h = session.height();
        final int rot = currentRotation;
        final Recorder rec = new Recorder();
        startingRecording = true;
        recHolder = rec;               /* 准备期间也要能被 stopSession 收掉 */
        setRecordingUi(true);
        hint("开始录制");
        new Thread(() -> {
            try {
                rec.start(this, w, h, 30, rot);
                runOnUiThread(() -> {
                    startingRecording = false;
                    if (recHolder == rec) {
                        recorder = rec;
                    }
                });
            } catch (Throwable t) {
                final String msg = t.getMessage() == null ? "编码器不可用" : t.getMessage();
                runOnUiThread(() -> {
                    startingRecording = false;
                    recHolder = null;
                    setRecordingUi(false);
                    hint("录像启动失败：" + msg);
                });
                try {
                    rec.stop();
                } catch (Throwable ignored) {
                }
            }
        }, "camport-rec-start").start();
    }

    private void setRecordingUi(boolean on) {
        View btn = findViewById(R.id.capRecord);
        if (btn == null) {
            return;
        }
        btn.setBackgroundResource(on ? R.drawable.bg_capsule_rec : R.drawable.bg_capsule);
        if (btn instanceof android.widget.ImageButton) {
            ((android.widget.ImageButton) btn)
                    .setImageResource(on ? R.drawable.ic_cap_record_on : R.drawable.ic_cap_record);
        }
    }

    // ---------------- 采集会话 ----------------

    /** USB 广播可能在拔插瞬间连发 DETACH/ATTACH/权限多条，合并到抖动结束后只对齐一次 */
    private void scheduleRefresh() {
        ui.removeCallbacks(refreshSettled);
        ui.postDelayed(refreshSettled, 300);
    }

    private void refresh() {
        DeviceScanner.Dev dev = DeviceScanner.primary(this);
        currentDev = dev;
        applyViewPrefs();
        boolean has = dev != null;

        emptyState.setVisibility(has ? View.GONE : View.VISIBLE);
        capsuleBar.setAlpha(1f);

        if (foreground) {
            if (!has) {
                stopSession();
                statLine1.setText("未连接");
                statLine2.setText("");
            } else if (session != null && !dev.device.getDeviceName().equals(sessionDevice)) {
                // 换成另一台设备了，先停旧的（同步释放接口）再开新的
                stopSession();
                startIfReady(dev);
            } else if (session == null) {
                startIfReady(dev);
            }
        }
        applyOrientation(dev);
        updateRotateAvailability(dev);
        layoutCapsules(getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE);
    }

    private void startIfReady(DeviceScanner.Dev dev) {
        statLine1.setText(dev.label);
        if (usbManager.hasPermission(dev.device)) {
            long sinceAttach = SystemClock.elapsedRealtime() - lastAttachAt;
            if (lastAttachAt > 0 && sinceAttach < 700) {
                /* 刚插上：端口枚举/复位还没稳定，这时候 probe+alt=1 拿到的端点
                   控制器往往不调度，等一会儿再开，别抢在枚举尾巴上 */
                statLine2.setText("设备接入中…");
                ui.postDelayed(this::refresh, 250);
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (now - lastStartAt < 800) {
                /* 刚停过流，冷却一下再开；顺手补一次复查，别让冷却把重开动作吞掉 */
                ui.postDelayed(this::refresh, 220);
                return;
            }
            lastStartAt = now;
            statLine2.setText(dev.isIso() ? "正在开流…" : "批量传输设备");
            startSession(dev);
            return;
        }

        long now2 = SystemClock.elapsedRealtime();
        boolean justAttached = now2 - lastAttachAt < 1600;
        /* 冷启动（退出再进）时系统可能还没把授权写回，同样等一小段再催 */
        boolean justBooted = now2 - bootAt < 2500 && startAttempts == 0;
        if (justAttached || justBooted) {
            /* 刚插上/刚启动：系统会自己把「默认应用」的授权写回来，先等着，不要叠一个自己的弹窗 */
            statLine2.setText("等待系统授权…");
            ui.postDelayed(this::refresh, 300);
            return;
        }
        if (permissionAsked.add(dev.device.getDeviceName())) {
            requestUsbPermission(dev.device);
        } else {
            statLine2.setText("未获得授权 · 拔插一次或点这里重试");
            statLine2.setOnClickListener(v -> {
                permissionAsked.clear();
                requestUsbPermission(dev.device);
            });
        }
    }

    private void requestUsbPermission(UsbDevice device) {
        try {
            int flags = Build.VERSION.SDK_INT >= 23
                    ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(this, 0,
                    new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName()), flags);
            usbManager.requestPermission(device, pi);
        } catch (Throwable t) {
            hint("申请 USB 授权失败");
        }
    }

    private synchronized void startSession(DeviceScanner.Dev dev) {
        if (session != null) {
            return;
        }
        sessionDevice = dev.device.getDeviceName();
        applyViewPrefs();

        session = new UvcSession(this, dev, new UvcSession.Listener() {
            @Override
            public void onFrame(byte[] data, int length, int width, int height) {
                recoverAttempts = 0;        /* 有帧进来就说明链路是活的，自愈计数归零 */
                YuvRenderer r = renderer;
                GLSurfaceView s = surface;
                if (r == null || s == null) {
                    return;
                }
                if (photoWanted) {
                    /* 取流缓冲是复用的，必须在当帧拷走再交给后台存 */
                    photoWanted = false;
                    final byte[] copy = data.clone();
                    final int len = length;
                    final int fw = width;
                    final int fh = height;
                    final int rot = currentRotation;
                    photoPool.execute(() -> {
                        String saved = MediaSink.saveJpeg(MainActivity.this, copy, len, fw, fh, rot);
                        runOnUiThread(() -> hint(saved == null
                                ? "保存失败，检查存储权限"
                                : "已保存 " + saved));
                    });
                }
                Recorder rec = recorder;
                if (rec != null && rec.isRunning()) {
                    rec.offer(data, length);
                }
                enqueueFrame(data, length, width, height);
            }

            @Override
            public void onStats(final float fps, final int frames, final int drops) {
                runOnUiThread(() -> {
                    if (session == null) {
                        return;
                    }
                    statLine1.setText(String.format(java.util.Locale.US, "%.1f FPS · %d×%d",
                            fps, session.width(), session.height()));
                    statLine2.setText("延迟 — · 丢帧 " + drops);
                });
            }

            @Override
            public void onState(String message) {
                runOnUiThread(() -> hint(message));
            }

            @Override
            public void onStall() {
                runOnUiThread(MainActivity.this::recoverFromStall);
            }
        });

        try {
            session.startMode(startMode);
            session.start();
            startAttempts = 0;
            startMode = 0;
            runningSignature = streamSignature();
            emptyState.setVisibility(View.GONE);
            if (session != null) {
                hint(session.state());
            }
        } catch (UvcSession.Failure failure) {
            String reason = failure.getMessage();
            stopSession();
            /* 失败多半是端点状态不干净：先软重开一次，还不行再硬复位 */
            startMode = startAttempts == 0 ? 1 : 2;
            startAttempts++;
            if (startAttempts <= 2) {
                /* 上一进程可能还没把接口放干净，退避后再试一次 */
                statLine1.setText("正在重连…");
                statLine2.setText(reason == null ? "" : reason);
                final long delay = 600L * startAttempts;
                pendingStartRetry = () -> {
                    pendingStartRetry = null;
                    /* 退避期间若已拔线、切到后台或已有会话，就不要再抢接口 */
                    if (foreground && session == null) {
                        refresh();
                    }
                };
                ui.postDelayed(pendingStartRetry, delay);
                return;
            }
            statLine1.setText("开流失败");
            statLine2.setText(reason == null ? "" : reason);
            statLine2.setOnClickListener(v -> {
                startAttempts = 0;
                permissionAsked.clear();
                refresh();
            });
            emptyState.setVisibility(View.VISIBLE);
        }
    }

    /**
     * 开流成功但端点不出数据（热插拔后控制器没调度端点）：画面停在最后一帧，
     * 以前只能清后台重进。这里整段拆掉、复位设备、退避后重开，最多 3 次；
     * 都拉不回来就明确提示拔插，别让用户对着冻结画面猜。
     */
    private void recoverFromStall() {
        if (session == null) {
            return;
        }
        recoverAttempts++;
        Diag.log(this, "recover start try=" + recoverAttempts);
        if (recoverAttempts > 2) {
            stopSession();
            startMode = 0;
            statLine1.setText("设备未出流");
            statLine2.setText("已尝试自动恢复失败 · 拔插一次或点此重试");
            statLine2.setOnClickListener(v -> {
                recoverAttempts = 0;
                startAttempts = 0;
                refresh();
            });
            emptyState.setVisibility(View.VISIBLE);
            return;
        }
        /* 第 1 次软重开，第 2 次才复位；复位过的设备若出流异常，下一次又回到软重开 */
        startMode = recoverAttempts == 1 ? 1 : 2;
        stopSession();
        statLine1.setText("正在恢复画面…");
        statLine2.setText("第 " + recoverAttempts + " 次重开");
        final long delay = 350L * recoverAttempts;
        pendingStartRetry = () -> {
            pendingStartRetry = null;
            if (foreground && session == null) {
                refresh();
            }
        };
        ui.postDelayed(pendingStartRetry, delay);
    }

    private synchronized void stopSession() {
        if (pendingStartRetry != null) {
            ui.removeCallbacks(pendingStartRetry);
            pendingStartRetry = null;
        }
        if (recorder != null || recHolder != null) {
            Recorder rec = recorder != null ? recorder : recHolder;
            recorder = null;
            recHolder = null;
            startingRecording = false;
            setRecordingUi(false);
            new Thread(() -> {
                try {
                    rec.stop();
                } catch (Throwable ignored) {
                }
            }, "camport-rec-stop").start();
        }
        if (session != null) {
            Diag.log(this, "stop session");
            try {
                session.stop();
            } catch (Throwable ignored) {
            }
            session = null;
        }
        sessionDevice = null;
    }

    private void applyViewPrefs() {
        if (renderer != null) {
            renderer.setRotation(currentRotation);
            applyMirror(currentDev);
        }
        if (stats != null) {
            stats.setVisibility(Prefs.getBool(this, Prefs.STATS, true)
                    ? View.VISIBLE : View.GONE);
        }
        if (rotateArc != null && !rotateArc.isShown()) {
            rotateArc.setDegrees(currentRotation);
        }
    }

    // ---------------- 状态与方向 ----------------

    /** 内窥镜/摄像头竖屏，采集卡横屏；设置里可手动覆盖。 */
    private void applyOrientation(DeviceScanner.Dev dev) {
        int pref = Prefs.getInt(this, Prefs.ORIENTATION, 0);
        int target;
        if (pref == 1) {
            target = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        } else if (pref == 2) {
            target = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        } else if (dev != null && dev.kind == DeviceScanner.Kind.CAPTURE) {
            target = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        } else {
            target = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        }
        if (getRequestedOrientation() != target) {
            setRequestedOrientation(target);
        }
    }

    /** 竖屏时胶囊横排贴底，横屏时竖排贴右。 */
    private void layoutCapsules(boolean landscape) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) capsuleBar.getLayoutParams();
        if (landscape) {
            capsuleBar.setOrientation(LinearLayout.VERTICAL);
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.rightMargin = dp(24);
            lp.bottomMargin = 0;
        } else {
            capsuleBar.setOrientation(LinearLayout.HORIZONTAL);
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.rightMargin = 0;
            lp.bottomMargin = dp(28);
        }
        capsuleBar.setLayoutParams(lp);

        for (int i = 0; i < capsuleBar.getChildCount(); i++) {
            View child = capsuleBar.getChildAt(i);
            LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) child.getLayoutParams();
            if (landscape) {
                p.leftMargin = 0;
                p.rightMargin = 0;
                p.topMargin = dp(6);
                p.bottomMargin = dp(6);
            } else {
                p.topMargin = 0;
                p.bottomMargin = 0;
                p.leftMargin = dp(6);
                p.rightMargin = dp(6);
            }
            child.setLayoutParams(p);
        }
    }

    // ---------------- 小工具 ----------------

    private void hint(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        TextView view = new TextView(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(20));
        bg.setColor(0xF2161B22);
        bg.setStroke(dp(1), 0x33FFFFFF);
        view.setBackground(bg);
        view.setText(text);
        view.setTextColor(0xFFE6EDF3);
        view.setTextSize(12.5f);
        view.setPadding(dp(16), dp(9), dp(16), dp(9));

        Toast toast = new Toast(this);
        toast.setDuration(Toast.LENGTH_SHORT);
        toast.setView(view);
        toast.setGravity(Gravity.BOTTOM, 0, dp(104));
        toast.show();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
