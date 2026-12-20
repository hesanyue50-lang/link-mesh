package com.jiuyue.lanmesh.ui;

import android.content.Context;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.jiuyue.lanmesh.R;
import com.jiuyue.lanmesh.core.Util;
import com.jiuyue.lanmesh.model.ChatMessage;
import com.jiuyue.lanmesh.model.Peer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 消息列表适配器。
 *
 * 只用一个布局 + 运行时改 gravity/背景，避免两套 item 布局带来的
 * inflate 开销（API 19 低端机上每个额外布局都是一次 XML 解析）。
 */
public class MessageAdapter extends BaseAdapter {

    private final Context ctx;
    private final List<ChatMessage> data = new ArrayList<ChatMessage>();
    /** 还没绑定过的消息：msgId -> 入场延迟（ms）。新消息延迟 0；首次串行加载做 stagger。 */
    private final Map<String, Long> pendingReveal = new HashMap<String, Long>();
    /** 首次加载时已绑定消息的计数：按"实际出现在屏幕上"的顺序给延迟，长会话不会全挤在封顶值。 */
    private int initialRevealCounter;
    private Peer peer;

    public MessageAdapter(Context ctx) {
        this.ctx = ctx;
    }

    public void setPeer(Peer p) {
        this.peer = p;
        notifyDataSetChanged();
    }

    public void setData(List<ChatMessage> list) {
        data.clear();
        if (list != null) data.addAll(list);
        pendingReveal.clear();
        initialRevealCounter = 0;
        notifyDataSetChanged();
    }

    /** 首次加载：按顺序给每条消息排一个递增延迟，整屏消息依次浮出来。 */
    public void setDataAnimated(List<ChatMessage> list) {
        data.clear();
        if (list != null) data.addAll(list);
        pendingReveal.clear();
        initialRevealCounter = 0;
        for (int i = 0; i < data.size(); i++) {
            ChatMessage m = data.get(i);
            if (m.msgId == null) continue;
            // -1 = 排队等第一次被绑定时，按绑定顺序算延迟
            pendingReveal.put(m.msgId, -1L);
        }
        notifyDataSetChanged();
    }

    public void add(ChatMessage m) {
        for (int i = 0; i < data.size(); i++) {
            if (data.get(i).msgId.equals(m.msgId)) {
                data.set(i, m);
                notifyDataSetChanged();
                return;
            }
        }
        data.add(m);
        if (m.msgId != null) pendingReveal.put(m.msgId, 0L);
        notifyDataSetChanged();
    }

    public void update(ChatMessage m) {
        for (int i = 0; i < data.size(); i++) {
            if (data.get(i).msgId.equals(m.msgId)) {
                // 保持引用一致：Bus 传来的是同一个对象时可直接替换
                data.set(i, m);
                notifyDataSetChanged();
                return;
            }
        }
        // 未在列表中（例如接收文件消息比 UI 先完成），补进来
        data.add(m);
        if (m.msgId != null) pendingReveal.put(m.msgId, 0L);
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return data.size();
    }

