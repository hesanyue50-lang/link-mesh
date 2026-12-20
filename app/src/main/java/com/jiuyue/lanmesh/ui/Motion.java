package com.jiuyue.lanmesh.ui;

import android.animation.Animator;
import android.animation.ObjectAnimator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;

import com.jiuyue.lanmesh.R;

/**
 * 全应用的动效中枢：曲线、弹簧、编排、递减动画开关。
 *
 * 这一版把"动效"从各处的零散 Duration+Decelerate 收成一套可复用的语言：
 *  - 曲线用 Material 3E 的 Emphasized 三件套（进场减速、出场加速）；
 *  - 位移/弹入用解析弹簧（ζ/k，数值来自 androidx MotionScheme），有自然回弹；
 *  - 同一屏只让"主系统"动：页面进场是一串由下至上的 stagger，
 *    弹窗/开关/气泡各自只负责一个局部动作；
 *  - 系统关掉动画（animator_duration_scale=0）时所有函数直接回到最终形态。
 *
 * 全部只依赖 API 19 就有的 ViewPropertyAnimator / ObjectAnimator。
 * 为了不和按压缩放打架：进场只动 alpha + translationY，按压缩放走独立的
 * ObjectAnimator（见 Ui.pressable），两条通道互不取消。
 */
public final class Motion {

    private Motion() {}

    // 日常时长（ms）——来自 M3E MotionTokens: short2/short4/medium3
    public static final long FAST = 120L;
    public static final long BASE = 220L;
    public static final long SLOW = 320L;

    /** Emphasized (0.2, 0, 0, 1) —— 默认的移动/形变。 */
    public static final TimeInterpolator EMPHASIZED = new Bezier(0.2f, 0f, 0f, 1f);
    /** EmphasizedDecelerate (0.05, 0.7, 0.1, 1) —— 进场、展开：快起慢停。 */
    public static final TimeInterpolator EMPHASIZED_DECELERATE = new Bezier(0.05f, 0.7f, 0.1f, 1f);
    /** EmphasizedAccelerate (0.3, 0, 0.8, 0.15) —— 退场、收起。 */
    public static final TimeInterpolator EMPHASIZED_ACCELERATE = new Bezier(0.3f, 0f, 0.8f, 0.15f);
    /** 强 ease-out (0.23, 1, 0.32, 1) —— 小控件进场、按压反馈回弹。 */
    public static final TimeInterpolator EASE_OUT = new Bezier(0.23f, 1f, 0.32f, 1f);
    /** 抽屉曲线 (0.32, 0.72, 0, 1)。 */
    public static final TimeInterpolator DRAWER = new Bezier(0.32f, 0.72f, 0f, 1f);

    /**
     * 弹簧档位。对照 M3E MotionScheme.expressive：
     *  - SNAPPY：默认（滑块、弹窗）—— k=900, ζ=0.84，几乎不回弹、收尾快；
     *  - POP：带一点可见回弹（开关滑块、气泡）—— k=1100, ζ=0.68，过冲约 5%；
     *  - SOFT：大面积慢速（页面深度、长列表）—— k=350, ζ=0.9。
     */
    public static final Spring SPRING_SNAPPY = new Spring(900f, 0.84f);
    public static final Spring SPRING_POP = new Spring(1100f, 0.68f);
    public static final Spring SPRING_SOFT = new Spring(350f, 0.90f);

