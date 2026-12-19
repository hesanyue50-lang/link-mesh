package com.jiuyue.lanmesh.ui;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;

import com.jiuyue.lanmesh.R;
import com.jiuyue.lanmesh.model.Peer;

import java.util.ArrayList;
import java.util.Collections;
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
 * 同名设备（同一昵称）会摞成一叠：第一行是「堆叠」，点一下原地展开，
 * 把这一叠里的每台设备单独列出来，并标注各自是怎么连上的（局域网 / 手动添加 /
 * LocalSend / 上次连过）。再点一下收起。
 */
public class PeerAdapter extends BaseAdapter {

    /** 单台设备（普通行）。 */
    public static final int TYPE_PEER = 0;
    /** 同名设备的堆叠（折叠状态下的那一行）。 */
    public static final int TYPE_STACK = 1;
    /** 堆叠点开后的其中一台。 */
    public static final int TYPE_CHILD = 2;

    private final Context ctx;
    private final List<Peer> raw = new ArrayList<Peer>();
    private final List<Row> rows = new ArrayList<Row>();
    /** 哪些同名组是展开的（按昵称记）。刷新列表时不丢展开状态。 */
    private final Set<String> expanded = new HashSet<String>();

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

    public void setData(List<Peer> peers) {
        raw.clear();
        if (peers != null) raw.addAll(peers);
        rebuild();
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
                continue;
            }
            rows.add(new Row(TYPE_STACK, label, key, g));
            if (expanded.contains(key)) {
                for (Peer p : g) {
                    rows.add(new Row(TYPE_CHILD, label, key, Collections.singletonList(p)));
                }
            }
        }
        notifyDataSetChanged();
    }

    /** 展开 / 收起一叠。只有堆叠行（TYPE_STACK）有效。 */
    public void toggleStack(int position) {
        if (position < 0 || position >= rows.size()) return;
        Row r = rows.get(position);
        if (r.kind != TYPE_STACK) return;
        if (!expanded.remove(r.key)) expanded.add(r.key);
        rebuild();
    }

    /** 这一行是不是「同名堆叠」（折叠着的那一行）。 */
    public boolean isStack(int position) {
        return position >= 0 && position < rows.size() && rows.get(position).kind == TYPE_STACK;
    }

    /** 单台设备行（普通行 / 展开后的子行）返回这台设备；堆叠行返回 null。 */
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
        return 3;
    }

    @Override
    public int getItemViewType(int position) {
        if (position < 0 || position >= rows.size()) return TYPE_PEER;
        return rows.get(position).kind;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Row r = rows.get(position);
        if (r.kind == TYPE_STACK) return getStackView(r, convertView, parent);
        return getPeerView(r, convertView, parent);
    }

    private View getStackView(Row r, View convertView, ViewGroup parent) {
        StackHolder h;
        if (convertView == null || !(convertView.getTag() instanceof StackHolder)) {
            convertView = LayoutInflater.from(ctx).inflate(R.layout.item_peer_stack, parent, false);
            h = new StackHolder();
            h.name = (TextView) convertView.findViewById(R.id.tv_name);
            h.sub = (TextView) convertView.findViewById(R.id.tv_sub);
            h.badge = (TextView) convertView.findViewById(R.id.tv_badge);
            h.icon = (TextView) convertView.findViewById(R.id.tv_stack_icon);
            convertView.setTag(h);
        } else {
            h = (StackHolder) convertView.getTag();
        }

        long now = System.currentTimeMillis();
        int online = 0;
        for (Peer p : r.members) if (p.isOnline(now)) online++;
        boolean open = expanded.contains(r.key);

        h.name.setText(r.name);
        h.sub.setText(r.members.size() + " 台同名设备 · " + (open ? "点一下收起" : "点一下展开看是哪一台"));
        h.badge.setText(online > 0 ? ("" + online + " 台在线") : "都不在线");
        h.badge.setTextColor(ctx.getResources().getColor(online > 0 ? R.color.accent : R.color.text_faint));
        h.icon.setTextColor(ctx.getResources().getColor(online > 0 ? R.color.accent : R.color.text_faint));
        return convertView;
    }

    private View getPeerView(Row r, View convertView, ViewGroup parent) {
        Holder h;
        if (convertView == null || !(convertView.getTag() instanceof Holder)) {
            convertView = LayoutInflater.from(ctx).inflate(R.layout.item_peer, parent, false);
            h = new Holder();
            h.dot = (TextView) convertView.findViewById(R.id.tv_dot);
            h.name = (TextView) convertView.findViewById(R.id.tv_name);
            h.sub = (TextView) convertView.findViewById(R.id.tv_sub);
            h.badge = (TextView) convertView.findViewById(R.id.tv_badge);
            convertView.setTag(h);
        } else {
            h = (Holder) convertView.getTag();
        }

        Peer p = r.members.get(0);
        long now = System.currentTimeMillis();
        boolean online = p.isOnline(now);
        boolean child = r.kind == TYPE_CHILD;

        // 展开的子行往右缩进一截，看得出它属于上面那叠
        int indent = child ? Math.round(18 * ctx.getResources().getDisplayMetrics().density) : 0;
        convertView.setPadding(indent, 0, 0, Math.round(8 * ctx.getResources().getDisplayMetrics().density));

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
        return convertView;
    }

    private static class Holder {
        TextView dot;
        TextView name;
        TextView sub;
        TextView badge;
    }

    private static class StackHolder {
        TextView icon;
        TextView name;
        TextView sub;
        TextView badge;
    }
}