    @Override
    public Object getItem(int position) {
        return data.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Holder h;
        if (convertView == null) {
            convertView = LayoutInflater.from(ctx).inflate(R.layout.item_message, parent, false);
            h = new Holder();
            h.root = (LinearLayout) convertView.findViewById(R.id.msg_root);
            h.meta = (TextView) convertView.findViewById(R.id.msg_meta);
            h.bubble = convertView.findViewById(R.id.msg_bubble);
            h.body = (TextView) convertView.findViewById(R.id.msg_body);
            h.fileBox = convertView.findViewById(R.id.msg_file_box);
            h.fileName = (TextView) convertView.findViewById(R.id.msg_file_name);
            h.fileInfo = (TextView) convertView.findViewById(R.id.msg_file_info);
            h.progress = (ProgressBar) convertView.findViewById(R.id.msg_progress);
            h.fileStatus = (TextView) convertView.findViewById(R.id.msg_file_status);
            h.fileActions = convertView.findViewById(R.id.msg_file_actions);
            h.btnPauseResume = (TextView) convertView.findViewById(R.id.btn_pause_resume);
            h.btnCancelTransfer = (TextView) convertView.findViewById(R.id.btn_cancel_transfer);
            convertView.setTag(h);
        } else {
            h = (Holder) convertView.getTag();
        }

        ChatMessage m = data.get(position);
        Long pendingDelay = m.msgId == null ? null : pendingReveal.remove(m.msgId);
        boolean animateIn = pendingDelay != null;
        boolean freshMessage = pendingDelay != null && pendingDelay.longValue() >= 0L;
        long animDelay = 0L;
        if (pendingDelay != null) {
            if (pendingDelay.longValue() < 0L) {
                animDelay = Math.min(180L, initialRevealCounter * 26L);
                initialRevealCounter++;
            } else {
                animDelay = pendingDelay.longValue();
            }
        }
        boolean sameRow = m.msgId != null && m.msgId.equals(h.rowKey);
        if (!sameRow) {
            // 复用的行先归零，免得上一条的淡入/缩放残留到新内容上
            convertView.animate().cancel();
            convertView.setAlpha(1f);
            convertView.setTranslationX(0f);
            convertView.setTranslationY(0f);
            convertView.setScaleX(1f);
            convertView.setScaleY(1f);
            h.rowKey = m.msgId;
            h.lastStatus = null;
        }
        boolean out = m.isOutgoing();
        // 对齐：自己的消息靠右，对方靠左；同时用 padding 限制气泡最大宽度
        h.root.setGravity(out ? Gravity.END : Gravity.START);
        h.meta.setGravity(out ? Gravity.END : Gravity.START);
        h.bubble.setBackgroundResource(out ? R.drawable.bg_bubble_out : R.drawable.bg_bubble_in);
        int padSide = Ui.dp(ctx, 48);
        h.root.setPadding(out ? padSide : 0, 0, out ? 0 : padSide, Ui.dp(ctx, 12));

        String who;
        if (out) {
            who = "我";
        } else {
            who = peer != null ? peer.displayName() : "对方";
        }
        h.meta.setText(who + "  " + Util.formatTime(m.timestamp)
                + (ChatMessage.TYPE_SYSTEM.equals(m.type) ? "" : ""));

        if (ChatMessage.TYPE_SYSTEM.equals(m.type)) {
            h.body.setVisibility(View.VISIBLE);
            h.body.setTextColor(ctx.getResources().getColor(R.color.text_faint));
            h.body.setText(m.text);
            h.fileBox.setVisibility(View.GONE);
            if (animateIn) Motion.reveal(convertView, animDelay, 12f);
            return convertView;
        }

        if (m.isFile()) {
            h.body.setVisibility(View.GONE);
            h.fileBox.setVisibility(View.VISIBLE);
            h.fileName.setText(m.fileName == null ? "file" : m.fileName);
            String info = Util.humanSize(m.fileSize) + "  " + (out ? "发送" : "接收");
            h.fileInfo.setText(info);

            boolean pausedState = ChatMessage.ST_PAUSED.equals(m.status);
            boolean running = ChatMessage.ST_SENDING.equals(m.status)
                    || ChatMessage.ST_RECEIVING.equals(m.status) || pausedState;
            h.progress.setVisibility(running || ChatMessage.ST_DONE.equals(m.status)
                    ? View.VISIBLE : View.GONE);
            h.progress.setProgress(m.progress < 0 ? 0 : m.progress);

            final ChatMessage fm = m;
            h.fileActions.setVisibility(running ? View.VISIBLE : View.GONE);
            if (running) {
                boolean peerPaused = pausedState && "对方已暂停".equals(m.error);
                // LocalSend 上传没有暂停这回事：别显示一个点了没用的按钮
                com.jiuyue.lanmesh.net.NetService svc0 =
                        com.jiuyue.lanmesh.core.AppCore.get(ctx).service();
                boolean pausable = svc0 == null || svc0.transfers().canPause(m.fileId);
                h.btnPauseResume.setVisibility((peerPaused || !pausable) ? View.GONE : View.VISIBLE);
                h.btnPauseResume.setText(pausedState ? "继续" : "暂停");
                h.btnPauseResume.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        com.jiuyue.lanmesh.net.NetService s =
                                com.jiuyue.lanmesh.core.AppCore.get(ctx).service();
                        if (s == null) { Ui.toast(ctx, "服务未启动"); return; }
                        boolean ok;
                        if (ChatMessage.ST_PAUSED.equals(fm.status)) {
                            ok = s.transfers().resume(fm.fileId);
                            Ui.toast(ctx, ok ? "已继续" : "该传输已结束");
                        } else {
                            ok = s.transfers().pause(fm.fileId);
                            Ui.toast(ctx, ok ? "已暂停" : "该传输已结束");
                        }
                        android.util.Log.i("LanMeshUI", "toggle ok=" + ok + " id=" + fm.fileId);
                    }
                });
                h.btnCancelTransfer.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        com.jiuyue.lanmesh.net.NetService s =
                                com.jiuyue.lanmesh.core.AppCore.get(ctx).service();
                        if (s == null) { Ui.toast(ctx, "服务未启动"); return; }
                        boolean ok = s.transfers().cancel(fm.fileId);
                        Ui.toast(ctx, ok ? "已取消传输" : "该传输已结束");
                        android.util.Log.i("LanMeshUI", "cancel ok=" + ok + " id=" + fm.fileId);
                    }
                });
            }

            if (ChatMessage.ST_DONE.equals(m.status)) {
                h.fileStatus.setTextColor(ctx.getResources().getColor(R.color.accent));
                h.fileStatus.setText(out ? "已发送 · 校验通过" : "已收到 · 校验通过");
            } else if (ChatMessage.ST_FAILED.equals(m.status)) {
                h.fileStatus.setTextColor(ctx.getResources().getColor(R.color.danger));
                h.fileStatus.setText(ctx.getString(R.string.file_failed)
                        + (m.error == null ? "" : "：" + m.error));
            } else if (ChatMessage.ST_PAUSED.equals(m.status)) {
                h.fileStatus.setTextColor(ctx.getResources().getColor(R.color.warn));
                h.fileStatus.setText(m.error != null && m.error.length() > 0
                        ? m.error + "  " + m.progress + "%"
                        : "已暂停  " + m.progress + "%");
            } else if (ChatMessage.ST_CANCELLED.equals(m.status)) {
                h.fileStatus.setTextColor(ctx.getResources().getColor(R.color.warn));
                h.fileStatus.setText(R.string.file_cancelled);
            } else {
                h.fileStatus.setTextColor(ctx.getResources().getColor(R.color.text_dim));
                if (m.progress < 0) {
                    h.fileStatus.setText("计算校验…");
                } else {
                    String speed = m.speed > 0 ? Util.humanSpeed(m.speed) : "…";
                    h.fileStatus.setText(m.progress + "%  " + speed);
                }
            }
            // 文件刚完成的这一下弹一下：只播一次，是"传输到位"的完成感
            boolean justDone = sameRow && ChatMessage.ST_DONE.equals(m.status)
                    && !ChatMessage.ST_DONE.equals(h.lastStatus);
            h.lastStatus = m.status;
            if (justDone) Motion.pulse(h.fileStatus, 1.18f);
        } else {
            h.fileBox.setVisibility(View.GONE);
            h.body.setVisibility(View.VISIBLE);
            h.body.setTextColor(ctx.getResources().getColor(R.color.text));
            h.body.setText(Util.safe(m.text));
            if (ChatMessage.ST_SENDING.equals(m.status)) {
                h.body.append("\n…");
            } else if (ChatMessage.ST_FAILED.equals(m.status)) {
                h.body.setTextColor(ctx.getResources().getColor(R.color.danger));
            }
        }
        if (animateIn) {
            // 新消息从输入栏方向（自己发的浮得更高）弹上来；历史消息只轻轻浮起
            float rise = freshMessage ? (out ? 30f : 18f) : 12f;
            float scale = freshMessage ? 0.92f : 0.96f;
            Motion.revealPop(convertView, animDelay, rise, scale);
        }
        return convertView;
    }

    private static class Holder {
        String rowKey;
        String lastStatus;
        LinearLayout root;
        TextView meta;
        View bubble;
        TextView body;
        View fileBox;
        TextView fileName;
        TextView fileInfo;
        ProgressBar progress;
        TextView fileStatus;
        View fileActions;
        TextView btnPauseResume;
        TextView btnCancelTransfer;
    }
}
