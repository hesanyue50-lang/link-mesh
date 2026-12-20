package com.jiuyue.lanmesh.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.jiuyue.lanmesh.R;
import com.jiuyue.lanmesh.model.Peer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 设备列表适配器。
 *
 * 刻意使用 ListView + BaseAdapter 而不是 RecyclerView：
 *  - RecyclerView 会额外引入 recyclerview + collection 依赖，增大 API 19 冷启动开销；
 *  - 设备列表通常 < 20 项，ListView 的复用完全够用，且 API 19 上更稳定。
 *
 * 同名设备（同一昵称）摞成一叠：折叠时只显示一个「堆叠」行；
 * 点开时整组仍是同一个列表项，子行装在堆叠头下面的容器里，
 * 容器高度从 0 连续长到自然高度，下面所有设备跟着平滑下移；
 * 收起时反过来，容器高度和子行一起收回。不再插入/删除整行，
 * 所以相邻的设备卡不会在点击瞬间跳一下。
 */
public class PeerAdapter extends BaseAdapter {

    /** 单台设备（普通行）。 */
    public static final int TYPE_PEER = 0;
    /** 同名设备组：展开后也还是这一行，内部包含堆叠头和子行容器。 */
    public static final int TYPE_STACK = 1;

    /** 子行被点击/长按的回调。 */
    public interface Listener {
        void onPeerClick(Peer p);
        void onPeerLongClick(Peer p);
    }

    private final Context ctx;
    private final List<Peer> raw = new ArrayList<Peer>();
    private final List<Row> rows = new ArrayList<Row>();
    /** 哪些同名组是展开的（按小写昵称记）。刷新列表时不丢展开状态。 */
    private final Set<String> expanded = new HashSet<String>();
    /** 已经出现过（且已装饰过）的行 key，用来判断哪一行是"新来的"。 */
    private final Set<String> knownKeys = new HashSet<String>();
    /** 还没被绑定到屏幕上的行：rowKey -> 入场延迟（ms）。 */
    private final Map<String, Long> pendingReveal = new HashMap<String, Long>();
    private Listener listener;

    private static final class Row {
        final int kind;
        /** 显示用的名字（多台时取第一台的写法）。 */
        final String name;
        /** 分组键（小写，大小写不敏感地归到一摞）。 */
        final String key;
        final List<Peer> members;

        Row(int kind, String name, String key, List<Peer> members) {
            this.kind = kind;
            this.name = name;
            this.key = key;
            this.members = members;
        }
    }

