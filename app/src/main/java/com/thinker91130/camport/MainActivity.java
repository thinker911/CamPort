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
import android.view.WindowInsets;
import android.view.WindowInsetsController;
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
    private CamSource session;
    private String sessionDevice;

    private long lastStartAt;
    private DeviceScanner.Dev currentDev;

    /** 进程启动时刻：冷启动后系统授权要一两秒才写回，这段时间要持续复查 */
    private long bootAt;
    private int startAttempts;
    private int currentRotation = 0;
    /** 预览镜像状态：拍照/录像需要复用，避免成品与所见不一致。 */
    private volatile boolean previewMirrorH;
    private volatile boolean previewMirrorV;

    /** 拍照：置位后由下一帧取走并落盘 */
    private volatile boolean photoWanted;
    private Recorder recorder;
    private volatile boolean savingVideo;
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

    /** 镜像：自动模式下内窥镜（等时设备）默认左右镜像，采集卡不镜像；手动按两个开关走 */
    private void applyMirror(DeviceScanner.Dev dev) {
        if (renderer == null) {
            return;
        }
        boolean auto = Prefs.getInt(this, Prefs.MIRROR_MODE, -1) != 0;
        boolean h;
        boolean v;
        if (auto) {
            h = dev != null && dev.isIso();
            v = false;
        } else {
            h = Prefs.getBool(this, Prefs.MIRROR_H, false);
            v = Prefs.getBool(this, Prefs.MIRROR_V, false);
        }
        renderer.setMirror(h, v);
        previewMirrorH = h;
        previewMirrorV = v;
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
        currentRotation = Prefs.getInt(this, Prefs.ROTATION, 0);
        rotateArc.setDegrees(currentRotation);
        rotateArc.setListener((deg, commit) -> {
            currentRotation = deg;
            if (renderer != null) {
                renderer.setRotation(deg);
            }
            if (surface != null) {
                surface.requestRender();      /* 拖动过程中就直接转画面 */
            }
            if (commit) {
                Prefs.setInt(this, Prefs.ROTATION, deg);
            }
        });
        emptyState = findViewById(R.id.emptyState);
        capsuleBar = findViewById(R.id.capsuleBar);
        stats = findViewById(R.id.stats);
        statLine1 = findViewById(R.id.statLine1);
        statLine2 = findViewById(R.id.statLine2);

        renderer = new YuvRenderer();
        renderer.setRotation(Prefs.getInt(this, Prefs.ROTATION, 0));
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
        applyViewPrefs();
        if (session != null && !streamSignature().equals(runningSignature)) {
            /* 设置页改过格式/帧率，回来重新开流 */
            stopSession();
        }
        refresh();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            /* USB 授权弹窗/系统栏临时滑出后，回到采集页要重新收起系统栏。 */
            applySystemBars(currentDev);
        }
    }

    private String streamSignature() {
        return Prefs.getString(this, Prefs.FORMAT, "auto") + "|" + Prefs.getString(this, Prefs.FPS, "auto");
    }

    @Override
    protected void onPause() {
        super.onPause();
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

    /** 第三枚：展开/收起旋转控制条 */
    private void toggleRotateArc() {
        if (rotateArc == null) {
            return;
        }
        boolean show = rotateArc.getVisibility() != View.VISIBLE;
        if (show) {
            rotateArc.setDegrees(Prefs.getInt(this, Prefs.ROTATION, 0));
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

    private void toggleRecord() {
        if (recorder != null) {
            stopRecordingAsync();
            return;
        }
        if (savingVideo) {
            hint("上一段视频还在保存，请稍候");
            return;
        }
        if (session == null) {
            hint("还没开流，先等画面出来");
            return;
        }
        Recorder rec = new Recorder();
        try {
            rec.start(this, session.width(), session.height(), 30, currentRotation,
                    !previewMirrorV, previewMirrorH);
        } catch (Throwable t) {
            hint("录像启动失败：" + (t.getMessage() == null ? "编码器不可用" : t.getMessage()));
            return;
        }
        recorder = rec;
        setRecordingUi(true);
        hint("开始录制");
    }

    private void stopRecordingAsync() {
        final Recorder rec = recorder;
        if (rec == null) {
            return;
        }
        recorder = null;
        savingVideo = true;
        setRecordingUi(false);
        hint("正在保存录像…");
        photoPool.execute(() -> {
            String name = null;
            Throwable error = null;
            try {
                name = rec.stop();
            } catch (Throwable t) {
                error = t;
            } finally {
                savingVideo = false;
            }
            final String saved = name;
            final Throwable err = error;
            runOnUiThread(() -> {
                if (err != null) {
                    hint("录像保存失败：" + err.getMessage());
                } else if (saved == null) {
                    hint("录像已停止，但没有写入有效画面");
                } else {
                    hint("已保存 " + saved);
                }
            });
        });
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
            /* 系统弹窗每次插拔都问，是因为本应用还不是该 USB 设备的「默认应用」：
               勾上「连接 HD camera 后一律打开 CamPort」再点确定，之后就一次性记住 */
            statLine2.setText("未获得授权 · 请在系统弹窗勾选「一律打开」并确定，或点这里重试");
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

    private void startSession(DeviceScanner.Dev dev) {
        if (session != null) {
            return;
        }
        sessionDevice = dev.device.getDeviceName();
        applyViewPrefs();

        CamSource.Listener listener = new CamSource.Listener() {
            @Override
            public void onFrame(byte[] data, int length, int width, int height) {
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
                        /* 落盘匹配 GL 预览：基线纵向补偿，并复用用户/自动镜像开关。 */
                        String saved = MediaSink.saveJpeg(MainActivity.this, copy, len, fw, fh,
                                rot, !previewMirrorV, previewMirrorH);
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
                    /* 0.3.57：只显示丢帧与手动 USB 重连次数；环明细在诊断报告里 */
                    int reopens = session.fullReopens();
                    statLine2.setText("延迟 — · 丢帧 " + drops
                            + (reopens > 0 ? " · USB重连 " + reopens : ""));
                });
            }

            @Override
            public void onState(String message) {
                runOnUiThread(() -> hint(message));
            }
        };

        /* 普通采集卡（bulk）暂留自研 usbfs 栈；MACROSILICON 345f:2130 这类 USB3/MJPEG
           采集棒改走 libuvc：旧栈不支持 MJPEG，且会默认尝试 YUY2 1080p60 高带宽档。
           UVC 摄像头/内窥镜同样走已验证可出帧的 libuvc 栈。 */
        if (dev.kind == DeviceScanner.Kind.CAPTURE && !isLibuvcCapture(dev)) {
            session = new UvcSession(this, dev, listener);
        } else {
            session = new UvcLibSession(this, dev, listener);
        }

        try {
            session.start();
            startAttempts = 0;
            runningSignature = streamSignature();
            emptyState.setVisibility(View.GONE);
            if (session != null) {
                hint(session.state());
                /* 只给诊断报告留快照，不影响取流 */
                Diag.snapshotSession(true, dev.label, kindLabel(dev), session.width(),
                        session.height(), session.state(), startAttempts);
            }
        } catch (Exception failure) {
            String reason = failure.getMessage();
            stopSession();
            startAttempts++;
            Diag.snapshotSession(false, dev.label, kindLabel(dev), 0, 0,
                    reason == null ? "开流失败" : reason, startAttempts);
            if (startAttempts <= 2) {
                /* 上一进程可能还没把接口放干净，退避后再试一次 */
                statLine1.setText("正在重连…");
                statLine2.setText(reason == null ? "" : reason);
                ui.postDelayed(this::refresh, 600L * startAttempts);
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

    private void stopSession() {
        if (recorder != null) {
            stopRecordingAsync();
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

    /** 诊断报告里的设备类型标签 */
    private String kindLabel(DeviceScanner.Dev dev) {
        return dev == null ? "—"
                : (dev.kind == DeviceScanner.Kind.CAPTURE ? "采集卡（横屏）" : "摄像头（竖屏）");
    }

    /** 已验证需要走 libuvc/MJPEG 路径的采集棒；其他采集卡先保持原 bulk 实现。 */
    private boolean isLibuvcCapture(DeviceScanner.Dev dev) {
        if (dev == null || dev.device == null) {
            return false;
        }
        return dev.device.getVendorId() == 0x345f
                && dev.device.getProductId() == 0x2130;
    }

    private void applyViewPrefs() {
        if (renderer != null) {
            currentRotation = Prefs.getInt(this, Prefs.ROTATION, 0);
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
        applySystemBars(dev);
    }

    /** 采集卡监看时隐藏状态栏/导航栏；摄像头和未连接状态保持普通页面行为。 */
    private void applySystemBars(DeviceScanner.Dev dev) {
        final boolean capture = dev != null && dev.kind == DeviceScanner.Kind.CAPTURE;
        final View decor = getWindow().getDecorView();

        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(!capture);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller == null) {
                return;
            }
            final int bars = WindowInsets.Type.statusBars()
                    | WindowInsets.Type.navigationBars();
            if (capture) {
                controller.hide(bars);
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            } else {
                controller.show(bars);
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
            if (capture) {
                flags |= View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            }
            decor.setSystemUiVisibility(flags);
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
