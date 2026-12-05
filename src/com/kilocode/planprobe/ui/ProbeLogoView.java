package com.kilocode.planprobe.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** Animated radar used as the product mark and as the live probe indicator. */
public final class ProbeLogoView extends View {
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint crossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sweepPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix sweepMatrix = new Matrix();
    private final float[] blipAngles = {0.62f, 2.1f, 3.4f, 4.7f, 5.5f};
    private final float[] blipRadius = {0.66f, 0.44f, 0.78f, 0.34f, 0.58f};

    private int accent = Ui.ACCENT;
    private float angle;
    private ValueAnimator animator;
    private boolean running;

    public ProbeLogoView(Context context) {
        super(context);
        init();
    }

    public ProbeLogoView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        ringPaint.setStyle(Paint.Style.STROKE);
        crossPaint.setStyle(Paint.Style.STROKE);
        sweepPaint.setStyle(Paint.Style.FILL);
        glowPaint.setStyle(Paint.Style.FILL);
        corePaint.setStyle(Paint.Style.FILL);
        blipPaint.setStyle(Paint.Style.FILL);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
    }

    public void setAccent(int color) {
        this.accent = color;
        invalidate();
    }

    public int accent() {
        return accent;
    }

    public void start() {
        if (running) return;
        running = true;
        animator = ValueAnimator.ofFloat(0f, 360f);
        animator.setDuration(2600);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator animation) {
                angle = (float) animation.getAnimatedValue();
                invalidate();
            }
        });
        animator.start();
    }

    public void stop() {
        running = false;
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        start();
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        int size = Math.min(width, height);
        if (size == 0) size = Ui.dp(getContext(), 48);
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float radius = Math.min(cx, cy) - 2f;

        glowPaint.setShader(new RadialGradient(cx, cy, radius,
                new int[]{Ui.alpha(accent, 0x30), Ui.alpha(accent, 0x08), Color.TRANSPARENT},
                new float[]{0f, 0.65f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawCircle(cx, cy, radius, glowPaint);
        glowPaint.setShader(null);

        ringPaint.setColor(Ui.alpha(accent, 0x66));
        ringPaint.setStrokeWidth(Math.max(1f, radius * 0.045f));
        canvas.drawCircle(cx, cy, radius * 0.94f, ringPaint);
        ringPaint.setColor(Ui.alpha(accent, 0x33));
        canvas.drawCircle(cx, cy, radius * 0.62f, ringPaint);
        ringPaint.setColor(Ui.alpha(accent, 0x22));
        canvas.drawCircle(cx, cy, radius * 0.31f, ringPaint);

        crossPaint.setColor(Ui.alpha(accent, 0x2A));
        crossPaint.setStrokeWidth(Math.max(1f, radius * 0.02f));
        canvas.drawLine(cx - radius * 0.94f, cy, cx + radius * 0.94f, cy, crossPaint);
        canvas.drawLine(cx, cy - radius * 0.94f, cx, cy + radius * 0.94f, crossPaint);

        sweepMatrix.setRotate(angle, cx, cy);
        sweepPaint.setShader(new SweepGradient(cx, cy, new int[]{
                Ui.alpha(accent, 0x00), Ui.alpha(accent, 0x00),
                Ui.alpha(accent, 0x18), Ui.alpha(accent, 0xB0)
        }, new float[]{0f, 0.62f, 0.93f, 1f}));
        sweepPaint.getShader().setLocalMatrix(sweepMatrix);
        canvas.drawCircle(cx, cy, radius * 0.94f, sweepPaint);
        sweepPaint.setShader(null);

        for (int i = 0; i < blipAngles.length; i++) {
            float degrees = blipAngles[i] * 57.2958f;
            double rad = Math.toRadians(degrees);
            float bx = cx + (float) Math.cos(rad) * radius * blipRadius[i];
            float by = cy + (float) Math.sin(rad) * radius * blipRadius[i];
            float delta = Math.abs(((degrees - angle) % 360f + 360f) % 360f);
            float closeness = delta < 24f ? 1f - delta / 24f : 0f;
            int alpha = (int) (0x40 + 0xB0 * closeness);
            int color = i % 2 == 0 ? accent : (i == 1 ? Ui.AMBER : Ui.GREEN);
            blipPaint.setColor(Ui.alpha(color, alpha));
            float size = radius * (0.035f + 0.025f * closeness);
            canvas.drawCircle(bx, by, size, blipPaint);
        }

        corePaint.setColor(Ui.alpha(accent, 0x55));
        canvas.drawCircle(cx, cy, radius * 0.16f, corePaint);
        corePaint.setColor(0xFFFFFFFF);
        canvas.drawCircle(cx, cy, radius * 0.075f, corePaint);
    }
}
