package com.jiuyue.lanmesh.ui;

import android.app.Activity;
import android.app.Dialog;
import android.animation.Animator;
import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.jiuyue.lanmesh.R;
import com.jiuyue.lanmesh.core.Util;

/**
 * UI 小工具：dp、暗色对话框、Toast。
 *
 * 为什么不用系统 AlertDialog：
 *  API 19 上 AppCompat 的 AlertDialog 在部分 ROM 会回落到亮色 Holo 主题，
 *  出现白底黑字，与主界面撕裂。这里用完全自绘的 Dialog + 自定义布局，
 *  字体、圆角、按钮都在我们控制内，且不依赖任何 API 21+ 的 Material 组件。
 */
public final class Ui {

    private Ui() {}

    public static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 主题里给按钮的语义色：深色下 accent 亮、浅色下 accent 深，文字始终用 on_accent。 */
    public static int color(Context ctx, int resId) {
        return ctx.getResources().getColor(resId);
    }

    public static void toast(Context ctx, String msg) {
        if (ctx == null || msg == null) return;
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
    }

    public interface OnClick {
        void onClick();
    }

    public interface OnText {
        void onText(String text);
    }

    /** 单按钮提示。 */
    public static Dialog alert(Activity a, String title, String message, String button, final OnClick onClick) {
        return build(a, title, message, button, onClick, null, null, false, null, null, null);
    }

    /** 双按钮确认。secondary 为 null 时只有主按钮。 */
    public static Dialog confirm(Activity a, String title, String message,
                                 String primary, final OnClick primaryClick,
                                 String secondary, final OnClick secondaryClick) {
        return build(a, title, message, primary, primaryClick, secondary, secondaryClick,
                false, null, null, null);
    }

    /**
     * 带"辅助动作"的确认框：extra 单独占一行，放在按钮行上方。
     *
     * 为什么不让它挤进按钮行：按钮行是右对齐的，"本批全部接受（共 5 个）"
     * 这种文案和"接受/拒绝"并排会把弹窗撑到换行，窄屏上很难看。
     */
    public static Dialog confirmExtra(Activity a, String title, String message,
                                      String extra, final OnClick extraClick,
                                      String primary, final OnClick primaryClick,
                                      String secondary, final OnClick secondaryClick) {
        return build(a, title, message, primary, primaryClick, secondary, secondaryClick,
                false, null, extra, extraClick);
    }

    /** 带输入框的对话框。 */
    public static Dialog input(Activity a, String title, String hint, String initial,
                               final OnText onOk) {
        return build(a, title, null, a.getString(R.string.save), null,
                a.getString(R.string.cancel), null, true,
                new Object[]{hint, initial, onOk}, null, null);
    }

    private static Dialog build(final Activity a, String title, String message,
                                String primary, final OnClick primaryClick,
                                String secondary, final OnClick secondaryClick,
                                boolean withInput, Object[] inputParams,
                                String extra, final OnClick extraClick) {
        final Dialog d = new AnimDialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_alert);
        d.setCanceledOnTouchOutside(true);

        TextView tvTitle = (TextView) d.findViewById(R.id.dlg_title);
        TextView tvMsg = (TextView) d.findViewById(R.id.dlg_message);
        final EditText et = (EditText) d.findViewById(R.id.dlg_input);
        TextView btnPrimary = (TextView) d.findViewById(R.id.dlg_primary);
        TextView btnSecondary = (TextView) d.findViewById(R.id.dlg_secondary);
        TextView btnExtra = (TextView) d.findViewById(R.id.dlg_extra);

        tvTitle.setText(Util.safe(title));
        if (message == null || message.length() == 0) {
            tvMsg.setVisibility(View.GONE);
        } else {
            tvMsg.setVisibility(View.VISIBLE);
            tvMsg.setText(message);
        }