    /** 系统是否关掉了动画（开发者选项里的动画缩放为 0 / 无障碍减弱动态效果）。 */
    public static boolean reduced(Context c) {
        if (c == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) return true;
            float scale = Settings.Global.getFloat(c.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            float winScale = Settings.Global.getFloat(c.getContentResolver(),
                    Settings.Global.WINDOW_ANIMATION_SCALE, 1f);
            float transScale = Settings.Global.getFloat(c.getContentResolver(),
                    Settings.Global.TRANSITION_ANIMATION_SCALE, 1f);
            return scale == 0f || winScale == 0f || transScale == 0f;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------- 进场编排 ----------------

    /**
     * 单个元素入场：从下方 riseDp 处浮起 + 淡入（只动 alpha/translationY）。
     * 重复调用会先取消上一次，避免刷新时位置跳来跳去。
     */
    public static void reveal(View v, long delayMs, float riseDp) {
        if (v == null) return;
        Context c = v.getContext();
        if (reduced(c)) {
            v.animate().cancel();
            v.setAlpha(1f);
            v.setTranslationY(0f);
            return;
        }
        v.animate().cancel();
        v.setAlpha(0f);
        v.setTranslationY(Ui.dp(c, riseDp));
        v.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(Math.max(0L, delayMs))
                .setDuration(320L)
                .setInterpolator(EMPHASIZED_DECELERATE)
                .start();
    }

    /** 元素入场 + 缩放回弹（用于没有按压缩放的独立元素，例如消息气泡）。 */
    public static void revealPop(View v, long delayMs, float riseDp, float fromScale) {
        if (v == null) return;
        Context c = v.getContext();
        if (reduced(c)) {
            v.animate().cancel();
            v.setAlpha(1f);
            v.setTranslationY(0f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            return;
        }
        v.animate().cancel();
        Object old = v.getTag(R.id.tag_press_anim);
        if (old instanceof Animator) {
            try { ((Animator) old).cancel(); } catch (Throwable ignored) {}
        }
        v.setAlpha(0f);
        v.setTranslationY(Ui.dp(c, riseDp));
        v.setScaleX(fromScale);
        v.setScaleY(fromScale);
        v.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(Math.max(0L, delayMs))
                .setDuration(280L)
                .setInterpolator(EMPHASIZED_DECELERATE)
                .start();
        // scale 走和按压缩放同一条通道（tag_press_anim）：按下时能把入场弹跳取消掉
        ObjectAnimator a = ObjectAnimator.ofPropertyValuesHolder(v,
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, fromScale, 1f),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, fromScale, 1f));
        a.setStartDelay(Math.max(0L, delayMs));
        a.setDuration(SPRING_POP.settleMs());
        a.setInterpolator(SPRING_POP);
        v.setTag(R.id.tag_press_anim, a);
        a.start();
    }

    /** 找到页面里真正装内容的容器（ScrollView 取它的子 LinearLayout）。 */
    private static ViewGroup contentOf(View page) {
        if (!(page instanceof ViewGroup)) return null;
        if (page instanceof ScrollView || page instanceof HorizontalScrollView) {
            ViewGroup g = (ViewGroup) page;
            if (g.getChildCount() > 0 && g.getChildAt(0) instanceof ViewGroup) {
                return (ViewGroup) g.getChildAt(0);
            }
            return g;
        }
        return (ViewGroup) page;
    }

    /**
     * 页面入场的第一阶段：把一级子项先藏到下方。
     * 在布局前调用可以避免首帧闪一下完整界面。
     */
    public static void preparePage(View page) {
        if (page == null) return;
        ViewGroup box = contentOf(page);
        if (box == null) return;
        Context c = page.getContext();
        if (reduced(c)) return;
        for (int i = 0; i < box.getChildCount(); i++) {
            View child = box.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            child.animate().cancel();
            child.setAlpha(0f);
            child.setTranslationY(Ui.dp(c, 18));
        }
    }

    /**
     * 页面入场第二阶段：一级子项按顺序依次浮起（stagger 34ms，延迟在 7 项后封顶 210ms）。
     * 后面的子项共用封顶延迟一起到位，避免下面先出现、上面还在淡入。
     */
    public static void revealPage(View page) {
        revealPage(page, false);
    }

    /** 点底部导航切页时的轻量版：更短的延迟（18ms/项，封顶 110ms）和 280ms 时长，不拖慢高频操作。 */
    public static void revealPageQuick(View page) {
        revealPage(page, true);
    }

    private static void revealPage(View page, boolean quick) {
        if (page == null) return;
        ViewGroup box = contentOf(page);
        if (box == null) return;
        Context c = page.getContext();
        boolean calm = reduced(c);
        int shown = 0;
        for (int i = 0; i < box.getChildCount(); i++) {
            View child = box.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) continue;
            child.animate().cancel();
            if (calm) {
                child.setAlpha(1f);
                child.setTranslationY(0f);
                continue;
            }
            long delay = quick ? Math.min(110L, shown * 18L) : Math.min(210L, shown * 34L);
            long dur = quick ? 280L : 340L;
            float rise = quick ? 12f : (18f + (shown == 0 ? 4 : 0));
            child.setAlpha(0f);
            child.setTranslationY(Ui.dp(c, rise));
            child.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(delay)
                    .setDuration(dur)
                    .setInterpolator(EMPHASIZED_DECELERATE)
                    .start();
            shown++;
        }
    }

    // ---------------- 小工具 ----------------

