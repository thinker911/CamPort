package com.thinker91130.camport;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.function.IntConsumer;

public class SettingsActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0B1013);
        root.addView(header());

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(24));
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        content.addView(infoCard());
        content.addView(qualityCard());
        content.addView(switchCard());
        content.addView(orientationCard());
        content.addView(footer());

        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        /* 内容不能钻到状态栏/导航栏底下：按系统栏实际高度给留白 */
        final int baseTop = root.getPaddingTop();
        final int baseBottom = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            v.setPadding(v.getPaddingLeft(), baseTop + top, v.getPaddingRight(), baseBottom + bottom);
            return insets;
        });
        root.requestApplyInsets();
    }

    // ---------------- 结构 ----------------

    private View header() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(10), dp(16), dp(10));

        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_back);
        back.setBackground(null);
        back.setPadding(dp(11), dp(11), dp(11), dp(11));
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));

        TextView title = new TextView(this);
        title.setText("设置");
        title.setTextColor(0xFFE6EDF3);
        title.setTextSize(18f);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.leftMargin = dp(4);
        bar.addView(title, tp);
        return bar;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(0, dp(4), 0, dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(16);
        card.setLayoutParams(lp);
        return card;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setMinimumHeight(dp(48));
        return row;
    }

    private void divider(LinearLayout card) {
        View line = new View(this);
        line.setBackgroundColor(0x12FFFFFF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.leftMargin = dp(16);
        card.addView(line, lp);
    }

    // ---------------- 卡片 ----------------

    private View infoCard() {
        LinearLayout card = card();
        DeviceScanner.Dev dev = DeviceScanner.primary(this);

        addInfo(card, "视频设备", dev == null ? "未连接" : dev.label, false);
        addInfo(card, "格式", formatLabel(), true);
        addInfo(card, "实时帧率", "—", true);
        addInfo(card, "渲染耗时", "—", true);
        addInfo(card, "分辨率", "—", true);
        return card;
    }

    private String formatLabel() {
        String format = Prefs.getString(this, Prefs.FORMAT, "auto");
        String fps = Prefs.getString(this, Prefs.FPS, "auto");
        String f = "auto".equalsIgnoreCase(format) ? "自动" : format;
        String r = "auto".equalsIgnoreCase(fps) ? "自动" : fps + "fps";
        return f + " · " + r;
    }

    private void addInfo(LinearLayout card, String label, String value, boolean divider) {
        if (divider) {
            divider(card);
        }
        LinearLayout row = row();
        TextView l = new TextView(this);
        l.setText(label);
        l.setTextColor(0xFF8A97A3);
        l.setTextSize(13f);
        row.addView(l, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(0xFFE6EDF3);
        v.setTextSize(13f);
        row.addView(v);
        card.addView(row);
    }

    private View qualityCard() {
        LinearLayout card = card();

        String fps = Prefs.getString(this, Prefs.FPS, "auto");
        /* 0.3.58：这颗摄像头只有 5/30 两个离散档位；旧版“15”在就近选择下实际落到 5fps。 */
        int fpsIndex = "5".equals(fps) || "15".equals(fps) ? 1 : "30".equals(fps) ? 2 : 0;
        addSegmentRow(card, "帧速率", new String[]{"自动", "5", "30"}, fpsIndex,
                index -> Prefs.setString(this, Prefs.FPS, index == 1 ? "5"
                        : index == 2 ? "30" : "auto"), false);

        String resolution = Prefs.getString(this, Prefs.RESOLUTION, "auto");
        int resolutionIndex = "low".equals(resolution) ? 1 : 0;
        addSegmentRow(card, "分辨率", new String[]{"自动", "流畅 320"}, resolutionIndex,
                index -> Prefs.setString(this, Prefs.RESOLUTION,
                        index == 1 ? "low" : "auto"), true);

        String format = Prefs.getString(this, Prefs.FORMAT, "auto");
        int formatIndex = "YUY2".equalsIgnoreCase(format) ? 1
                : "MJPEG".equalsIgnoreCase(format) ? 2 : 0;
        addSegmentRow(card, "格式", new String[]{"自动", "YUY2", "MJPEG"}, formatIndex,
                index -> Prefs.setString(this, Prefs.FORMAT, index == 1 ? "YUY2"
                        : index == 2 ? "MJPEG" : "auto"), true);
        return card;
    }

    private View switchCard() {
        LinearLayout card = card();
        addSwitchRow(card, "帧率信息", "左上角显示帧率、分辨率与丢帧", 
                Prefs.getBool(this, Prefs.STATS, true),
                (b, checked) -> Prefs.setBool(this, Prefs.STATS, checked), false);
        boolean auto = Prefs.getInt(this, Prefs.MIRROR_MODE, -1) != 0;
        addSwitchRow(card, "镜像设置", "自动：内窥镜左右镜像，采集卡不镜像",
                auto, (b, checked) -> {
                    Prefs.setInt(this, Prefs.MIRROR_MODE, checked ? -1 : 0);
                    recreate();
                }, true);

        DeviceScanner.Dev dev = DeviceScanner.primary(this);
        boolean autoH = dev != null && dev.isIso();
        Switch hs = addSwitchRow(card, "左右镜像",
                auto ? "自动模式：由设备类型决定，关闭自动后可手动开关" : "水平翻转画面",
                auto ? autoH : Prefs.getBool(this, Prefs.MIRROR_H, false),
                (b, checked) -> Prefs.setBool(this, Prefs.MIRROR_H, checked), true);
        Switch vs = addSwitchRow(card, "上下镜像",
                auto ? "自动模式：不翻转" : "垂直翻转画面",
                auto ? false : Prefs.getBool(this, Prefs.MIRROR_V, false),
                (b, checked) -> Prefs.setBool(this, Prefs.MIRROR_V, checked), true);
        if (auto) {
            hs.setEnabled(false);
            vs.setEnabled(false);
            hs.setAlpha(0.45f);
            vs.setAlpha(0.45f);
        }
        return card;
    }

    private View orientationCard() {
        LinearLayout card = card();
        int pref = Prefs.getInt(this, Prefs.ORIENTATION, 0);
        addSegmentRow(card, "显示方向", new String[]{"自动", "竖屏", "横屏"}, pref, index ->
                Prefs.setInt(this, Prefs.ORIENTATION, index), false);

        int rotation = Prefs.getInt(this, Prefs.ROTATION, 0);
        divider(card);
        LinearLayout rotRow = row();
        LinearLayout rotTexts = new LinearLayout(this);
        rotTexts.setOrientation(LinearLayout.VERTICAL);
        TextView rotTitle = new TextView(this);
        rotTitle.setText("画面旋转");
        rotTitle.setTextColor(0xFFE6EDF3);
        rotTitle.setTextSize(13f);
        rotTexts.addView(rotTitle);
        TextView rotDesc = new TextView(this);
        rotDesc.setText("当前 " + rotation + "° · 主界面第三枚按钮里拖动调节，5° 一档");
        rotDesc.setTextColor(0xFF8A97A3);
        rotDesc.setTextSize(11f);
        LinearLayout.LayoutParams rotLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rotLp.topMargin = dp(3);
        rotTexts.addView(rotDesc, rotLp);
        rotRow.addView(rotTexts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(rotRow);
        return card;
    }

    private View footer() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(0, dp(8), 0, 0);

        bar.addView(footerButton("导出诊断信息", v -> exportReport()));
        return bar;
    }

    private TextView footerButton(String text, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFF35C6D4);
        tv.setTextSize(13f);
        tv.setPadding(dp(16), dp(12), dp(16), dp(12));
        tv.setOnClickListener(listener);
        return tv;
    }

    // ---------------- 行 ----------------

    private void addSegmentRow(LinearLayout card, String title, String[] options, int selected,
                               IntConsumer onChange, boolean divider) {
        if (divider) {
            divider(card);
        }
        LinearLayout row = row();

        TextView label = new TextView(this);
        label.setText(title);
        label.setTextColor(0xFFE6EDF3);
        label.setTextSize(13f);
        row.addView(label, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setBackgroundResource(R.drawable.bg_seg_track);
        track.setPadding(dp(3), dp(3), dp(3), dp(3));

        final int[] current = {selected};
        for (int i = 0; i < options.length; i++) {
            final int index = i;
            TextView item = new TextView(this);
            item.setText(options[i]);
            item.setTextSize(12f);
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(14), dp(5), dp(14), dp(5));
            applySegmentState(item, index == current[0]);
            item.setOnClickListener(v -> {
                current[0] = index;
                for (int k = 0; k < track.getChildCount(); k++) {
                    applySegmentState((TextView) track.getChildAt(k), k == index);
                }
                onChange.accept(index);
            });
            track.addView(item);
        }

        row.addView(track);
        card.addView(row);
    }

    private void applySegmentState(TextView item, boolean selected) {
        if (selected) {
            item.setBackgroundResource(R.drawable.bg_seg_thumb);
            item.setTextColor(0xFF0B1013);
            item.setTypeface(item.getTypeface(), android.graphics.Typeface.BOLD);
        } else {
            item.setBackground(null);
            item.setTextColor(0xFF8A97A3);
            item.setTypeface(android.graphics.Typeface.DEFAULT);
        }
    }

    private Switch addSwitchRow(LinearLayout card, String title, String desc, boolean checked,
                                CompoundButton.OnCheckedChangeListener listener, boolean divider) {
        if (divider) {
            divider(card);
        }
        LinearLayout row = row();

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(0xFFE6EDF3);
        t.setTextSize(13f);
        texts.addView(t);

        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextColor(0xFF8A97A3);
        d.setTextSize(11f);
        LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dp.topMargin = dp(3);
        texts.addView(d, dp);

        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(listener);
        row.addView(sw);

        card.addView(row);
        return sw;
    }

    // ---------------- 动作 ----------------

    private void exportReport() {
        try {
            String report = DeviceScanner.buildReport(this);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, "CamPort 诊断报告");
            send.putExtra(Intent.EXTRA_TEXT, report);
            startActivity(Intent.createChooser(send, "导出诊断报告"));
        } catch (Throwable t) {
            new AlertDialog.Builder(this)
                    .setTitle("导出失败")
                    .setMessage(String.valueOf(t))
                    .setPositiveButton("好", null)
                    .show();
        }
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    @SuppressWarnings("unused")
    private float sp(float value) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value,
                getResources().getDisplayMetrics());
    }
}
