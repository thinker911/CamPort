package com.thinker91130.camport;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * 旋转控制条（B1 方案）：与底部胶囊组等宽的半圆刻度盘。
 * · 弧面 0°–270°，左端 0° 右端 270°，全长 55 格、每格 5°
 * · 每 5° 一根短刻度，15° 加长，90° 主刻度并带数字
 * · 不设圆形滑块：一条从圆心指向弧边的指针线 + 圆心小点，中心大字显示当前度数
 * · 拖动（横向滑动或贴着弧滑）时按 5° 吸附并实时回调，画面同步转
 */
public class RotateArcView extends View {

    public interface Listener {
        /** @param commit 手指抬起时为 true，此时才落盘 */
        void onRotationChanged(int degrees, boolean commit);
    }

    private static final int SPAN = 270;          // 弧面覆盖的角度范围
    private static final int STEP = 5;            // 吸附档位
    private static final int CYAN = 0xFF35C6D4;
    private static final int FAN = 0x24_35C6D4;
    private static final int TRACK = 0x76_35C6D4;
    private static final int TICK_MIN = 0x69_35C6D4;
    private static final int TICK_LONG = 0xAA_35C6D4;
    private static final int TICK_MAIN = 0xE1_35C6D4;
    private static final int LABEL = 0xFF76828C;

    private final Paint fanPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint valuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path fanPath = new Path();
    private final RectF oval = new RectF();

    private int degrees;                 // 0..270，5 的倍数
    private Listener listener;
    private boolean dragging;
    private boolean insideFan;
    private float cx, cy, radius;
    private float downX;
    private int downDegrees;

    public RotateArcView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        float d = getResources().getDisplayMetrics().density;

        fanPaint.setStyle(Paint.Style.FILL);
        fanPaint.setColor(FAN);

        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeWidth(dp(1.8f, d));
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        arcPaint.setColor(TRACK);

        tickPaint.setStyle(Paint.Style.STROKE);
        tickPaint.setStrokeCap(Paint.Cap.BUTT);

        basePaint.setStyle(Paint.Style.STROKE);
        basePaint.setStrokeWidth(dp(1f, d));
        basePaint.setColor(0x28_35C6D4);

        needlePaint.setStyle(Paint.Style.STROKE);
        needlePaint.setStrokeWidth(dp(1.8f, d));
        needlePaint.setStrokeCap(Paint.Cap.ROUND);
        needlePaint.setColor(CYAN);

        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setColor(CYAN);

        valuePaint.setColor(0xFFE6EDF3);
        valuePaint.setTextAlign(Paint.Align.CENTER);
        valuePaint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        valuePaint.setTextSize(dp(26f, d));

        labelPaint.setColor(LABEL);
        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setTextSize(dp(10f, d));
    }

    private static float dp(float v, float d) {
        return v * d;
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /** 外部状态同步：切设备/换方向后指针回到真实角度，不回调、不落盘 */
    public void setDegrees(int value) {
        int v = ((value % 360) + 360) % 360;
        degrees = snap(v > SPAN ? SPAN : v);
        invalidate();
    }

    public int degrees() {
        return degrees;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        float d = getResources().getDisplayMetrics().density;
        cx = w / 2f;
        cy = h - dp(20f, d);
        radius = Math.min(w / 2f, h - dp(42f, d));
        fanPath.reset();
        fanPath.moveTo(cx, cy);
        oval.set(cx - radius, cy - radius, cx + radius, cy + radius);
        fanPath.arcTo(oval, 180f, 180f, false);
        fanPath.close();
    }

    private static float angleOf(int deg) {
        return 180f - 180f * deg / SPAN;
    }

    @Override
    protected void onDraw(Canvas c) {
        if (radius <= 0) {
            return;
        }
        float d = getResources().getDisplayMetrics().density;

        c.drawPath(fanPath, fanPaint);
        c.drawArc(oval, 180f, 180f, false, arcPaint);
        c.drawLine(cx - radius + dp(12f, d), cy, cx + radius - dp(12f, d), cy, basePaint);

        for (int v = 0; v <= SPAN; v += STEP) {
            boolean main = v % 90 == 0;
            boolean longer = v % 15 == 0;
            float len = main ? dp(12f, d) : longer ? dp(6.5f, d) : dp(3f, d);
            tickPaint.setStrokeWidth(main ? dp(1.5f, d) : longer ? dp(1.15f, d) : dp(1f, d));
            tickPaint.setColor(main ? TICK_MAIN : longer ? TICK_LONG : TICK_MIN);

            double a = Math.toRadians(angleOf(v));
            float cos = (float) Math.cos(a);
            float sin = (float) Math.sin(a);
            c.drawLine(cx + cos * radius, cy - sin * radius,
                    cx + cos * (radius - len), cy - sin * (radius - len), tickPaint);

            if (main) {
                if (sin < 0.12f) {                 // 贴着基线的两端：标签放线下方
                    c.drawText(v + "°", cx + cos * (radius - dp(2f, d)), cy + dp(14f, d), labelPaint);
                } else {
                    c.drawText(v + "°", cx + cos * (radius + dp(14f, d)),
                            cy - sin * (radius + dp(14f, d)) + dp(4f, d), labelPaint);
                }
            }
        }

        double a = Math.toRadians(angleOf(degrees));
        float ex = cx + (float) Math.cos(a) * radius;
        float ey = cy - (float) Math.sin(a) * radius;
        c.drawLine(cx, cy, ex, ey, needlePaint);
        c.drawCircle(cx, cy, dp(2.8f, d), dotPaint);

        c.drawText(degrees + "°", cx, cy - dp(40f, d), valuePaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = true;
                downX = e.getX();
                downDegrees = degrees;
                insideFan = isInside(e.getX(), e.getY());
                apply(e.getX(), e.getY());
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragging) {
                    if (insideFan) {
                        /* 半圆内部：按水平位移换算，手感更稳，不会在圆心附近乱跳 */
                        float dx = e.getX() - downX;
                        applyValue(downDegrees + dx / (2f * radius) * SPAN);
                    } else {
                        apply(e.getX(), e.getY());
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                if (listener != null) {
                    listener.onRotationChanged(degrees, true);
                }
                performClick();
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private boolean isInside(float x, float y) {
        float dx = x - cx;
        float dy = cy - y;
        if (dy < 0) {
            return false;
        }
        return Math.hypot(dx, dy) < radius * 0.82f;
    }

    private void apply(float x, float y) {
        /* atan2 的值域是 -180..180：上半平面 (ang >= 0) 直接线性映射到 0..270；
           手指滑到基线以下（ang < 0）时不能一律 clamp 成 0——那会把左端 0° 顶成 270°。
           下半平面是弧面的缺口，按左右端点就近吸附：在圆心左边就是 0°，右边就是 270°。 */
        double ang = Math.toDegrees(Math.atan2(cy - y, x - cx));
        float deg;
        if (ang >= 0) {
            double a = ang > 180 ? 180 : ang;
            deg = (float) ((180.0 - a) / 180.0 * SPAN);
        } else {
            deg = (x >= cx) ? SPAN : 0f;
        }
        applyValue(deg);
    }

    private void applyValue(float deg) {
        int v = snap(deg);
        if (v == degrees) {
            return;
        }
        degrees = v;
        invalidate();
        if (listener != null) {
            listener.onRotationChanged(degrees, false);
        }
    }

    private static int snap(float deg) {
        int v = Math.round(deg / STEP) * STEP;
        return Math.max(0, Math.min(SPAN, v));
    }
}