    /** 给 View 弹一下（scale 1 → 1.xx → 1），用弹簧回弹，不抢占 alpha/translation 通道。 */
    public static void pulse(View v, float peak) {
        if (v == null) return;
        if (reduced(v.getContext())) return;
        Object old = v.getTag(R.id.tag_press_anim);
        if (old instanceof Animator) {
            try { ((Animator) old).cancel(); } catch (Throwable ignored) {}
        }
        // 和按压共用一条 scale 通道（同一 tag）：按下去时 pressScale 会把这次 pulse 取消
        ObjectAnimator a = ObjectAnimator.ofPropertyValuesHolder(v,
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, peak, 1f),
                android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, peak, 1f));
        a.setDuration(360L);
        a.setInterpolator(EASE_OUT);
        v.setTag(R.id.tag_press_anim, a);
        a.start();
    }

    /** 单个淡入/淡出动画的薄封装；调用方需要拿到 Animator 时可以用。 */
    public static ValueAnimator animate(float from, float to, long duration, TimeInterpolator ip,
                                        ValueAnimator.AnimatorUpdateListener listener) {
        ValueAnimator a = ValueAnimator.ofFloat(from, to);
        a.setDuration(duration);
        if (ip != null) a.setInterpolator(ip);
        if (listener != null) a.addUpdateListener(listener);
        a.start();
        return a;
    }

    // ---------------- 曲线与弹簧实现（纯 Java，API 19 可用） ----------------

    /** CSS cubic-bezier(x1,y1,x2,y2) 的查表版：装一次解 129 个采样点，之后 O(1)。 */
    public static final class Bezier implements TimeInterpolator {
        private static final int N = 128;
        private final float[] lut = new float[N + 1];

        public Bezier(float x1, float y1, float x2, float y2) {
            for (int i = 0; i <= N; i++) {
                float x = i / (float) N;
                lut[i] = sample(x, x1, y1, x2, y2);
            }
        }

        private static float bez(float t, float p1, float p2) {
            float u = 1f - t;
            return 3f * u * u * t * p1 + 3f * u * t * t * p2 + t * t * t;
        }

        private static float sample(float x, float x1, float y1, float x2, float y2) {
            if (x <= 0f) return 0f;
            if (x >= 1f) return 1f;
            float t = x;
            for (int i = 0; i < 10; i++) {
                float u = 1f - t;
                float bx = 3f * u * u * t * x1 + 3f * u * t * t * x2 + t * t * t;
                float err = bx - x;
                if (Math.abs(err) < 1e-5f) break;
                float dx = 3f * u * u * x1 + 6f * u * t * (x2 - x1) + 3f * t * t * (1f - x2);
                if (Math.abs(dx) < 1e-6f) break;
                t -= err / dx;
                if (t < 0f) t = 0f;
                else if (t > 1f) t = 1f;
            }
            return bez(t, y1, y2);
        }

        @Override
        public float getInterpolation(float input) {
            if (input <= 0f) return 0f;
            if (input >= 1f) return 1f;
            float f = input * N;
            int i = (int) f;
            if (i >= N) return 1f;
            float a = lut[i];
            float b = lut[i + 1];
            return a + (b - a) * (f - i);
        }
    }

    /**
     * 解析弹簧：x(t) = 1 - e^{-ζωt}(cos ω_d t + (ζω/ω_d) sin ω_d t)，ω = sqrt(k)。
     * 时长取"衰减到 0.2%"的时间，ValueAnimator 按它走，曲线靠 TimeInterpolator 塑形。
     */
    public static final class Spring implements TimeInterpolator {
        public final float k;
        public final float zeta;
        private final float omega;
        private final float durationMs;

        public Spring(float k, float zeta) {
            this.k = k;
            this.zeta = zeta;
            this.omega = (float) Math.sqrt(k);
            float ms = (float) (-Math.log(0.002) / (zeta * omega) * 1000.0);
            this.durationMs = Math.max(180f, Math.min(700f, ms));
        }

        public long settleMs() {
            return (long) durationMs;
        }

        @Override
        public float getInterpolation(float input) {
            if (input <= 0f) return 0f;
            if (input >= 1f) return 1f;
            float t = input * durationMs / 1000f;
            float env = (float) Math.exp(-zeta * omega * t);
            if (zeta < 0.999f) {
                float wd = omega * (float) Math.sqrt(1f - zeta * zeta);
                return 1f - env * ((float) Math.cos(wd * t)
                        + (zeta * omega / wd) * (float) Math.sin(wd * t));
            }
            return 1f - env * (1f + omega * t);
        }
    }
}
