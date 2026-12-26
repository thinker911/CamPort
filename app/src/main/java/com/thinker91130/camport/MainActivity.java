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
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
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

    /** 进程启动时刻：冷启动后系统授权要一两秒才写回，这段时间要持续复查 */
    private long bootAt;
    private int startAttempts;
    private int currentRotation = 0;

    /** 下一次开流先做设备级复位（仅等时）；失败/停滞重开时置位 */
    private boolean needReset;
    /** 停滞自愈次数上限；有帧进来归零 */
    private int recoverAttempts;
    /** 出帧后停摆时「流级重启」的次数上限；只有连续出帧足够久才归零 */
    private int muteRestarts;
    /** 自恢复后连续收到的帧数：太少说明只是闪一下，不重置重试计数 */
    private int framesSinceRecover;
    private Runnable pendingStartRetry;
    private boolean foreground = true;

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
            } else if (ACTION_USB_PERMISSION.equals(action)) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (!granted) {
                    statLine2.setText("未获得授权 · 插线后请在系统弹窗点确定");
                }
            }
            refresh();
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
        applyViewPrefs();
        applyStatusBarMode(currentDev);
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
        /* 只在真正销毁时断流：切到设置页或别的 App 再回来要保持画面 */
        if (isFinishing()) {
            foreground = false;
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
            /* 预览优先显示最新帧：队列满时淘汰最旧帧，避免越积越延迟。 */
            Shot stale = pumpQueue.poll();
            if (stale != null) {
                pumpSpare.offer(stale);
            }
            if (!pumpQueue.offer(shot)) {
                pumpSpare.offer(shot);
            }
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

    private void refresh() {
        DeviceScanner.Dev dev = DeviceScanner.primary(this);
        currentDev = dev;
        applyViewPrefs();
        boolean has = dev != null;

        emptyState.setVisibility(has ? View.GONE : View.VISIBLE);
        capsuleBar.setAlpha(1f);

        if (!has) {
            stopSession();
            statLine1.setText("未连接");
            statLine2.setText("");
        } else if (session != null && !dev.device.getDeviceName().equals(sessionDevice)) {
            // 换成另一台设备了，先停旧的再开新的
            stopSession();
            startIfReady(dev);
        } else if (session == null) {
            startIfReady(dev);
        }
        applyOrientation(dev);
        updateRotateAvailability(dev);
        layoutCapsules(getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE);
    }

    private void startIfReady(DeviceScanner.Dev dev) {
        statLine1.setText(dev.label);
        if (usbManager.hasPermission(dev.device)) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastStartAt < 800) {
                return;         /* 刚停过流，冷却一下再开 */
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
                if (framesSinceRecover < Integer.MAX_VALUE) {
                    framesSinceRecover++;
                }
                /* 只闪一两帧就停摆的不该把重试计数清零，否则会无限重开；
                   连续出帧超过 25 帧才算链路真的恢复了 */
                if (framesSinceRecover > 25) {
                    recoverAttempts = 0;
                    muteRestarts = 0;
                }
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

            @Override
            public void onMute() {
                runOnUiThread(MainActivity.this::restartStream);
            }
        });

        session.setNeedReset(needReset);
        framesSinceRecover = 0;
        muteRestarts = 0;
        try {
            session.start();
            needReset = false;
            startAttempts = 0;
            runningSignature = streamSignature();
            emptyState.setVisibility(View.GONE);
            if (session != null) {
                hint(session.state());
                Diag.snapshotSession(true, dev.label, kindLabel(dev), session.width(),
                        session.height(), session.state(), startAttempts);
            }
        } catch (UvcSession.Failure failure) {
            String reason = failure.getMessage();
            stopSession();
            startAttempts++;
            needReset = true;   /* 失败多半是端点状态不干净，下一轮先复位 */
            Diag.snapshotSession(false, dev.label, kindLabel(dev), 0, 0,
                    reason == null ? "开流失败" : reason, startAttempts);
            if (startAttempts <= 2) {
                /* 上一进程可能还没把接口放干净，退避后再试一次 */
                statLine1.setText("正在重连…");
                statLine2.setText(reason == null ? "" : reason);
                scheduleRefresh(600L * startAttempts);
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
        Diag.snapshotSession(false, "—", "—", 0, 0, "已停止", startAttempts);
    }

    /** 退避后复查；退避期间若已拔线、切后台或已有会话，不再抢接口 */
    private void scheduleRefresh(long delay) {
        if (pendingStartRetry != null) {
            ui.removeCallbacks(pendingStartRetry);
        }
        pendingStartRetry = () -> {
            pendingStartRetry = null;
            if (foreground && session == null) {
                refresh();
            }
        };
        ui.postDelayed(pendingStartRetry, delay);
    }

    /**
     * 开流成功但端点一只包都不回：先就地重启数据流两次（不动设备不复位），
     * 再退回复位重开，累计 6 次拉不回来才明确提示拔插。bulk 采集卡不走这条看门狗。
     */
    private void recoverFromStall() {
        if (session == null) {
            return;
        }
        recoverAttempts++;
        Diag.log(this, "recover start try=" + recoverAttempts);
        /* 前一两次先就地重启数据流（停流→alt=0→alt=1→重投 URB，不动设备也不复位），
           native 侧同时有「等时环卡死」自愈：端点被控制器停掉时收回重投 + CLEAR_HALT。 */
        if (recoverAttempts <= 2 && session.restartStream()) {
            statLine1.setText("正在重新申请数据流…");
            statLine2.setText("第 " + recoverAttempts + " 次");
            return;
        }
        if (recoverAttempts > 6) {
            stopSession();
            needReset = true;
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
        needReset = true;
        framesSinceRecover = 0;
        stopSession();
        statLine1.setText("正在恢复画面…");
        statLine2.setText("第 " + recoverAttempts + " 次重开");
        scheduleRefresh(500L * recoverAttempts);
    }

    /**
     * 已经出过帧、但端点随后只回零长包（设备停了送流）：先就地重启数据流，
     * 会话和屏幕上最后一帧都保留，不拆不召回。重启连续失败才退回整段重开。
     */
    private void restartStream() {
        UvcSession s = session;
        if (s == null) {
            return;
        }
        muteRestarts++;
        Diag.log(this, "mute restart try=" + muteRestarts);
        if (muteRestarts <= 4 && s.restartStream()) {
            framesSinceRecover = 0;
            statLine2.setText("已重新请求数据流（第 " + muteRestarts + " 次）");
            return;
        }
        /* 流级重启也拉不回来，退回整段重开（会复位设备） */
        Diag.log(this, "mute 自动重启失败，改为整段重开");
        recoverFromStall();
    }

    private String kindLabel(DeviceScanner.Dev dev) {
        return dev == null ? "—"
                : (dev.kind == DeviceScanner.Kind.CAPTURE ? "采集卡（横屏）" : "摄像头（竖屏）");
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
        applyStatusBarMode(dev);
    }

    /** HDMI 采集卡全屏监看时隐藏顶部状态栏；普通摄像头保持系统默认显示。 */
    private void applyStatusBarMode(DeviceScanner.Dev dev) {
        Window window = getWindow();
        View decor = window.getDecorView();
        boolean hide = dev != null && dev.kind == DeviceScanner.Kind.CAPTURE;
        int flags = decor.getSystemUiVisibility();
        flags &= ~(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_IMMERSIVE
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        if (hide) {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            flags |= View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    controller.hide(WindowInsets.Type.statusBars());
                }
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            window.setStatusBarColor(getResources().getColor(R.color.bg, getTheme()));
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(true);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    controller.show(WindowInsets.Type.statusBars());
                }
            }
        }
        decor.setSystemUiVisibility(flags);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyStatusBarMode(currentDev);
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
