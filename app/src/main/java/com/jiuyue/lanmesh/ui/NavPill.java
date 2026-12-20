package com.jiuyue.lanmesh.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

import com.jiuyue.lanmesh.R;

/**
 * 底部导航的选中滑块（"液体胶囊"）。
 *
 * 不再是一张静态图：底色由 panel_hi 往 accent 方向微微着色，顶部有一层高光，
 * 描边是 accent 的柔光。滑动过程中 MainActivity 按"离整页多远"驱动
 * level（越在中间越亮）和 scaleX 拉伸（胶囊被拉长、到位后自然收住），
 * 不再在页面落定后额外补一次延迟的弹跳。
 */
public class NavPill extends View {

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();

    private final int accent;
    private final int panelHi;
    private float level = 0.22f;
    private float lastGradW = -1f;
    private float lastGradH = -1f;

    public NavPill(Context c) {
        this(c, null);
    }

    public NavPill(Context c, AttributeSet a) {
        this(c, a, 0);
    }

    public NavPill(Context c, AttributeSet a, int defStyleAttr) {
        super(c, a, defStyleAttr);
        accent = getResources().getColor(R.color.accent);
        panelHi = getResources().getColor(R.color.panel_hi);
        strokePaint.setStyle(Paint.Style.STROKE);
        float d = getResources().getDisplayMetrics().density;
        strokePaint.setStrokeWidth(Math.max(1f, 1f * d));
        shinePaint.setStyle(Paint.Style.FILL);
    }

    /** 亮度 0..1：0.22 是静息态，0.77 是滑到两页中间时的峰值。 */
    public void setLevel(float v) {
        // 亮度完全由滚动进度驱动，不再有单独的落定高光动画
        applyLevel(v);
    }

    private void applyLevel(float v) {
        v = Math.max(0f, Math.min(1f, v));
        if (Math.abs(v - level) < 0.005f) return;
        level = v;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = h / 2f;
        rect.set(0, 0, w, h);
        path.reset();
        path.addRoundRect(rect, r, r, Path.Direction.CW);

        // 底色：静息是面板色，越亮越往强调色靠（夜色下 accent 是亮青，依然克制）
        fillPaint.setColor(blend(panelHi, accent, 0.10f + 0.22f * level));
        canvas.drawPath(path, fillPaint);

        // 顶部高光：一条很薄的白色渐变，让胶囊看起来有厚度
        if (w != lastGradW || h != lastGradH) {
            lastGradW = w;
            lastGradH = h;
            LinearGradient lg = new LinearGradient(0, 0, 0, h,
                    withAlpha(0xFFFFFFFF, 62), withAlpha(0xFFFFFFFF, 0),
                    Shader.TileMode.CLAMP);
            shinePaint.setShader(lg);
        }
        canvas.drawPath(path, shinePaint);

        // 描边：accent 柔光，随 level 变亮
        strokePaint.setColor(withAlpha(accent, (int) (34 + 130 * level)));
        canvas.drawPath(path, strokePaint);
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