        if (btnExtra != null) {
            if (extra == null || extra.length() == 0) {
                btnExtra.setVisibility(View.GONE);
            } else {
                btnExtra.setVisibility(View.VISIBLE);
                btnExtra.setText(extra);
                btnExtra.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dismissThen(d, extraClick);
                    }
                });
            }
        }

        if (withInput && inputParams != null) {
            et.setVisibility(View.VISIBLE);
            et.setHint(String.valueOf(inputParams[0]));
            et.setText(String.valueOf(inputParams[1] == null ? "" : inputParams[1]));
            et.setSelection(et.getText().length());
            et.requestFocus();
            final OnText cb = (OnText) inputParams[2];
            btnPrimary.setText(primary);
            btnPrimary.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    final String text = et.getText().toString();
                    hideKeyboard(a, et);
                    dismissThen(d, new OnClick() {
                        @Override
                        public void onClick() {
                            if (cb != null) cb.onText(text);
                        }
                    });
                }
            });
        } else {
            et.setVisibility(View.GONE);
            btnPrimary.setText(primary);
            btnPrimary.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismissThen(d, primaryClick);
                }
            });
        }

        if (secondary == null) {
            btnSecondary.setVisibility(View.GONE);
        } else {
            btnSecondary.setVisibility(View.VISIBLE);
            btnSecondary.setText(secondary);
            btnSecondary.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismissThen(d, secondaryClick);
                }
            });
        }

        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.dimAmount = 0.6f;
            lp.gravity = Gravity.CENTER;
            w.setAttributes(lp);
            int width = (int) (a.getResources().getDisplayMetrics().widthPixels * 0.88f);
            if (width > dp(a, 420)) width = dp(a, 420);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        if (a.isFinishing() || a.isDestroyed()) return d;
        pressable(btnPrimary);
        pressable(btnSecondary);
        pressable(btnExtra);
        d.show();
        animateDialogIn(d, false);
        if (withInput) {
            et.postDelayed(new Runnable() {
                @Override
                public void run() {
                    InputMethodManager imm = (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT);
                }
            }, 200);
        }
        return d;
    }

    private static void hideKeyboard(Context ctx, View v) {
        try {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 沉浸式 / 状态栏避让 ----------------

    public static boolean isNight(Context ctx) {
        int mode = ctx.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    /**
     * 沉浸式 + 状态栏/导航栏避让。
     *
     * 分版本处理的原因：
     *  - API 21+ 才能设置 statusBarColor 与 LAYOUT_FULLSCREEN；
     *  - 状态栏图标反色（LIGHT_STATUS_BAR）要 API 23，导航栏反色要 API 26；
     *  - API 19/20 只有 FLAG_TRANSLUCENT_STATUS，状态栏是半透明黑底白字，
     *    因此浅色主题在 API 19-22 上仍保持深色状态栏，避免"白底白字看不见"。
     *
     * 避让用 WindowInsets 而不是固定 dp：刘海屏、手势导航、横屏切换都能自适应。
     */
    public static void applyEdgeToEdge(final Activity a, final View root) {
        final boolean night = isNight(a);
        Window w = a.getWindow();
        if (Build.VERSION.SDK_INT >= 21) {
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            if (Build.VERSION.SDK_INT >= 23) {
                w.setStatusBarColor(0x00000000);
            } else {
                // API 21-22 无法把状态栏图标改成深色：浅色主题下用品牌色条兜底
                w.setStatusBarColor(night ? 0x00000000 : a.getResources().getColor(R.color.accent));
            }
            if (Build.VERSION.SDK_INT >= 26) {
                w.setNavigationBarColor(0x00000000);
            } else {
                w.setNavigationBarColor(night ? 0x00000000 : 0xFF0A0B0F);
            }
            int vis = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (Build.VERSION.SDK_INT >= 23 && !night) {
                vis |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            if (Build.VERSION.SDK_INT >= 26 && !night) {
                vis |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            w.getDecorView().setSystemUiVisibility(vis);
        } else {
            w.addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
        }

        final int pl = root.getPaddingLeft();
        final int pt = root.getPaddingTop();
        final int pr = root.getPaddingRight();
        final int pb = root.getPaddingBottom();
        final int statusFallback = statusBarHeight(a);

        if (Build.VERSION.SDK_INT >= 20) {
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root,
                    new androidx.core.view.OnApplyWindowInsetsListener() {
                        @Override
                        public androidx.core.view.WindowInsetsCompat onApplyWindowInsets(
                                View v, androidx.core.view.WindowInsetsCompat insets) {
                            androidx.core.graphics.Insets bars =
                                    insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars());
                            // 键盘也算一种 inset：不处理的话输入框会被键盘顶住不动
                            androidx.core.graphics.Insets ime =
                                    insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime());
                            int top = bars.top > 0 ? bars.top : statusFallback;
                            int bottom = Math.max(bars.bottom, ime.bottom);
                            v.setPadding(pl, pt + top, pr, pb + bottom);
                            return insets;
                        }
                    });
            androidx.core.view.ViewCompat.requestApplyInsets(root);
        } else {
            root.setPadding(pl, pt + statusFallback, pr, pb);
        }
    }

    public static int statusBarHeight(Context ctx) {
        int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            return ctx.getResources().getDimensionPixelSize(id);
        }
        return dp(ctx, 24);
    }

    /**
     * 按压缩放反馈：按下 110ms 收到 0.95（立刻跟手），松手用弹簧回到 1（带一点回弹）。
     *
     * 用独立的 ObjectAnimator 动 scaleX/scaleY，而不是 view.animate()：
     * 页面入场、气泡入场走的是 ViewPropertyAnimator 的 alpha/translationY，
     * 两条通道互不取消，点一下正在入场的卡片不会把它留在半透明状态。
     * 标签去重：同一个 View 上只装一次监听（pressAll 会自动铺满整页）。
     */
    public static void pressable(final View v) {
        if (v == null) return;
        if (v.getTag(R.id.tag_pressable) != null) return;
        v.setTag(R.id.tag_pressable, Boolean.TRUE);
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View view, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        pressScale(view, 0.95f, 110L, Motion.EASE_OUT);
                        break;
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        pressScale(view, 1f, Motion.SPRING_SNAPPY.settleMs(), Motion.SPRING_SNAPPY);
                        break;
                    default:
                        break;
                }
                return false; // 不拦截 click
            }
        });
    }

    private static void pressScale(View view, float target, long duration, TimeInterpolator ip) {
        if (Motion.reduced(view.getContext())) {
            view.setScaleX(target);
            view.setScaleY(target);
            return;
        }
        Object old = view.getTag(R.id.tag_press_anim);
        if (old instanceof Animator) {
            try { ((Animator) old).cancel(); } catch (Throwable ignored) {}
        }
        ObjectAnimator a = ObjectAnimator.ofPropertyValuesHolder(view,
                PropertyValuesHolder.ofFloat(View.SCALE_X, view.getScaleX(), target),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, view.getScaleY(), target));
        a.setDuration(duration);
        a.setInterpolator(ip);
        view.setTag(R.id.tag_press_anim, a);
        a.start();
    }

    /** 把按压缩放铺到整棵视图树里所有"可点的东西"上（卡片、按钮、行）。 */
    public static void pressAll(View root) {
        if (root == null) return;
        if (root instanceof android.widget.AdapterView) return; // 列表项在各自 Adapter 里装
        if (isPressCandidate(root)) pressable(root);
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View child = g.getChildAt(i);
                if (child instanceof android.widget.AdapterView) continue;
                pressAll(child);
            }
        }
    }

    private static boolean isPressCandidate(View v) {
        if (v == null || v.getId() == R.id.panel_pager) return false;
        if (v instanceof EditText || v instanceof android.widget.CompoundButton
                || v instanceof android.widget.AbsListView
                || v instanceof android.widget.ScrollView
                || v instanceof android.widget.HorizontalScrollView) {
            return false;
        }
        if (!v.isClickable()) return false;
        if (v.getBackground() == null) return false;
        return true;
    }

    /**
     * 给 ListView / AbsListView 的"行"装按压缩放。
     *
     * 不能给每个行 View 单独 setOnTouchListener：ListView 的行默认不可点，
     * 手指抬起时列表会自己吃掉事件，行收不到 ACTION_UP 就一直缩着。
     * 所以在列表自身上监听 touch（返回 false 不拦截滚动/点击），
     * 按坐标找出被按住的那一行来缩放；滑动超过 touchSlop 立即复位。
     */
    public static void pressRowList(final android.widget.AbsListView lv) {
        if (lv == null || lv.getTag(R.id.tag_pressable) != null) return;
        lv.setTag(R.id.tag_pressable, Boolean.TRUE);
        final int slop = android.view.ViewConfiguration.get(lv.getContext()).getScaledTouchSlop();
        lv.setOnTouchListener(new View.OnTouchListener() {
            private View pressed;
            private float downX;
            private float downY;

            @Override
            public boolean onTouch(View v, android.view.MotionEvent e) {
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN: {
                        downX = e.getX();
                        downY = e.getY();
                        View child = pressTargetAt(lv, downX, downY);
                        pressed = child;
                        if (child != null) {
                            pressScale(child, 0.97f, 110L, Motion.EASE_OUT);
                        }
                        break;
                    }
                    case android.view.MotionEvent.ACTION_MOVE:
                        if (pressed != null && (Math.abs(e.getX() - downX) > slop
                                || Math.abs(e.getY() - downY) > slop)) {
                            pressScale(pressed, 1f, Motion.BASE, Motion.EMPHASIZED_DECELERATE);
                            pressed = null;
                        }
                        break;
                    case android.view.MotionEvent.ACTION_UP:
                    case android.view.MotionEvent.ACTION_CANCEL:
                        if (pressed != null) {
                            pressScale(pressed, 1f, Motion.SPRING_SNAPPY.settleMs(),
                                    Motion.SPRING_SNAPPY);
                            pressed = null;
                        }
                        break;
                    default:
                        break;
                }
                return false;
            }
        });
    }

    /**
     * 找出这一次按下应该缩放的视图。
     * 普通设备行的整行就是一张卡片；同名设备展开后，一个列表项里装着
     * 「堆叠头 + 多台设备」多张卡片，这时要缩放到手指真正按着的那张卡，
     * 不能把整组一起捏小。
     */
    private static View pressTargetAt(ViewGroup lv, float x, float y) {
        View row = childAt(lv, x, y);
        if (row == null) return null;
        View target = findMarked(row, x - row.getLeft(), y - row.getTop());
        return target != null ? target : row;
    }

    private static View findMarked(View v, float x, float y) {
        if (v == null || v.getVisibility() != View.VISIBLE
                || x < 0f || y < 0f || x > v.getWidth() || y > v.getHeight()) {
            return null;
        }
        if (v.getTag(R.id.tag_row_press_target) != null) return v;
        if (!(v instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.getVisibility() != View.VISIBLE) continue;
            View hit = findMarked(c,
                    x + g.getScrollX() - c.getLeft(),
                    y + g.getScrollY() - c.getTop());
            if (hit != null) return hit;
        }
        return null;
    }

    private static View childAt(ViewGroup lv, float x, float y) {
        for (int i = 0; i < lv.getChildCount(); i++) {
            View c = lv.getChildAt(i);
            if (x >= c.getLeft() && x <= c.getRight()
                    && y >= c.getTop() && y <= c.getBottom()) {
                return c;
            }
        }
        return null;
    }

    /** API 21+ 才支持 letterSpacing；大字号收紧、小标签放宽。 */
    public static void letterSpacing(TextView tv, float em) {
        if (tv == null) return;
        if (Build.VERSION.SDK_INT >= 21) {
            tv.setLetterSpacing(em);
        }
    }


    /**
     * 所有自绘弹窗的统一入场动画：
     *  - 居中对话框：从 0.94 缩放 + 淡入（不会顶到屏幕边缘）
     *  - 底部操作表：从下方 60dp 滑入 + 淡入
     * 只做入场，关闭仍然即时——用户点"取消/知道了"时不需要等待。
     */
    /**
     * AlertDialog 走 alertDialogTheme，而那个主题把 windowBackground 设成了透明，
     * 于是 Builder 弹出来的框没有卡片背景（文字看得见、二维码就露馅了）。
     * 这里补一层圆角卡片，并用 InsetDrawable 内缩，避免内容顶到圆角。
     */
    public static void frameAlert(androidx.appcompat.app.AlertDialog d) {
        if (d == null) return;
        try {
            Window w = d.getWindow();
            if (w == null) return;
            android.graphics.drawable.Drawable card =
                    d.getContext().getResources().getDrawable(R.drawable.bg_panel);
            w.setBackgroundDrawable(new android.graphics.drawable.InsetDrawable(
                    card, dp(d.getContext(), 8)));
        } catch (Throwable ignored) {
        }
    }

    public static void animateDialogIn(Dialog d, boolean fromBottom) {
        if (d instanceof AnimDialog) {
            ((AnimDialog) d).animateIn(fromBottom);
            return;
        }
        if (d == null) return;
        Window w = d.getWindow();
        if (w == null) return;
        final View decor = w.getDecorView();
        if (Motion.reduced(decor.getContext())) return;
        decor.animate().cancel();
        decor.setAlpha(0f);
        if (fromBottom) {
            decor.setTranslationY(dp(decor.getContext(), 96));
        } else {
            decor.setScaleX(0.86f);
            decor.setScaleY(0.86f);
        }
        decor.animate()
                .alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(Motion.SPRING_POP.settleMs())
                .setInterpolator(Motion.SPRING_POP)
                .start();
    }

    /**
     * 先播完退场动画再执行回调：避免「关闭文件弹层后立刻弹确认框」两层弹窗叠在同一位置。
     * 系统关闭动画时直接关闭并回调。
     */
    public static void dismissThen(Dialog d, final OnClick callback) {
        if (d instanceof AnimDialog) {
            ((AnimDialog) d).dismissThen(new Runnable() {
                @Override
                public void run() {
                    if (callback != null) callback.onClick();
                }
            });
            return;
        }
        if (d != null) d.dismiss();
        if (callback != null) callback.onClick();
    }

    /** 供手动添加/昵称输入使用：数字与小键盘友好。 */
    public static void numberKeyboard(EditText et) {
        et.setInputType(InputType.TYPE_CLASS_TEXT);
    }

    /** 底部弹出的简单操作表（"+" 菜单），避免 PopupMenu 在 API 19 上的位置问题。 */
    public static Dialog sheet(Activity a, String[] items, final OnClick[] callbacks) {
        return sheet(a, null, items, callbacks);
    }

    /** 带标题的底部操作表：用于"把这段文字发给谁"这类需要说明来意的选择。 */
    public static Dialog sheet(Activity a, String title, String[] items, final OnClick[] callbacks) {
        final Dialog d = new AnimDialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_sheet);
        int pad = dp(a, 12);
        root.setPadding(pad, dp(a, 8), pad, pad);

        // 顶部的小把手：提示这是一张"可以拖下来"的底部面板（视觉暗示，不拦截手势）
        View handle = new View(a);
        android.graphics.drawable.GradientDrawable handleBg =
                new android.graphics.drawable.GradientDrawable();
        handleBg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        handleBg.setCornerRadius(dp(a, 2));
        handleBg.setColor(a.getResources().getColor(R.color.stroke_strong));
        handle.setBackgroundDrawable(handleBg);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(a, 36), dp(a, 4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(a, 10);
        root.addView(handle, hlp);

        if (title != null && title.length() > 0) {
            TextView tvTitle = new TextView(a);
            tvTitle.setText(title);
            tvTitle.setTextSize(15);
            tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
            tvTitle.setTextColor(a.getResources().getColor(R.color.text));
            tvTitle.setPadding(dp(a, 14), 0, dp(a, 14), dp(a, 12));
            root.addView(tvTitle, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            TextView tv = new TextView(a);
            tv.setText(items[i]);
            tv.setTextColor(a.getResources().getColor(R.color.text));
            tv.setTextSize(15);
            tv.setGravity(Gravity.CENTER_VERTICAL);
            tv.setPadding(dp(a, 14), dp(a, 14), dp(a, 14), dp(a, 14));
            tv.setBackgroundResource(R.drawable.bg_btn_ghost);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(a, 8);
            root.addView(tv, lp);
            tv.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    OnClick cb = callbacks != null && idx < callbacks.length ? callbacks[idx] : null;
                    dismissThen(d, cb);
                }
            });
            pressable(tv);
            // 逐项上浮：整张面板先滑上来，条目再依次"冒出来"
            if (!Motion.reduced(a)) {
                tv.setAlpha(0f);
                tv.setTranslationY(dp(a, 16));
                tv.animate().alpha(1f).translationY(0f)
                        .setStartDelay(60L + i * 34L)
                        .setDuration(300L)
                        .setInterpolator(Motion.EMPHASIZED_DECELERATE)
                        .start();
            }
        }
        TextView cancel = new TextView(a);
        cancel.setText(a.getString(R.string.cancel));
        cancel.setTextColor(a.getResources().getColor(R.color.text_dim));
        cancel.setTextSize(14);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(0, dp(a, 12), 0, dp(a, 8));
        root.addView(cancel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        pressable(cancel);

        d.setContentView(root);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.dimAmount = 0.5f;
            lp.gravity = Gravity.BOTTOM;
            w.setAttributes(lp);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        if (a.isFinishing() || a.isDestroyed()) return d;
        d.show();
        animateDialogIn(d, true);
        return d;
    }

    /** 所有自绘弹窗的工厂：入场由 animateDialogIn / playDecorIn 负责，关闭时自己播退场。 */
    public static Dialog newDialog(Activity a) {
        return new AnimDialog(a);
    }

    /**
     * 二维码弹窗（「让对方扫这个」/「手机浏览器扫这个」）。
     *
     * 用和确认框同一套 AnimDialog + 布局，入场走弹簧、退场收一下再淡出；
     * 二维码在后台线程生成，生成完自己 spring 弹进来（避免主线程画 QR 卡顿）。
     */
    public static Dialog showQr(final Activity a, String title, String message,
                               final String payload, String button, final OnClick onClose) {
        final Dialog d = new AnimDialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_qr);
        d.setCanceledOnTouchOutside(true);
        ((TextView) d.findViewById(R.id.dlg_qr_title)).setText(title == null ? "" : title);
        ((TextView) d.findViewById(R.id.dlg_qr_sub)).setText(message == null ? "" : message);
        final ImageView iv = (ImageView) d.findViewById(R.id.dlg_qr_image);
        TextView close = (TextView) d.findViewById(R.id.dlg_qr_close);
        close.setText(button == null ? a.getString(R.string.know) : button);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissThen(d, onClose);
            }
        });
        pressable(close);
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.dimAmount = 0.6f;
            lp.gravity = Gravity.CENTER;
            w.setAttributes(lp);
            int width = (int) (a.getResources().getDisplayMetrics().widthPixels * 0.88f);
            if (width > dp(a, 420)) width = dp(a, 420);
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        if (a.isFinishing() || a.isDestroyed()) return d;
        d.show();
        animateDialogIn(d, false);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final android.graphics.Bitmap bm;
                try {
                    bm = QrUtil.encode(payload, 720);
                } catch (Throwable t) {
                    return;
                }
                if (bm == null) return;
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (a.isFinishing() || a.isDestroyed()) {
                            bm.recycle();
                            return;
                        }
                        iv.setImageBitmap(bm);
                        if (Motion.reduced(a)) {
                            iv.setAlpha(1f);
                            return;
                        }
                        iv.setAlpha(0f);
                        iv.setScaleX(0.82f);
                        iv.setScaleY(0.82f);
                        iv.animate().alpha(1f).scaleX(1f).scaleY(1f)
                                .setDuration(Motion.SPRING_POP.settleMs())
                                .setInterpolator(Motion.SPRING_POP).start();
                    }
                });
            }
        }, "lanmesh-qr").start();
        return d;
    }

    /**
     * 自绘弹窗：关闭时不是瞬间消失，而是 150ms 收一下 + 淡出，遮罩一起淡掉；
     * 中途销毁/动画被打断有 340ms 兜底，保证 onDismiss 一定回调。
     */
    private static final class AnimDialog extends Dialog {
        private boolean closing;
        private boolean gone;
        private ValueAnimator dimAnim;
        private float baseDim = 0.6f;
        private Runnable fallback;
        private int generation;

        AnimDialog(Context c) {
            super(c, R.style.DarkDialogTheme);
        }

        private void cancelFallback() {
            if (fallback != null) {
                Window w = getWindow();
                if (w != null) {
                    View d = w.getDecorView();
                    if (d != null) d.removeCallbacks(fallback);
                }
                fallback = null;
            }
        }

        private void cancelDim() {
            if (dimAnim != null) {
                try { dimAnim.cancel(); } catch (Throwable ignored) {}
                dimAnim = null;
            }
        }

        /** 遮罩从当前值渐变到 target（0 = 消掉）。进/出共用一条 dimAnimator，先 cancel 再起。 */
        private void fadeDimTo(float target, long duration, TimeInterpolator ip) {
            Window w = getWindow();
            if (w == null) return;
            try {
                WindowManager.LayoutParams cur = w.getAttributes();
                animateDim(cur.dimAmount, target, duration, ip);
            } catch (Throwable ignored) {
            }
        }

        private void animateDim(float start, float target, long duration, TimeInterpolator ip) {
            cancelDim();
            if (target <= 0.001f) {
                if (start <= 0.001f) return;
                target = 0f;
            }
            if (Math.abs(start - target) < 0.001f) return;
            final ValueAnimator a = ValueAnimator.ofFloat(start, target);
            a.setDuration(duration);
            a.setInterpolator(ip);
            a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator anim) {
                    try {
                        Window w2 = getWindow();
                        if (w2 == null) return;
                        WindowManager.LayoutParams lp = w2.getAttributes();
                        lp.dimAmount = (Float) anim.getAnimatedValue();
                        w2.setAttributes(lp);
                    } catch (Throwable ignored) {
                    }
                }
            });
            dimAnim = a;
            a.start();
        }

        /** 入场：弹簧缩放入场 + 遮罩从 0 渐显到目标值。 */
        void animateIn(boolean fromBottom) {
            Window w = getWindow();
            if (w == null) return;
            final View decor = w.getDecorView();
            Context c = decor.getContext();
            if (Motion.reduced(c)) return;
            cancelFallback();
            cancelDim();
            try {
                WindowManager.LayoutParams lp = w.getAttributes();
                float target = lp.dimAmount;
                if (target > 0f) {
                    baseDim = target;
                    lp.dimAmount = 0f;
                    w.setAttributes(lp);
                    animateDim(0f, target, fromBottom ? 320L : 260L, Motion.EMPHASIZED_DECELERATE);
                } else {
                    animateDim(0f, baseDim, fromBottom ? 320L : 260L, Motion.EMPHASIZED_DECELERATE);
                }
            } catch (Throwable ignored) {
            }
            decor.animate().cancel();
            decor.setAlpha(0f);
            decor.setScaleX(1f);
            decor.setScaleY(1f);
            decor.setTranslationY(0f);
            if (fromBottom) {
                decor.setTranslationY(dp(c, 96));
            } else {
                decor.setScaleX(0.86f);
                decor.setScaleY(0.86f);
            }
            decor.animate()
                    .alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                    .setDuration(Motion.SPRING_POP.settleMs())
                    .setInterpolator(Motion.SPRING_POP)
                    .start();
        }

        @Override
        public void show() {
            cancelFallback();
            cancelDim();
            closing = false;
            gone = false;
            generation++;
            super.show();
        }

        private void dismissNow() {
            if (gone) return;
            gone = true;
            closing = true;
            cancelFallback();
            cancelDim();
            try {
                super.dismiss();
            } catch (Throwable ignored) {
            }
        }

        private static void runAfter(Runnable after) {
            if (after == null) return;
            try { after.run(); } catch (Throwable ignored) {}
        }

        private void scheduleFallback(final int gen, final Runnable after, View decor) {
            fallback = new Runnable() {
                @Override
                public void run() {
                    fallback = null;
                    if (gen != generation || gone) return;
                    dismissNow();
                    runAfter(after);
                }
            };
            decor.postDelayed(fallback, 340L);
        }

        @Override
        public void dismiss() {
            if (closing || gone) return;
            Window w = getWindow();
            if (w == null || Motion.reduced(getContext())) {
                dismissNow();
                return;
            }
            closing = true;
            final int gen = ++generation;
            cancelFallback();
            cancelDim();
            final View decor = w.getDecorView();
            decor.animate().cancel();
            decor.animate()
                    .alpha(0f)
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(150L)
                    .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            if (gen == generation) dismissNow();
                        }
                    })
                    .start();
            fadeDimTo(0f, 150L, Motion.EMPHASIZED_ACCELERATE);
            scheduleFallback(gen, null, decor);
        }

        /** 退场动画播完后再执行 after（新弹窗等），避免两层弹窗在同一位置上叠着。 */
        void dismissThen(final Runnable after) {
            if (after == null) {
                dismiss();
                return;
            }
            if (closing || gone) return;
            Window w = getWindow();
            if (w == null || Motion.reduced(getContext())) {
                dismissNow();
                runAfter(after);
                return;
            }
            closing = true;
            final int gen = ++generation;
            cancelFallback();
            cancelDim();
            final View decor = w.getDecorView();
            decor.animate().cancel();
            decor.animate()
                    .alpha(0f)
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(150L)
                    .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != generation) return;
                            boolean wasGone = gone;
                            dismissNow();
                            if (!wasGone) runAfter(after);
                        }
                    })
                    .start();
            fadeDimTo(0f, 150L, Motion.EMPHASIZED_ACCELERATE);
            scheduleFallback(gen, after, decor);
        }
    }
}