    public PeerAdapter(Context ctx) {
        this.ctx = ctx;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void setData(List<Peer> peers) {
        raw.clear();
        if (peers != null) raw.addAll(peers);
        rebuild();
    }

    private static String rowKey(Row r) {
        if (r.kind == TYPE_STACK) return "s|" + r.key;
        Peer p = r.members.get(0);
        String id = p.deviceId != null ? p.deviceId : p.address();
        return "p|" + id;
    }

    /**
     * 按昵称分组重建行。组的顺序 = 第一次出现的位置，
     * 所以 PeerRegistry 给的排序（在线 > 信任 > 最近活跃）仍然生效。
     * 分组键统一转小写：查重那边是 equalsIgnoreCase，两边标准要一致。
     */
    private void rebuild() {
        rows.clear();
        LinkedHashMap<String, List<Peer>> groups = new LinkedHashMap<String, List<Peer>>();
        for (Peer p : raw) {
            String dn = p.displayName() == null ? "" : p.displayName().trim();
            String key = dn.toLowerCase(java.util.Locale.ROOT);
            List<Peer> g = groups.get(key);
            if (g == null) {
                g = new ArrayList<Peer>();
                groups.put(key, g);
            }
            g.add(p);
        }
        // 已经散掉的分组键不留着（不然以后同名设备回来了会「自己」展开）
        expanded.retainAll(groups.keySet());
        for (Map.Entry<String, List<Peer>> e : groups.entrySet()) {
            String key = e.getKey();
            List<Peer> g = e.getValue();
            String label = g.get(0).displayName() == null ? "" : g.get(0).displayName().trim();
            if (g.size() <= 1) {
                rows.add(new Row(TYPE_PEER, label, key, g));
            } else {
                rows.add(new Row(TYPE_STACK, label, key, g));
            }
        }
        // 标出新行：route 到屏幕上的第一次绑定再播入场，避免"还没出现就播完了"
        Set<String> currentKeys = new HashSet<String>();
        int fresh = 0;
        for (Row r : rows) {
            String rk = rowKey(r);
            currentKeys.add(rk);
            if (!knownKeys.contains(rk) && !pendingReveal.containsKey(rk)) {
                pendingReveal.put(rk, Math.min(180L, fresh * 36L));
                fresh++;
            }
        }
        pendingReveal.keySet().retainAll(currentKeys);
        knownKeys.clear();
        knownKeys.addAll(currentKeys);
        notifyDataSetChanged();
    }

    private Row rowForKey(String key) {
        for (Row r : rows) {
            if (r.kind == TYPE_STACK && r.key.equals(key)) return r;
        }
        return null;
    }

    /** 展开 / 收起一叠。只有堆叠行（TYPE_STACK）有效。 */
    public void toggleStack(int position, View rowView) {
        if (position < 0 || position >= rows.size()) return;
        Row r = rows.get(position);
        if (r.kind != TYPE_STACK) return;
        toggleKey(r.key, rowView);
    }

    /** 兼容旧调用点：没有视野内行时只改状态（下次绑定直接显示目标状态）。 */
    public void toggleKey(String key) {
        toggleKey(key, null);
    }

    /** 堆叠行的分组键；普通行返回 null。 */
    public String stackKeyAt(int position) {
        if (position < 0 || position >= rows.size()) return null;
        Row r = rows.get(position);
        return r.kind == TYPE_STACK ? r.key : null;
    }

    public boolean isExpandedKey(String key) {
        return key != null && expanded.contains(key);
    }

    /**
     * 切换某个同名组的展开状态。状态立刻写入（刷新列表时不丢），
     * 可见的视图则从当前进度平滑过渡到目标进度；动画可被下一次点击中途接管。
     */
    private void toggleKey(String key, View rowView) {
        if (key == null) return;
        final boolean expand = !expanded.contains(key);
        if (expand) expanded.add(key); else expanded.remove(key);
        StackHolder h = rowView != null && rowView.getTag() instanceof StackHolder
                ? (StackHolder) rowView.getTag() : null;
        if (h == null) return;
        Row r = rowForKey(key);
        if (r != null) bindStackHeader(r, h, expand);
        startStackAnim(rowView, h, expand ? 1f : 0f);
    }

    /** 这一行是不是「同名堆叠」。 */
    public boolean isStack(int position) {
        return position >= 0 && position < rows.size() && rows.get(position).kind == TYPE_STACK;
    }

    /** 单台设备行返回这台设备；堆叠行返回 null。 */
    public Peer getPeerAt(int position) {
        if (position < 0 || position >= rows.size()) return null;
        Row r = rows.get(position);
        if (r.kind == TYPE_STACK || r.members == null || r.members.isEmpty()) return null;
        return r.members.get(0);
    }

    /** 兼容旧调用点：等价于 getPeerAt。 */
    public Peer getItemAt(int position) {
        return getPeerAt(position);
    }

    @Override
    public int getCount() {
        return rows.size();
    }

    @Override
    public Object getItem(int position) {
        return getPeerAt(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public int getViewTypeCount() {
        return 2;
    }

    @Override
    public int getItemViewType(int position) {
        if (position < 0 || position >= rows.size()) return TYPE_PEER;
        return rows.get(position).kind;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Row r = rows.get(position);
        String rk = rowKey(r);
        Long pending = pendingReveal.remove(rk);
        boolean animateIn = pending != null;
        long delay = pending == null ? 0L : pending.longValue();
        if (r.kind == TYPE_STACK) return getStackView(r, rk, animateIn, delay, convertView, parent);
        return getPeerView(r, rk, animateIn, delay, convertView, parent);
    }

    /** 绑定前把复用的行恢复干净；同一行的正在播的入场不打断。 */
    private static void resetIfReused(View v, String oldKey, String newKey) {
        if (newKey != null && newKey.equals(oldKey)) return;
        v.animate().cancel();
        v.setAlpha(1f);
        v.setTranslationX(0f);
        v.setTranslationY(0f);
        v.setScaleX(1f);
        v.setScaleY(1f);
    }

    private View getStackView(Row r, String rk, boolean animateIn, long delay,
                              View convertView, ViewGroup parent) {
        StackHolder h;
        boolean reused = convertView != null && convertView.getTag() instanceof StackHolder;
        if (!reused) {
            convertView = LayoutInflater.from(ctx).inflate(R.layout.item_peer_stack, parent, false);
            h = new StackHolder();
            h.name = (TextView) convertView.findViewById(R.id.tv_name);
            h.sub = (TextView) convertView.findViewById(R.id.tv_sub);
            h.badge = (TextView) convertView.findViewById(R.id.tv_badge);
            h.icon = (TextView) convertView.findViewById(R.id.tv_stack_icon);
            h.edge1 = convertView.findViewById(R.id.view_stack_edge1);
            h.edge2 = convertView.findViewById(R.id.view_stack_edge2);
            h.children = (LinearLayout) convertView.findViewById(R.id.stack_children);
            h.edge1H = h.edge1 != null && h.edge1.getLayoutParams() != null
                    ? h.edge1.getLayoutParams().height : 0;
            h.edge2H = h.edge2 != null && h.edge2.getLayoutParams() != null
                    ? h.edge2.getLayoutParams().height : 0;
            View headerCard = convertView.findViewById(R.id.stack_header);
            if (headerCard != null) {
                headerCard.setTag(R.id.tag_row_press_target, Boolean.TRUE);
            }
            convertView.setTag(h);
        } else {
            h = (StackHolder) convertView.getTag();
        }
        boolean sameRow = rk.equals(h.rowKey);
        if (!sameRow) {
            cancelStackAnim(h);
            resetIfReused(convertView, h.rowKey, rk);
        }
        h.rowKey = rk;

        boolean open = expanded.contains(r.key);
        bindStackHeader(r, h, open);

        // 动画途中列表刷新会再次走到这里：保留正在播放的状态和子行，
        // 只更新头部的在线数/文案，等动画自己结束时再落定。
        if (sameRow && h.anim != null && h.anim.isRunning()) {
            return convertView;
        }
        bindChildren(h, r);
        applyStackFinal(h, open);
        if (animateIn) Motion.reveal(convertView, delay, 14f);
        return convertView;
    }

    private void bindStackHeader(Row r, StackHolder h, boolean open) {
        long now = System.currentTimeMillis();
        int online = 0;
        for (Peer p : r.members) if (p.isOnline(now)) online++;
        h.name.setText(r.name);
        h.sub.setText(r.members.size() + " 台同名设备 · "
                + (open ? "点一下收起" : "点一下展开看是哪一台"));
        h.badge.setText(online > 0 ? ("" + online + " 台在线") : "都不在线");
        h.badge.setTextColor(ctx.getResources().getColor(online > 0 ? R.color.accent : R.color.text_faint));
        h.icon.setTextColor(ctx.getResources().getColor(online > 0 ? R.color.accent : R.color.text_faint));
    }

    /** 把这一组里的每台设备做成行，摆在堆叠头下面的容器里（折叠时容器高度为 0）。 */
    private void bindChildren(StackHolder h, Row r) {
        if (h.children == null) return;
        h.children.removeAllViews();
        final int n = r.members.size();
        final int indent = Ui.dp(ctx, 18f);
        final int gap = Ui.dp(ctx, 8f);
        for (int i = 0; i < n; i++) {
            final Peer p = r.members.get(i);
            View child = LayoutInflater.from(ctx).inflate(R.layout.item_peer, h.children, false);
            Holder ch = new Holder();
            initHolder(child, ch);
            ch.rowKey = "c|" + r.key + "|" + (p.deviceId != null ? p.deviceId : p.address());
            child.setTag(ch);
            child.setPadding(indent, 0, 0, i == n - 1 ? 0 : gap);
            bindPeerContent(ch, p, true);
            View card = child.findViewById(R.id.peer_card);
            if (card != null) card.setTag(R.id.tag_row_press_target, Boolean.TRUE);
            final Peer peer = p;
            child.setClickable(true);
            child.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (listener != null) listener.onPeerClick(peer);
                }
            });
            child.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    if (listener != null) listener.onPeerLongClick(peer);
                    return true;
                }
            });
            h.children.addView(child);
        }
    }

    private void startStackAnim(final View rowView, final StackHolder h, final float target) {
        cancelStackAnim(h);
        final boolean open = target >= 0.5f;
        if (Motion.reduced(ctx)) {
            applyStackFinal(h, open);
            return;
        }
        int rowWidth = rowView.getWidth();
        if (rowWidth <= 0) rowWidth = rowView.getMeasuredWidth();
        if (rowWidth <= 0) {
            applyStackFinal(h, open);
            return;
        }
        // 每次从当前进度起步：中途反点也能无缝折回，不会先跳回 0 再展开。
        final float from = Math.max(0f, Math.min(1f, h.progress));
        h.fullHeight = measureChildrenHeight(h, rowWidth);
        if (h.fullHeight <= 0 || Math.abs(target - from) < 0.001f) {
            applyStackFinal(h, open);
            return;
        }
        if (h.children != null) h.children.setVisibility(View.VISIBLE);
        if (h.edge1 != null) h.edge1.setVisibility(View.VISIBLE);
        if (h.edge2 != null) h.edge2.setVisibility(View.VISIBLE);
        applyStackProgress(h, from);

        final ValueAnimator a = ValueAnimator.ofFloat(from, target);
        int children = h.children == null ? 0 : h.children.getChildCount();
        long base = open ? Math.min(480L, 300L + 24L * children)
                : Math.min(400L, 260L + 18L * children);
        a.setDuration(Math.max(150L, Math.round(base * Math.abs(target - from))));
        a.setInterpolator(open ? Motion.EMPHASIZED_DECELERATE : Motion.EMPHASIZED_ACCELERATE);
        a.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator anim) {
                if (h.anim != a) return;
                applyStackProgress(h, (Float) anim.getAnimatedValue());
            }
        });
        a.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                // 已被新的一次点击接管时，旧动画的收尾不能再覆盖新状态
                if (h.anim != a) return;
                h.anim = null;
                applyStackFinal(h, open);
            }
        });
        h.anim = a;
        a.start();
    }

    private static void cancelStackAnim(StackHolder h) {
        if (h == null || h.anim == null) return;
        ValueAnimator a = h.anim;
        h.anim = null;
        a.cancel();
    }

    /** 在给定宽度下量出子行容器的自然高度（不依赖它当前已经被设成 0 还是 wrap）。 */
    private int measureChildrenHeight(StackHolder h, int rowWidth) {
        if (h.children == null || rowWidth <= 0) return 0;
        int width = rowWidth - h.children.getPaddingLeft() - h.children.getPaddingRight();
        h.children.measure(
                View.MeasureSpec.makeMeasureSpec(Math.max(0, width), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        return h.children.getMeasuredHeight();
    }

    /** 当前进度：0 = 完全折叠，1 = 完全展开。高度、露边、子行透明/位移都由它统一驱动。 */
    private void applyStackProgress(StackHolder h, float progress) {
        final float p = Math.max(0f, Math.min(1f, progress));
        h.progress = p;
        if (h.children == null) return;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) h.children.getLayoutParams();
        int targetH = Math.round(h.fullHeight * p);
        if (lp.height != targetH) {
            lp.height = targetH;
            h.children.requestLayout();
        }
        setEdgeProgress(h.edge1, h.edge1H, p);
        setEdgeProgress(h.edge2, h.edge2H, p);

        float alpha = Math.min(1f, p * 1.3f);
        float shift = -Ui.dp(ctx, 12f) * (1f - p);
        for (int i = 0; i < h.children.getChildCount(); i++) {
            View c = h.children.getChildAt(i);
            c.setAlpha(alpha);
            c.setTranslationX(shift);
        }
    }

    private static void setEdgeProgress(View edge, int fullH, float p) {
        if (edge == null) return;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) edge.getLayoutParams();
        int h = Math.round(fullH * (1f - p));
        if (lp.height != h) {
            lp.height = h;
            edge.requestLayout();
        }
        edge.setAlpha(Math.max(0f, 1f - p));
    }

    /** 动画结束（或减弱动效 / 行刚绑定）时的最终静止形态。 */
    private void applyStackFinal(StackHolder h, boolean open) {
        cancelStackAnim(h);
        h.progress = open ? 1f : 0f;
        if (h.children == null) return;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) h.children.getLayoutParams();
        if (open) {
            h.children.setVisibility(View.VISIBLE);
            if (lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                h.children.requestLayout();
            }
            for (int i = 0; i < h.children.getChildCount(); i++) {
                View c = h.children.getChildAt(i);
                c.setAlpha(1f);
                c.setTranslationX(0f);
            }
            if (h.edge1 != null) {
                h.edge1.setVisibility(View.GONE);
                h.edge1.setAlpha(1f);
            }
            if (h.edge2 != null) {
                h.edge2.setVisibility(View.GONE);
                h.edge2.setAlpha(1f);
            }
        } else {
            if (lp.height != 0) {
                lp.height = 0;
                h.children.requestLayout();
            }
            h.children.setVisibility(View.GONE);
            for (int i = 0; i < h.children.getChildCount(); i++) {
                View c = h.children.getChildAt(i);
                c.setAlpha(1f);
                c.setTranslationX(0f);
            }
            showEdge(h.edge1, h.edge1H);
            showEdge(h.edge2, h.edge2H);
        }
    }

    private static void showEdge(View edge, int fullH) {
        if (edge == null) return;
        edge.setVisibility(View.VISIBLE);
        edge.setAlpha(1f);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) edge.getLayoutParams();
        if (lp.height != fullH) {
            lp.height = fullH;
            edge.requestLayout();
        }
    }

    private View getPeerView(Row r, String rk, boolean animateIn, long delay,
                             View convertView, ViewGroup parent) {
        Holder h;
        boolean reused = convertView != null && convertView.getTag() instanceof Holder;
        if (!reused) {
            convertView = LayoutInflater.from(ctx).inflate(R.layout.item_peer, parent, false);
            h = new Holder();
            initHolder(convertView, h);
            convertView.setTag(h);
        } else {
            h = (Holder) convertView.getTag();
        }
        resetIfReused(convertView, h.rowKey, rk);
        h.rowKey = rk;
        convertView.setPadding(0, 0, 0, Ui.dp(ctx, 8f));

        Peer p = r.members.get(0);
        bindPeerContent(h, p, false);
        if (animateIn) Motion.reveal(convertView, delay, 14f);
        return convertView;
    }

    private static void initHolder(View v, Holder h) {
        h.dot = (TextView) v.findViewById(R.id.tv_dot);
        h.name = (TextView) v.findViewById(R.id.tv_name);
        h.sub = (TextView) v.findViewById(R.id.tv_sub);
        h.badge = (TextView) v.findViewById(R.id.tv_badge);
    }

    /** 同一套设备卡绑定：普通行和展开后的子行只是副标题/缩进不同。 */
    private void bindPeerContent(Holder h, Peer p, boolean child) {
        long now = System.currentTimeMillis();
        boolean online = p.isOnline(now);
        h.name.setText(p.displayName());
        h.dot.setTextColor(ctx.getResources().getColor(online ? R.color.accent : R.color.text_faint));

        if (child) {
            // 展开后要能区分"这一台是哪一台、怎么连上的"
            h.sub.setText(p.connLabel() + " · " + p.address());
        } else {
            // 行里只讲人话：在线就能点进去传，不在线就说明现在传不了。
            // 设备编号 / IP 这些技术信息收进长按的「设备信息」里。
            h.sub.setText(online ? "点一下开始传" : "现在不在线");
        }

        if (!online) {
            h.badge.setText(R.string.conn_offline);
            h.badge.setTextColor(ctx.getResources().getColor(R.color.text_faint));
        } else if (p.isLocalSend()) {
            // LocalSend 没有"信任"这一层，标成待确认会误导用户去等确认
            h.badge.setText("可接收");
            h.badge.setTextColor(ctx.getResources().getColor(R.color.accent));
        } else if (!p.trusted) {
            h.badge.setText("待确认");
            h.badge.setTextColor(ctx.getResources().getColor(R.color.warn));
        } else {
            h.badge.setText(R.string.conn_direct);
            h.badge.setTextColor(ctx.getResources().getColor(R.color.accent));
        }
    }

    private static class Holder {
        String rowKey;
        TextView dot;
        TextView name;
        TextView sub;
        TextView badge;
    }

    private static class StackHolder {
        String rowKey;
        View edge1;
        View edge2;
        TextView icon;
        TextView name;
        TextView sub;
        TextView badge;
        LinearLayout children;
        int edge1H;
        int edge2H;
        float progress = 0f;
        int fullHeight = 0;
        ValueAnimator anim;
    }
}
