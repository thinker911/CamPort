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
 * 旋转控制条：半圆扇形刻度，四档吸附 0°/90°/180°/270°。
 * 只画弧线本身，不加底衬遮罩，避免压住监看画面。
 */
public class RotateArcView extends View {

    public interface Listener {
        void onRotationChanged(int degrees);
    }

    private static final int[] DEG = {0, 90, 180, 270};
    private static final int CYAN = 0xFF35C6D4;
    private static final int FAN = 0x14_35C6D4;
    private static final int TRACK = 0x4D_35C6D4;
    private static final int LABEL = 0xFF76828C;

    private final Paint fanPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint valuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path fanPath = new Path();
    private final RectF oval = new RectF();

    private int index;
    private Listener listener;
    private boolean dragging;
    private float cx, cy, radius;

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
        tickPaint.setStrokeWidth(dp(1f, d));
        tickPaint.setColor(TRACK);

        knobFill.setStyle(Paint.Style.FILL);
        knobFill.setColor(0xF2_070B0E);
        knobRing.setStyle(Paint.Style.STROKE);
        knobRing.setStrokeWidth(dp(1.6f, d));
        knobRing.setColor(CYAN);

        valuePaint.setColor(0xFFE6EDF3);
        valuePaint.setTextAlign(Paint.Align.CENTER);
        valuePaint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        valuePaint.setTextSize(dp(26f, d));

        labelPaint.setColor(LABEL);
        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setTextSize(dp(9f, d));
    }

    private static float dp(float v, float d) {
        return v * d;
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public void setDegrees(int degrees) {
        index = 0;
        for (int i = 0; i < DEG.length; i++) {
            if (DEG[i] == ((degrees % 360) + 360) % 360) {
                index = i;
            }
        }
        invalidate();
    }

    public int degrees() {
        return DEG[index];
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        float d = getResources().getDisplayMetrics().density;
        cx = w / 2f;
        cy = h - dp(6f, d);
        radius = Math.min(w / 2f - dp(24f, d), h - dp(42f, d));
        fanPath.reset();
        fanPath.moveTo(cx, cy);
        oval.set(cx - radius, cy - radius, cx + radius, cy + radius);
        fanPath.arcTo(oval, 180f, 180f, false);
        fanPath.close();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (radius <= 0) {
            return;
        }
        float d = getResources().getDisplayMetrics().density;
        c.drawPath(fanPath, fanPaint);
        c.drawArc(oval, 180f, 180f, false, arcPaint);

        for (int i = 0; i < 4; i++) {
            double a = Math.toRadians(180 - i * 60);
            float cos = (float) Math.cos(a);
            float sin = (float) Math.sin(a);
            float x1 = cx + cos * (radius - dp(7f, d));
            float y1 = cy - sin * (radius - dp(7f, d));
            float x2 = cx + cos * (radius + dp(7f, d));
            float y2 = cy - sin * (radius + dp(7f, d));
            c.drawLine(x1, y1, x2, y2, tickPaint);
            c.drawText(DEG[i] + "°", cx + cos * (radius + dp(17f, d)),
                    cy - sin * (radius + dp(17f, d)) + dp(3f, d), labelPaint);
        }

        double a = Math.toRadians(180 - index * 60);
        float kx = cx + (float) Math.cos(a) * radius;
        float ky = cy - (float) Math.sin(a) * radius;
        c.drawCircle(kx, ky, dp(11f, d), knobFill);
        c.drawCircle(kx, ky, dp(11f, d), knobRing);
        knobFill.setColor(CYAN);
        c.drawCircle(kx, ky, dp(3.2f, d), knobFill);
        knobFill.setColor(0xF2_070B0E);

        c.drawText(DEG[index] + "°", cx, cy - dp(34f, d), valuePaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = true;
                pick(e.getX(), e.getY());
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragging) {
                    pick(e.getX(), e.getY());
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                if (listener != null) {
                    listener.onRotationChanged(DEG[index]);
                }
                performClick();
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    private void pick(float x, float y) {
        double ang = Math.toDegrees(Math.atan2(cy - y, x - cx));
        if (ang < 0) {
            ang = 0;                    /* 落在外侧下方时贴到两端 */
        }
        if (ang > 180) {
            ang = 180;
        }
        int idx = Math.round((180f - (float) ang) / 60f);
        idx = Math.max(0, Math.min(3, idx));
        if (idx != index) {
            index = idx;
            invalidate();
            if (listener != null) {
                listener.onRotationChanged(DEG[index]);
            }
        }
    }
}
