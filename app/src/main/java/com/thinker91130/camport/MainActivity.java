package com.thinker91130.camport;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final int REQ_CAMERA = 1001;

    private View emptyState;
    private LinearLayout capsuleBar;
    private LinearLayout stats;
    private TextView statLine1;
    private TextView statLine2;

    private boolean statsVisible = true;

    private final BroadcastReceiver hotplug = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this);
        setContentView(R.layout.activity_main);

        emptyState = findViewById(R.id.emptyState);
        capsuleBar = findViewById(R.id.capsuleBar);
        stats = findViewById(R.id.stats);
        statLine1 = findViewById(R.id.statLine1);
        statLine2 = findViewById(R.id.statLine2);

        findViewById(R.id.capCamera).setOnClickListener(v -> hint("视频通路接入后即可拍照"));
        findViewById(R.id.capFps).setOnClickListener(v -> {
            statsVisible = !statsVisible;
            stats.setVisibility(statsVisible ? View.VISIBLE : View.GONE);
        });
        findViewById(R.id.capQuality).setOnClickListener(v -> openSettings());
        findViewById(R.id.capSettings).setOnClickListener(v -> openSettings());

        IntentFilter filter = new IntentFilter();
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(hotplug, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(hotplug, filter);
        }

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }

        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        layoutCapsules(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            unregisterReceiver(hotplug);
        } catch (Throwable ignored) {
        }
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    // ---------------- 状态与方向 ----------------

    private void refresh() {
        DeviceScanner.Dev dev = DeviceScanner.primary(this);
        boolean has = dev != null;

        emptyState.setVisibility(has ? View.GONE : View.VISIBLE);
        capsuleBar.setAlpha(has ? 1f : 0.45f);

        if (has) {
            statLine1.setText(dev.label);
            statLine2.setText((dev.kind == DeviceScanner.Kind.CAPTURE ? "采集卡" : "摄像头")
                    + (dev.isIso() ? " · 等时传输" : " · 批量传输"));
        } else {
            statLine1.setText("未连接");
            statLine2.setText("");
        }

        applyOrientation(dev);
        layoutCapsules(getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE);
    }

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
