package com.jiuyue.lanmesh.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.widget.CompoundButton;

import com.jiuyue.lanmesh.R;

/**
 * 自绘开关（果冻感）：
 *  - 轨道颜色由关到开平滑过渡，滑块走解析弹簧（过冲约 5%，再稳稳落回）；
 *  - 切换瞬间滑块横向被"拉长"一点（先压后弹），同时轨道里扩散一圈 accent 光晕；
 *  - 按住时滑块微微膨胀，松手回弹——和整页的按压缩放是同一套物理。
 *
 * 为什么不用 SwitchCompat：AppCompat 在 API 19 上没有 thumb 平移动画，
 * 状态切换是瞬间跳变。继承 CompoundButton 保留 checked 语义、监听器与无障碍。
 */
public class AnimSwitch extends CompoundButton {

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final Path thumbPath = new Path();
    private final RectF thumbRect = new RectF();

    private float progress = 0f;
    private float press = 0f;
    private float pulse = 0f;
    private boolean pressedState;
    private ValueAnimator anim;
    private ValueAnimator pressAnim;
    private ValueAnimator pulseAnim;

    private final int colorOn;
    private final int colorOff;
    private final int thumbOn;
    private final int thumbOff;
    private final int accent;
    private final float density;
    private final boolean night;

    public AnimSwitch(Context c) {
        this(c, null);
    }

    public AnimSwitch(Context c, AttributeSet attrs) {
        super(c, attrs);
        setClickable(true);
        setFocusable(true);
        setWillNotDraw(false);
        colorOn = getResources().getColor(R.color.accent);
        colorOff = getResources().getColor(R.color.panel_hi);
        accent = colorOn;
        density = getResources().getDisplayMetrics().density;
        night = Ui.isNight(c);
        thumbOn = getResources().getColor(R.color.on_accent);
        // 夜间关闭态轨道是深色、thumb 若还是 on_accent(近黑) 会看不见，所以关态用文字灰
        thumbOff = night ? getResources().getColor(R.color.text_dim) : 0xFFFFFFFF;
    }

    @Override
    public void setChecked(boolean checked) {
        boolean changed = isChecked() != checked;
        super.setChecked(checked);
        if (!changed) return;
        // 监听器里可能又把状态改了回去（需要二次确认的开关：点了先弹确认框，
        // 没确认前 setChecked(false) 复位）。CompoundButton 在 onCheckedChanged
        // 返回之后不会再 setChecked，这时如果照传入的 checked 播动画，
        // 滑块会被重新推回"开"——实际状态却是关的，肉眼看到的就是开关卡在开。
        boolean actual = isChecked();
        if (actual == checked) animateTo(actual ? 1f : 0f);
    }

    private void animateTo(float target) {
        cancel(anim);
        cancel(pulseAnim);
        if (Motion.reduced(getContext())) {
            progress = target;
            pulse = 0f;
            invalidate();
            return;
        }
        anim = ValueAnimator.ofFloat(progress, target);
        anim.setDuration(Motion.SPRING_POP.settleMs());
        anim.setInterpolator(Motion.SPRING_POP);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                progress = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        anim.start();

        // 一圈向外扩散的光晕：每次拨动开关才播，静止时没有常驻动画
        pulse = 1f;
        pulseAnim = ValueAnimator.ofFloat(1f, 0f);
        pulseAnim.setDuration(440L);
        pulseAnim.setInterpolator(Motion.EASE_OUT);
        pulseAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                pulse = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        pulseAnim.start();
    }

    private static void cancel(ValueAnimator a) {
        if (a != null) {
            a.cancel();
        }
    }

    private float dp(float v) {
        return v * density;
    }

    @Override
    public void toggle() {
        setChecked(!isChecked());
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        boolean pressed = isPressed();
        if (pressed == pressedState) return;
        pressedState = pressed;
        if (pressAnim != null) pressAnim.cancel();
        if (Motion.reduced(getContext())) {
            press = pressed ? 1f : 0f;
            invalidate();
            return;
        }
        pressAnim = ValueAnimator.ofFloat(press, pressed ? 1f : 0f);
        pressAnim.setDuration(pressed ? 130L : 220L);
        pressAnim.setInterpolator(pressed ? Motion.EASE_OUT : Motion.EMPHASIZED_DECELERATE);
        pressAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                press = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        pressAnim.start();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        // 首次挂载直接对齐状态，不播动画
        progress = isChecked() ? 1f : 0f;
        press = 0f;
        pulse = 0f;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        cancel(anim);
        cancel(pressAnim);
        cancel(pulseAnim);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int defW = Ui.dp(getContext(), 52);
        int defH = Ui.dp(getContext(), 32);
        int w = resolveSize(defW, widthSpec);
        int h = resolveSize(defH, heightSpec);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = h / 2f;
        float p = Math.max(0f, Math.min(1f, progress));
        float raw = progress;

        // 轨道
        int track = blend(colorOff, colorOn, p);
        if (press > 0f) track = blend(track, 0xFF000000, 0.06f * press);
        trackPaint.setColor(track);
        path.reset();
        rect.set(0, 0, w, h);
        path.addRoundRect(rect, r, r, Path.Direction.CW);
        canvas.drawPath(path, trackPaint);

        // 滑块尺寸：按住 / 切换瞬间胶囊会被拉长
        float margin = dp(3f);
        float thumbR = r - margin;
        thumbR *= 1f + 0.10f * press;
        float extra = dp(4f) * press + dp(2.6f) * pulse;
        float cx = r + (w - 2f * r) * raw;
        float width = 2f * thumbR + extra;
        float left = cx - thumbR - extra * (1f - p);
        if (left < 0f) left = 0f;
        if (left + width > w) left = w - width;
        if (left < 0f) left = 0f;
        float top = h / 2f - thumbR;
        float bottom = h / 2f + thumbR;

        // 光晕：以滑块当前位置扩散，开态更亮
        if (pulse > 0.01f) {
            float haloR = thumbR * (1.1f + 1.9f * (1f - pulse));
            int alpha = (int) (Math.min(1f, pulse) * 96f * (0.35f + 0.65f * p));
            haloPaint.setColor(withAlpha(accent, alpha));
            // 光晕只画在胶囊轨道里面，不然会漏到 View 的四角（方形边缘）
            canvas.save();
            canvas.clipPath(path);
            canvas.drawCircle(cx, h / 2f, haloR, haloPaint);
            canvas.restore();
        }

        // 滑块投影（轻，不依赖硬件 shadowLayer）
        thumbRect.set(left, top, left + width, bottom);
        thumbPath.reset();
        thumbPath.addRoundRect(thumbRect, thumbR, thumbR, Path.Direction.CW);
        shadowPaint.setColor(night ? 0x33000000 : 0x1F000000);
        canvas.save();
        canvas.translate(0f, dp(0.8f));
        canvas.drawPath(thumbPath, shadowPaint);
        canvas.restore();

        thumbPaint.setColor(blend(thumbOff, thumbOn, p));
        canvas.drawPath(thumbPath, thumbPaint);
    }

    private static int blend(int from, int to, float t) {
        t = Math.max(0f, Math.min(1f, t));
        int a = (int) (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t);
        int r = (int) (Color.red(from) + (Color.red(to) - Color.red(from)) * t);
        int g = (int) (Color.green(from) + (Color.green(to) - Color.green(from)) * t);
        int b = (int) (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t);
        return Color.argb(a, r, g, b);
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(Math.max(0, Math.min(255, alpha)),
                Color.red(color), Color.green(color), Color.blue(color));
    }
}
