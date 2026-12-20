package com.jiuyue.lanmesh.ui;

import android.Manifest;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.View;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;

import com.jiuyue.lanmesh.R;
import com.jiuyue.lanmesh.core.AppCore;
import com.jiuyue.lanmesh.core.Bus;
import com.jiuyue.lanmesh.core.Util;
import com.jiuyue.lanmesh.model.ChatMessage;
import com.jiuyue.lanmesh.model.Peer;
import com.jiuyue.lanmesh.net.NetService;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;

/**
 * 单设备聊天页：文本 + 文件 + 传输状态。
 *
 * 文件选择使用 ACTION_GET_CONTENT（不是 SAF 的 OPEN_DOCUMENT）：
 * API 19 上 ACTION_OPEN_DOCUMENT 的行为在部分 ROM 缺失或不可用，
 * GET_CONTENT 从 API 1 就有，覆盖最广。代价是 Uri 权限不能持久化，
 * 所以传输必须"选完立刻发"，失败时提示重新选择。
 */
public class ChatActivity extends AppCompatActivity implements Bus.Listener {

    public static final String EXTRA_PEER_ID = "peer_id";
    /** 从系统分享进来时，这里是一批本地临时文件的绝对路径 */
    public static final String EXTRA_SEND_FILES = "send_files";
    /** 从系统分享进来的纯文本：预填输入框，由用户确认后自己发 */
    public static final String EXTRA_DRAFT_TEXT = "draft_text";

    private static final int REQ_PICK_FILE = 4201;
    private static final int REQ_PICK_IMAGE = 4202;
    private static final int REQ_PICK_DIR = 4204;
    private static final int REQ_STORAGE = 4203;

    private AppCore core;
    private String peerId;
    private Peer peer;
    private MessageAdapter adapter;
    private ListView listView;
    private EditText input;
    private TextView status;
    private TextView btnSend;
    private View chatRoot;
    private boolean closing;

    private String pendingMime;
    /** onCreate 已经带入场动画载入过消息，紧接着的第一次 onResume 不要重载把动画抹掉。 */
    private boolean skipFirstResumeReload = true;

    // ---------------- 多文件串行发送队列 ----------------
    // 一次连接上同一时刻只能跑一个文件（对端也是"单文件会话"），所以多选之后
    // 必须排队发：并发会各开一个 socket 抢同一个对端，进度互相打架、还容易触发
    // 对端的接收会话互踢。
    private final java.util.ArrayDeque<SendItem> sendQueue = new java.util.ArrayDeque<SendItem>();
    private boolean queueBusy = false;
    private int queueTotal = 0;
    private int queueDone = 0;
    /** 正在传输的那条文件消息：它进入终态（完成/失败/取消）后队列才继续下一个 */
    private String activeQueueFileId = null;
    private ChatMessage activeQueueMsg = null;
    private final android.os.Handler queueHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable queueTick = new Runnable() {
        @Override
        public void run() {
            if (!queueBusy) return;
            ChatMessage m = activeQueueMsg;
            if (m != null && isTerminal(m.status)) {
                finishQueueItem();
                return;
            }
            queueHandler.postDelayed(this, 1200);
        }
    };

    /** 队列里的一项：uri 或本地路径至少有一个可用（系统分享进来的临时文件只有路径）。 */
    private static final class SendItem {
        final Uri uri;
        final String name;
        final long size;
        final String path;

        SendItem(Uri uri, String name, long size, String path) {
            this.uri = uri;
            this.name = name;
            this.size = size;
            this.path = path;
        }
    }

    private final Queue<NetService.TrustRequest> trustQueue = new LinkedList<NetService.TrustRequest>();
    private boolean trustShowing = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_chat);
        chatRoot = findViewById(R.id.chat_root);
        if (savedInstanceState == null && !Motion.reduced(this)) {
            // 窗口是透明的，根视图先放到屏幕右边（不透明），再由 onResume 滑入
            chatRoot.setTranslationX(getResources().getDisplayMetrics().widthPixels);
        }
        core = AppCore.get(this);
        Ui.applyEdgeToEdge(this, findViewById(R.id.chat_root));
        peerId = getIntent().getStringExtra(EXTRA_PEER_ID);
        peer = core.peers.get(peerId);
        if (peer == null) {
            // 进程被回收后从历史入口进来：至少保留可读的占位信息
            String addr = core.prefs.lastPeerAddress(peerId);
            String host = "";
            int port = com.jiuyue.lanmesh.core.Const.DEFAULT_TCP_PORT;
            if (addr != null && addr.contains(":")) {
                int i = addr.lastIndexOf(':');
                host = addr.substring(0, i);
                try {
                    port = Integer.parseInt(addr.substring(i + 1));
                } catch (Throwable ignored) {
                }
            }
            if (peerId != null) {
                peer = new Peer(peerId, null, host, port, Peer.SRC_MANUAL);
            }
        }

        status = (TextView) findViewById(R.id.tv_status);
        input = (EditText) findViewById(R.id.et_input);
        btnSend = (TextView) findViewById(R.id.btn_send);
        listView = (ListView) findViewById(R.id.list_messages);
        adapter = new MessageAdapter(this);
        adapter.setPeer(peer);
        listView.setAdapter(adapter);
        Ui.pressRowList(listView);
        View chatEmpty = findViewById(R.id.tv_chat_empty);
        if (chatEmpty != null) listView.setEmptyView(chatEmpty);
        if (peer != null) {
            ((TextView) findViewById(R.id.tv_peer_name)).setText(peer.displayName());
            adapter.setDataAnimated(core.messages.load(peer.deviceId));
        }

        // 分享进来的文件：界面铺好之后再发，否则进度条找不到宿主
        final java.util.ArrayList<String> queued =
                getIntent() == null ? null : getIntent().getStringArrayListExtra(EXTRA_SEND_FILES);
        String draft = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_DRAFT_TEXT);
        if (draft != null && draft.length() > 0 && input != null) {
            getIntent().removeExtra(EXTRA_DRAFT_TEXT);
            input.setText(draft);
            input.setSelection(draft.length());
            Ui.toast(this, "文本已填入，确认后点发送");
        }
        if (queued != null && !queued.isEmpty() && peer != null) {
            getIntent().removeExtra(EXTRA_SEND_FILES);
            listView.postDelayed(new Runnable() {
                @Override
                public void run() {
                    sendQueued(queued);
                }
            }, 700);
        }

        findViewById(R.id.btn_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeChat();
            }
        });
        btnSend.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendText();
            }
        });
        updateSendAffordance(input.getText() != null
                && input.getText().toString().trim().length() > 0);
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(android.text.Editable s) {
                updateSendAffordance(s != null && s.toString().trim().length() > 0);
            }
        });
        findViewById(R.id.btn_more).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAttachSheet();
            }
        });
        findViewById(R.id.btn_chat_menu).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showChatMenu();
            }
        });

        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                Object o = adapter.getItem(position);
                if (o instanceof ChatMessage) showMessageMenu((ChatMessage) o);
                return true;
            }
        });
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                Object o = adapter.getItem(position);
                if (o instanceof ChatMessage && ((ChatMessage) o).isFile()) {
                    openFile((ChatMessage) o);
                }
            }
        });

        updateStatus();
        scrollToBottom();

        // 键盘弹出时 root 高度会变（IME inset 参与 padding），跟随滚动到底部
        final View root = findViewById(R.id.chat_root);
        root.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            private int lastHeight = -1;

            @Override
            public void onGlobalLayout() {
                int h = root.getHeight();
                if (h != lastHeight) {
                    lastHeight = h;
                    scrollToBottom();
                }
            }
        });
        // 所有可点的按钮统一按压缩放
        Ui.pressAll(findViewById(R.id.chat_root));
    }

    /**
     * 发送键的"有字才亮"：空输入时暗一点，一打字立刻回到全亮并弹一下；
     * 只是视觉反馈，点击仍走 sendText() 里的空串判断。
     */
    private void updateSendAffordance(boolean hasText) {
        if (btnSend == null) return;
        float target = hasText ? 1f : 0.5f;
        btnSend.setEnabled(hasText);
        if (Motion.reduced(this)) {
            btnSend.animate().cancel();
            btnSend.setAlpha(target);
            return;
        }
        if (Math.abs(btnSend.getAlpha() - target) < 0.01f) return;
        btnSend.animate().cancel();
        if (hasText) {
            btnSend.animate().alpha(1f).setDuration(140L)
                    .setInterpolator(Motion.EASE_OUT).start();
            Motion.pulse(btnSend, 1.12f);
        } else {
            btnSend.animate().alpha(target).setDuration(200L)
                    .setInterpolator(Motion.EMPHASIZED_DECELERATE).start();
        }
    }

    private void closeChat() {
        if (isFinishing() || closing) return;
        closing = true;
        float width = getResources().getDisplayMetrics().widthPixels;
        if (chatRoot == null || Motion.reduced(this)
                || chatRoot.getTranslationX() >= width * 0.99f) {
            finish();
            return;
        }
        chatRoot.animate().cancel();
        chatRoot.animate()
                .translationX(width)
                .setDuration(240L)
                .setInterpolator(Motion.EMPHASIZED_ACCELERATE)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        finish();
                    }
                })
                .start();
    }

    private void startEnterAnimation() {
        if (closing || chatRoot == null || chatRoot.getTranslationX() <= 0f) return;
        chatRoot.animate().cancel();
        chatRoot.animate()
                .translationX(0f)
                .setDuration(300L)
                .setInterpolator(Motion.EMPHASIZED_DECELERATE)
                .start();
    }

    @Override
    public void onBackPressed() {
        closeChat();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!closing && chatRoot != null && chatRoot.getTranslationX() > 0f) {
            chatRoot.post(new Runnable() {
                @Override public void run() {
                    startEnterAnimation();
                }
            });
        }
        Bus.register(this);
        updateStatus();
        // Bus 是"派发时才快照监听者"，onPause 期间的事件直接丢掉。
        // 不同步一次的话：传输在后台跑完，回来进度条还停在离开那一刻；
        // 期间对方发来的文件也完全不显示，必须退出重进才冒出来。
        if (peer != null && adapter != null) {
            if (skipFirstResumeReload) {
                skipFirstResumeReload = false;
            } else {
            try {
                adapter.setData(core.messages.load(peer.deviceId));
                scrollToBottom();
            } catch (Throwable ignored) {
            }
            }
        }
        replayPendingFileRequests();
    }

    /**
     * 回到前台补弹"还没被回答的收文件请求"。
     *
     * 关掉自动接收时，如果请求来的时候界面不在前台，事件早就在没人听的时候派发掉了，
     * 不补一次的话用户只会看到对方"发送失败"，而这期间他根本没机会点接受。
     */
    private void replayPendingFileRequests() {
        NetService s = core.service();
        if (s == null) return;
        java.util.List<NetService.FileRequest> list;
        try {
            list = s.pendingFileRequests();
        } catch (Throwable t) {
            return;
        }
        for (NetService.FileRequest r : list) showFileRequest(r);
    }

    /** 同一个请求对象只弹一次（事件派发与回到前台补齐可能各来一次）。 */
    private final java.util.Set<NetService.FileRequest> shownFileRequests =
            java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<NetService.FileRequest, Boolean>());

    private void showFileRequest(NetService.FileRequest req) {
        if (req == null) return;
        if (!shownFileRequests.add(req)) return;
        FileRequestDialog.show(this, req);
    }

    @Override
    protected void onPause() {
        Bus.unregister(this);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        // 退出会话页就别再"接着发下一个"了：队列是页面级状态，
        // 保留下来只会在看不见的地方继续发（用户以为已经取消）。
        queueHandler.removeCallbacks(queueTick);
        sendQueue.clear();
        queueBusy = false;
        queueTotal = 0;
        queueDone = 0;
        activeQueueFileId = null;
        activeQueueMsg = null;
        super.onDestroy();
    }

    private void updateStatus() {
        if (status == null) return;
        boolean online = peer != null && peer.isOnline(System.currentTimeMillis());
        String line = online ? "在线" : "离线";
        if (peer != null && !peer.trusted) line += "  ·  未信任";
        if (queueTotal > 0) {
            // 多选之后用户需要知道"还有几个在后面"：第几个/共几个
            int cur = Math.min(queueDone + 1, queueTotal);
            line = "队列 " + cur + "/" + queueTotal + "  ·  " + line;
        }
        status.setText(line);
        status.setTextColor(getResources().getColor(online ? R.color.accent : R.color.text_faint));
        if (peer != null) {
            ((TextView) findViewById(R.id.tv_peer_name)).setText(peer.displayName());
        }
    }

    private void scrollToBottom() {
        if (adapter.getCount() == 0) return;
        listView.setSelection(adapter.getCount() - 1);
    }

    // ---------------- 文本 ----------------

    private void sendText() {
        String text = input.getText().toString();
        if (TextUtils.isEmpty(text) || peer == null) return;
        if (peer.isLocalSend()) {
            // LocalSend 只定义文件接口，没有文本通道；发出去只会超时
            Ui.toast(this, "LocalSend 设备只支持收发文件，不能发文字");
            return;
        }
        if (text.length() > com.jiuyue.lanmesh.core.Const.MAX_TEXT_CHARS) {
            Ui.toast(this, "消息过长，最多 " + com.jiuyue.lanmesh.core.Const.MAX_TEXT_CHARS + " 字");
            return;
        }
        ChatMessage m = new ChatMessage();
        m.peerDeviceId = peer.deviceId;
        m.direction = ChatMessage.DIR_OUT;
        m.type = ChatMessage.TYPE_TEXT;
        m.text = text;
        m.status = ChatMessage.ST_SENDING;
        core.messages.append(m);
        adapter.add(m);
        input.setText("");
        scrollToBottom();

        NetService s = core.service();
        if (s == null) {
            m.status = ChatMessage.ST_FAILED;
            m.error = "服务未启动";
            core.messages.update(m);
            adapter.update(m);
            return;
        }
        s.sendText(peer, m);
    }

    // ---------------- 文件 ----------------

    private void showAttachSheet() {
        Ui.sheet(this, new String[]{
                "选择文件（可多选）",
                "选择图片（可多选）",
                "发送文件夹（自动打包）",
                "发送本应用安装包"
        }, new Ui.OnClick[]{
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        pickWithPermission("*/*", REQ_PICK_FILE);
                    }
                },
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        pickWithPermission("image/*", REQ_PICK_IMAGE);
                    }
                },
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        pickDir();
                    }
                },
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        sendOwnApk();
                    }
                }
        });
    }

    /**
     * 存储权限分支：
     *  - API 19-22：安装即授予，绝不弹运行时权限（需求明确要求）；
     *  - API 23-32：首次选文件时请求 READ_EXTERNAL_STORAGE；
     *  - API 33+：存储权限模型已拆分（READ_MEDIA_*），而 GET_CONTENT 本身不需要权限，
     *    因此不请求，避免"请求一个根本用不上的权限"。
     */
    private void pickWithPermission(String mime, int req) {
        if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT <= 32
                && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingMime = mime;
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE);
            return;
        }
        launchPicker(mime, req);
    }

    private void launchPicker(String mime, int req) {
        // ACTION_OPEN_DOCUMENT（SAF）能列出全部文件；部分 ROM 的 GET_CONTENT
        // 会过滤掉无 MIME/未知类型的文件，导致"只能选一部分"。
        // EXTRA_ALLOW_MULTIPLE 打开多选：选中多个时结果放在 ClipData 里，
        // 只有单选时 getData() 才有值（两个都要读）。
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mime);
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, req);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType(mime);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(i, getString(R.string.pick_file)), req);
        } catch (ActivityNotFoundException e) {
            Ui.alert(this, getString(R.string.pick_file), "系统没有文件选择器", getString(R.string.know), null);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            // 即使用户拒绝，仍然允许通过 GET_CONTENT 选择（多数 ROM 的选择器不受该权限限制），
            // 只是某些旧 ROM 可能返回不可读的 Uri —— 由发送失败提示兜底。
            String mime = pendingMime == null ? "*/*" : pendingMime;
            int req = "image/*".equals(mime) ? REQ_PICK_IMAGE : REQ_PICK_FILE;
            pendingMime = null;
            if (!granted) Ui.toast(this, "未授予读取权限，仍可尝试通过系统选择器选择");
            launchPicker(mime, req);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_PICK_DIR) {
            Uri tree = data.getData();
            if (tree != null) packDirAndSend(tree);
            return;
        }
        if (requestCode != REQ_PICK_FILE && requestCode != REQ_PICK_IMAGE) return;
        // 多选时 URIs 在 ClipData 里；单选（或选择器不支持多选）时只有 getData()
        java.util.ArrayList<SendItem> picked = new java.util.ArrayList<SendItem>();
        ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item it = clip.getItemAt(i);
                Uri u = it == null ? null : it.getUri();
                if (u == null) continue;
                SendItem si = metaOf(u);
                if (si != null) picked.add(si);
            }
        } else if (data.getData() != null) {
            SendItem si = metaOf(data.getData());
            if (si != null) picked.add(si);
        }
        if (picked.isEmpty()) return;
        enqueue(picked);
    }

    /** 从 content:// 读出显示名和大小；读不到大小就返回 0，由发送端提示换文件。 */
    private SendItem metaOf(Uri uri) {
        String name = null;
        long size = 0;
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0) name = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (name == null) name = "file-" + System.currentTimeMillis();
        if (size <= 0) {
            // 少数 ContentProvider 不返回 SIZE：读取流长度兜底，无法取得则置 0 后由发送端报错
            java.io.InputStream in = null;
            try {
                in = getContentResolver().openInputStream(uri);
                if (in != null) size = in.available();
            } catch (Throwable ignored) {
            } finally {
                try {
                    if (in != null) in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return new SendItem(uri, name, size, null);
    }

    // ---------------- 串行发送队列 ----------------

    /** 把一批文件排进队列。串行发送，前一个进终态（完成/失败/取消）再发下一个。 */
    private void enqueue(java.util.List<SendItem> items) {
        if (items == null || items.isEmpty() || peer == null) return;
        for (SendItem it : items) sendQueue.addLast(it);
        queueTotal += items.size();
        if (items.size() > 1) {
            Ui.toast(this, "已加入 " + items.size() + " 个文件，将依次发送");
        }
        pumpQueue();
    }

    private void pumpQueue() {
        if (queueBusy || peer == null) return;
        SendItem it = sendQueue.pollFirst();
        if (it == null) {
            int done = queueDone;
            queueTotal = 0;
            queueDone = 0;
            activeQueueFileId = null;
            updateStatus();
            if (done > 1) Ui.toast(this, "队列已发完，共 " + done + " 个文件");
            return;
        }
        queueBusy = true;
        activeQueueFileId = null;
        updateStatus();
        // 批量信息只在真的成批时带：接收方据此显示"第 2/5 个"并给"本批全部接受"
        ChatMessage m = sendFile(it.uri, it.name, it.size, it.path,
                queueDone + 1, Math.max(queueTotal, queueDone + 1));
        if (m == null || isTerminal(m.status)) {
            // 这一项根本没开始（读不到大小）或者立刻失败：直接跳到下一个
            finishQueueItem();
            return;
        }
        activeQueueFileId = m.fileId;
        activeQueueMsg = m;
        // 兜底轮询：会话页被切到后台时 Bus 事件会被丢掉（onPause 里 unregister），
        // 只靠事件会让队列在后台永远卡在第一个文件上。
        queueHandler.removeCallbacks(queueTick);
        queueHandler.postDelayed(queueTick, 1200);
    }

    /** 一项结束：计数 + 解锁 + 接着发下一个（必须回主线程，队列里会碰 UI）。 */
    private void finishQueueItem() {
        if (!queueBusy) return; // 事件和轮询可能都到一次，只结算一次
        queueBusy = false;
        activeQueueFileId = null;
        activeQueueMsg = null;
        queueHandler.removeCallbacks(queueTick);
        queueDone++;
        updateStatus();
        queueHandler.post(new Runnable() {
            @Override
            public void run() {
                pumpQueue();
            }
        });
    }

    private static boolean isTerminal(String st) {
        return ChatMessage.ST_DONE.equals(st)
                || ChatMessage.ST_FAILED.equals(st)
                || ChatMessage.ST_CANCELLED.equals(st);
    }

    private void pickDir() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(Intent.createChooser(i, "选择要发送的文件夹"), REQ_PICK_DIR);
        } catch (Throwable t) {
            Ui.toast(this, "这个系统没有文件夹选择器");
        }
    }

    /**
     * 打包在后台做，完成后交给普通的文件发送路径。
     * 目录大时可能要几十秒，所以必须给可见反馈，否则用户会以为没反应。
     */
    private void packDirAndSend(final Uri tree) {
        if (peer == null) return;
        // zip 用目录名命名（报告.zip 而不是 folder-1712345678.zip），
        // 接收方解压后顶层目录名也就对上了。
        final String base = com.jiuyue.lanmesh.core.DirZip.rootName(this, tree);
        final String zipName = base + ".zip";
        Ui.toast(this, "正在打包「" + base + "」…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                java.io.File tmp = new java.io.File(getCacheDir(), "dirpack");
                if (!tmp.exists()) tmp.mkdirs();
                // 打包出来的 zip 有几 GB，发完没人删会把 /data 撑爆
                java.io.File[] olds = tmp.listFiles();
                if (olds != null) {
                    long cutoff = System.currentTimeMillis() - 24L * 3600 * 1000;
                    for (java.io.File o : olds) {
                        try {
                            if (o.lastModified() < cutoff) o.delete();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                // 磁盘上带时间戳是为了同名文件夹打包两次不互相覆盖；
                // 发送时用的名字是 zipName（干净的那个）。
                final java.io.File zip = new java.io.File(tmp,
                        base + "-" + System.currentTimeMillis() + ".zip");
                // 打包可能几十秒到几分钟，进度直接写在标题下的状态行里：
                // 用 toast 会连刷十几条，状态行是同一个位置持续更新。
                final long[] lastUi = new long[]{0};
                com.jiuyue.lanmesh.core.DirZip.Progress cb =
                        new com.jiuyue.lanmesh.core.DirZip.Progress() {
                            @Override
                            public void onProgress(long bytes, String name) {
                                long now = System.currentTimeMillis();
                                if (now - lastUi[0] < 400) return;
                                lastUi[0] = now;
                                final String txt = "正在打包 " + Util.humanSize(bytes);
                                runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (status != null) status.setText(txt);
                                    }
                                });
                            }
                        };
                try {
                    com.jiuyue.lanmesh.core.DirZip.pack(ChatActivity.this, tree, zip, cb);
                } catch (Throwable t) {
                    try {
                        zip.delete();
                    } catch (Throwable ignored) {
                    }
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            updateStatus();
                            Ui.toast(ChatActivity.this, "打包失败，换一个文件夹试试");
                        }
                    });
                    return;
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        updateStatus();
                        if (zip.length() <= 0) {
                            Ui.toast(ChatActivity.this, "这个文件夹是空的（或没有可读文件）");
                            try {
                                zip.delete();
                            } catch (Throwable ignored) {
                            }
                            return;
                        }
                        Ui.toast(ChatActivity.this, "打包完成 " + Util.humanSize(zip.length())
                                + "，开始发送");
                        java.util.ArrayList<SendItem> one = new java.util.ArrayList<SendItem>();
                        one.add(new SendItem(Uri.fromFile(zip), zipName,
                                zip.length(), zip.getAbsolutePath()));
                        enqueue(one);
                    }
                });
            }
        }, "lanmesh-dirpack").start();
    }

    /**
     * 系统分享进来的一批文件（ACTION_SEND_MULTIPLE 落成的本地临时文件）：
     * 走同一条串行队列。原来的做法是每 600ms 硬发一个，大文件会两个一起传、
     * 互相抢连接，第一个还没传完第二个就开了新 socket。
     */
    private void sendQueued(java.util.ArrayList<String> list) {
        if (list == null || list.isEmpty()) return;
        java.util.ArrayList<SendItem> items = new java.util.ArrayList<SendItem>();
        for (String p : list) {
            if (p == null || p.length() == 0) continue;
            java.io.File f = new java.io.File(p);
            if (!f.isFile() || f.length() <= 0) continue;
            items.add(new SendItem(Uri.fromFile(f), f.getName(), f.length(), f.getAbsolutePath()));
        }
        enqueue(items);
    }

    private ChatMessage sendFile(Uri uri, String name, long size) {
        return sendFile(uri, name, size, null, 0, 0);
    }

    /**
     * 落一条 sending 消息并交给传输层。
     *
     * @return 新建的消息（可能已经是终态）；读不到大小/没有目标时返回 null，
     * 让调用方（发送队列）知道"这一项没开始"。
     */
    private ChatMessage sendFile(Uri uri, String name, long size, String localPath) {
        return sendFile(uri, name, size, localPath, 0, 0);
    }

    private ChatMessage sendFile(Uri uri, String name, long size, String localPath,
                                 int batchIndex, int batchTotal) {
        if (peer == null) return null;
        if (size <= 0) {
            Ui.alert(this, getString(R.string.pick_file),
                    "无法读取文件大小，请换一个文件或使用系统文件管理器分享到本应用",
                    getString(R.string.know), null);
            return null;
        }
        ChatMessage m = new ChatMessage();
        m.peerDeviceId = peer.deviceId;
        m.direction = ChatMessage.DIR_OUT;
        m.type = ChatMessage.TYPE_FILE;
        m.fileId = UUID.randomUUID().toString();
        m.fileName = Util.safeFileName(name);
        m.fileSize = size;
        m.status = ChatMessage.ST_SENDING;
        m.sourceUri = uri == null ? null : uri.toString();
        m.sourcePath = localPath;
        m.batchIndex = batchIndex;
        m.batchTotal = batchTotal;
        core.messages.append(m);
        adapter.add(m);
        scrollToBottom();

        final NetService s = core.service();
        if (s == null) {
            m.status = ChatMessage.ST_FAILED;
            m.error = "服务未启动";
            core.messages.update(m);
            adapter.update(m);
            return m;
        }

        // 用户选了公共保存目录时，先把文件复制一份过去，再从公共目录发送。
        // 大文件复制要时间，放到后台线程，完成后才开始传。
        final String tree = core.prefs.saveTreeUri();
        if (localPath == null && uri != null && tree != null && tree.length() > 0) {
            Ui.toast(this, "正在复制到公共文件夹…");
            final Uri src = uri;
            // 复制大文件要几十秒，期间用户可能切到别的会话：目标必须锁定
            final Peer target = peer;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    final String copied = com.jiuyue.lanmesh.core.PublicCopy.copyToTree(
                            ChatActivity.this, tree, src, m.fileName);
                    // 复制失败分支也不能在主线程做 IO
                    final String local = copied != null ? null : copyToPrivate(src, m.fileName);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (copied != null) {
                                m.localPath = copied;
                                core.messages.update(m);
                                s.sendFile(target, m, Uri.parse(copied), null);
                            } else if (local != null) {
                                // 公共目录复制失败：至少在本机留一份，否则发送方之后打不开
                                m.localPath = local;
                                core.messages.update(m);
                                Ui.toast(ChatActivity.this, "公共文件夹不可写，已保存到 App 内并发送");
                                s.sendFile(target, m, src, local);
                            } else {
                                Ui.toast(ChatActivity.this, "复制失败，改为直接发送");
                                s.sendFile(target, m, src, null);
                            }
                        }
                    });
                }
            }, "lanmesh-copy-public").start();
            return m;
        }
        s.sendFile(peer, m, uri, localPath);
        return m;
    }

    private void openFile(ChatMessage m) {
        openWithChooser(m);
    }

    /** 兼容旧调用：直接走系统打开方式选择器（系统自带滚动，不会只显示一页）。 */
    private void showOpenWith(ChatMessage m) {
        openWithChooser(m);
    }

    private void openWithChooser(ChatMessage m) {
        Intent base = buildViewIntent(m);
        if (base == null) {
            android.util.Log.w("LanMeshOpen", "no uri for " + m.fileName
                    + " local=" + m.localPath + " source=" + m.sourcePath);
            Ui.toast(this, "文件不在本机，无法打开（可先保存到公共文件夹）");
            return;
        }
        try {
            java.util.List<android.content.pm.ResolveInfo> apps =
                    getPackageManager().queryIntentActivities(base, 0);
            android.util.Log.i("LanMeshOpen", "open " + m.fileName + " apps=" + apps.size());
            if (apps.isEmpty()) {
                Ui.toast(this, "没有应用能打开这种文件，可尝试「定位文件位置」");
                return;
            }
            startActivity(Intent.createChooser(base, "打开方式"));
        } catch (Throwable t) {
            android.util.Log.w("LanMeshOpen", "chooser failed", t);
            Ui.toast(this, "无法打开：" + t.getClass().getSimpleName());
        }
    }

    /** 构造 ACTION_VIEW Intent：收发端分别用源文件 / 接收文件。 */
    private Intent buildViewIntent(ChatMessage m) {
        try {
            Uri uri = null;
            // 优先用本地保存路径（发送方复制到公共目录后也有 localPath）
            if (m.localPath != null && m.localPath.length() > 0) {
                if (m.localPath.startsWith("content://")) {
                    uri = Uri.parse(m.localPath);
                } else {
                    File lf = new File(m.localPath);
                    if (lf.isFile()) {
                        uri = FileProvider.getUriForFile(this, getPackageName() + ".files", lf);
                    }
                }
            }
            if (uri == null && m.isOutgoing()) {
                if (m.sourcePath != null && new File(m.sourcePath).isFile()) {
                    uri = FileProvider.getUriForFile(this,
                            getPackageName() + ".files", new File(m.sourcePath));
                } else if (m.sourceUri != null) {
                    uri = Uri.parse(m.sourceUri);
                }
            }
            if (uri == null) return null;
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, guessMime(m.fileName));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return i;
        } catch (Throwable t) {
            return null;
        }
    }

    private void openLocalFile(File f, String name) {
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, guessMime(name));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Throwable t) {
            Ui.alert(this, "无法打开", "没有可处理该文件类型的应用\n" + f.getAbsolutePath(),
                    getString(R.string.know), null);
        }
    }

    /** 清空聊天记录时，把该会话里接收到的文件一起删掉（避免长期堆积）。 */
    private void clearChatWithFiles() {
        if (peer == null) return;
        for (ChatMessage m : core.messages.load(peer.deviceId)) {
            try {
                if (m.localPath == null || m.localPath.length() == 0) continue;
                // 公共文件夹（content://）里的副本不动：那是用户能看到的文件，
                // 清聊天记录顺手删掉等于悄悄删用户资料
                if (m.localPath.startsWith("content://")) continue;
                File f = new File(m.localPath);
                if (f.isFile()) f.delete();
            } catch (Throwable ignored) {
            }
        }
        core.messages.clear(peer.deviceId);
        adapter.setData(null);
    }

    private String guessMime(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".txt")) return "text/plain";
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "*/*";
    }

    // ---------------- 菜单 ----------------

    private void sendOwnApk() {
        try {
            android.content.pm.ApplicationInfo ai =
                    getPackageManager().getApplicationInfo(getPackageName(), 0);
            File src = new File(ai.sourceDir);
            // 不放 cache（会被系统清），先落到 files/outbox
            File dir = new File(getFilesDir(), "outbox");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, "LinkMesh-" + versionName() + ".apk");
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            out.close();

            String tree = core.prefs.saveTreeUri();
            if (tree != null && tree.length() > 0) {
                String pub = com.jiuyue.lanmesh.core.PublicCopy.copyToTree(
                        this, tree, Uri.fromFile(dst), dst.getName());
                if (pub != null) {
                    // 注意：pub 是 content:// URI，new File(pub).length() 永远为 0，
                    // 必须在删除本地副本前取文件大小
                    String apkName = dst.getName();
                    long apkSize = dst.length();
                    dst.delete();
                    sendFile(Uri.parse(pub), apkName, apkSize, pub);
                    Ui.toast(this, "安装包已保存到公共文件夹并发送");
                    return;
                }
                Ui.toast(this, "公共文件夹不可写，从 App 内发送");
            }
            sendFile(null, dst.getName(), dst.length(), dst.getAbsolutePath());
        } catch (Throwable t) {
            Ui.toast(this, "发送安装包失败: " + t.getMessage());
        }
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "1.1.0";
        }
    }

    private String copyToPrivate(Uri src, String name) {
        java.io.InputStream in = null;
        java.io.FileOutputStream out = null;
        try {
            File dir = new File(getFilesDir(), "outbox");
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, name);
            in = getContentResolver().openInputStream(src);
            if (in == null) return null;
            out = new java.io.FileOutputStream(dst);
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            return dst.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
        }
    }

    private void showMessageMenu(final ChatMessage m) {
        if (m.isFile()) {
            showFileSheet(m);
        } else {
            showTextSheet(m);
        }
    }

    /** 文件长按弹窗：文件名 / 路径 / 在文件管理中打开 / 删除文件和记录，点外部取消。 */
    private void showFileSheet(final ChatMessage m) {
        final Dialog d = Ui.newDialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(R.layout.dialog_file);
        d.setCanceledOnTouchOutside(true);
        ((TextView) d.findViewById(R.id.dlg_file_name)).setText(m.fileName);
        String path = (m.localPath != null && m.localPath.length() > 0)
                ? m.localPath : "文件尚未接收完成";
        ((TextView) d.findViewById(R.id.dlg_file_path)).setText(path);
        // 收到的是压缩包（本机已落地）才给解压入口；对方打包的目录包在这里一键还原
        final File zipFile = zipTargetOf(m);
        TextView btnExtract = (TextView) d.findViewById(R.id.dlg_file_extract);
        if (btnExtract != null) {
            if (zipFile == null) {
                btnExtract.setVisibility(View.GONE);
            } else {
                btnExtract.setVisibility(View.VISIBLE);
                btnExtract.setText(com.jiuyue.lanmesh.core.DirZip.isPackedByApp(zipFile)
                        ? "解压到文件夹" : "解压到文件夹（普通 zip）");
                btnExtract.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        Ui.dismissThen(d, new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                confirmExtract(m, zipFile);
                            }
                        });
                    }
                });
            }
        }
        d.findViewById(R.id.dlg_file_open).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Ui.dismissThen(d, new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        openWithChooser(m);
                    }
                });
            }
        });
        d.findViewById(R.id.dlg_file_locate).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Ui.dismissThen(d, new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        openInFileManager(m);
                    }
                });
            }
        });
        d.findViewById(R.id.dlg_file_delete).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Ui.dismissThen(d, new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        confirmDeleteFile(m);
                    }
                });
            }
        });
        d.findViewById(R.id.dlg_file_cancel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                d.dismiss();
            }
        });
        Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            int width = (int) (getResources().getDisplayMetrics().widthPixels * 0.9f);
            w.setLayout(width, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
        Ui.animateDialogIn(d, false);
    }

    /** 这条消息对应的本地 zip；不是"已收完的本地 zip 文件"就返回 null。 */
    private File zipTargetOf(ChatMessage m) {
        if (m == null || !m.isFile()) return null;
        if (!ChatMessage.ST_DONE.equals(m.status)) return null;
        String p = m.localPath;
        if (p == null || p.length() == 0 || p.startsWith("content://")) return null;
        File f = new File(p);
        if (!f.isFile() || f.length() <= 0) return null;
        String lower = (m.fileName == null ? "" : m.fileName).toLowerCase(java.util.Locale.US);
        String lowerPath = p.toLowerCase(java.util.Locale.US);
        if (!lower.endsWith(".zip") && !lowerPath.endsWith(".zip")) return null;
        return f;
    }

    private void confirmExtract(final ChatMessage m, final File zip) {
        File parent = zip.getParentFile();
        String base = zip.getName();
        int dot = base.toLowerCase(java.util.Locale.US).lastIndexOf(".zip");
        if (dot > 0) base = base.substring(0, dot);
        if (base.length() == 0) base = "解压结果";
        final File dest = uniqueDir(parent, base);
        boolean mine = com.jiuyue.lanmesh.core.DirZip.isPackedByApp(zip);
        String msg = "解压到：\n" + dest.getAbsolutePath()
                + "\n\n" + m.fileName + " · " + Util.humanSize(zip.length())
                + (mine ? "\n（本 App 打包的文件夹）"
                        : "\n（普通压缩包，解压前请确认来源可信）");
        Ui.confirm(this, "解压到文件夹", msg,
                "解压", new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        doExtract(zip, dest);
                    }
                },
                "取消", null);
    }

    /** 解压可能要几秒（几百 MB 的目录包），放后台线程，回来再弹结果。 */
    private void doExtract(final File zip, final File dest) {
        Ui.toast(this, "正在解压…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                int files = 0;
                String err = null;
                try {
                    files = com.jiuyue.lanmesh.core.DirZip.extract(zip, dest, null);
                } catch (Throwable t) {
                    err = t.getMessage() == null ? t.toString() : t.getMessage();
                }
                final int n = files;
                final String e = err;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (e != null) {
                            // 半截结果没有价值，留着只会让用户以为解压过
                            deleteRecursive(dest);
                            Ui.alert(ChatActivity.this, "解压失败", e, getString(R.string.know), null);
                            return;
                        }
                        Ui.confirm(ChatActivity.this, "解压完成",
                                "已解压 " + n + " 个文件到：\n" + dest.getAbsolutePath(),
                                "打开文件夹", new Ui.OnClick() {
                                    @Override
                                    public void onClick() {
                                        openDirPath(dest);
                                    }
                                },
                                getString(R.string.know), null);
                    }
                });
            }
        }, "lanmesh-unzip").start();
    }

    private static File uniqueDir(File parent, String name) {
        File base = parent == null ? new File(name) : new File(parent, name);
        if (!base.exists()) return base;
        for (int i = 1; i < 1000; i++) {
            File cand = new File(parent == null ? new File(".") : parent, name + "(" + i + ")");
            if (!cand.exists()) return cand;
        }
        return new File(parent == null ? new File(".") : parent,
                name + "-" + System.currentTimeMillis());
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRecursive(k);
        }
        try {
            f.delete();
        } catch (Throwable ignored) {
        }
    }

    /** 交给系统文件管理器打开一个目录（Android 8+ 用 externalstorage 的 document uri）。 */
    private void openDirPath(File dir) {
        if (dir == null || !dir.isDirectory()) {
            Ui.toast(this, "文件夹已经不存在了");
            return;
        }
        if (Build.VERSION.SDK_INT >= 21) {
            String abs = dir.getAbsolutePath();
            String prefix = "/storage/emulated/0/";
            if (abs.startsWith(prefix)) {
                String rel = abs.substring(prefix.length());
                try {
                    android.net.Uri uri = android.provider.DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents", "primary:" + rel);
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(uri, "vnd.android.document/directory");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(i);
                    return;
                } catch (Throwable t) {
                    android.util.Log.w("LanMeshOpen", "open dir failed", t);
                }
            }
        }
        Ui.toast(this, "路径：" + dir.getAbsolutePath());
    }

    private void showTextSheet(final ChatMessage m) {
        Ui.sheet(this, new String[]{"复制", "删除"}, new Ui.OnClick[]{
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            // 自己复制的内容不该被剪贴板同步推给所有信任设备
                            com.jiuyue.lanmesh.core.ClipSync.suppressOnce(ChatActivity.this,
                                    Util.safe(m.text));
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("msg", Util.safe(m.text)));
                            Ui.toast(ChatActivity.this, "已复制");
                        }
                    }
                },
                new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        if (peer == null) return;
                        core.messages.remove(peer.deviceId, m.msgId);
                        adapter.setData(core.messages.load(peer.deviceId));
                    }
                }
        });
    }

    private void openInFileManager(ChatMessage m) {
        String path = m.localPath;
        if (path == null || path.length() == 0) {
            Ui.toast(this, "该文件没有保存到本机，无法定位");
            return;
        }
        // SAF 文件：用 DocumentFile 找到父目录，再交给文件管理器
        if (path.startsWith("content://")) {
            try {
                androidx.documentfile.provider.DocumentFile f =
                        androidx.documentfile.provider.DocumentFile.fromSingleUri(this, Uri.parse(path));
                androidx.documentfile.provider.DocumentFile parent = f == null ? null : f.getParentFile();
                if (parent != null) {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(parent.getUri(), "vnd.android.document/directory");
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(i);
                    return;
                }
            } catch (Throwable t) {
                android.util.Log.w("LanMeshOpen", "open saf dir failed", t);
            }
            Ui.toast(this, "无法定位到文件夹，可长按复制路径");
            return;
        }
        File f = new File(path);
        if (!f.isFile()) {
            Ui.toast(this, "文件已被移动或删除");
            return;
        }
        if (Build.VERSION.SDK_INT >= 21) {
            String abs = f.getAbsolutePath();
            String prefix = "/storage/emulated/0/";
            if (abs.startsWith(prefix)) {
                String rel = abs.substring(prefix.length());
                int slash = rel.lastIndexOf('/');
                if (slash > 0) {
                    try {
                        android.net.Uri uri = android.provider.DocumentsContract.buildDocumentUri(
                                "com.android.externalstorage.documents", "primary:" + rel.substring(0, slash));
                        Intent i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(uri, "vnd.android.document/directory");
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(i);
                        return;
                    } catch (Throwable t) {
                        android.util.Log.w("LanMeshOpen", "open dir failed", t);
                    }
                }
            }
        }
        Ui.toast(this, "没有可用的文件管理器，路径：" + path);
    }

    private void confirmDeleteFile(final ChatMessage m) {
        Ui.confirm(this, "删除文件和记录",
                "将从手机中删除文件，并从聊天记录里移除：\n" + m.fileName,
                "删除", new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        try {
                            if (m.localPath != null && m.localPath.length() > 0) {
                                File f = new File(m.localPath);
                                if (f.isFile()) f.delete();
                            }
                        } catch (Throwable ignored) {
                        }
                        if (peer != null) {
                            core.messages.remove(peer.deviceId, m.msgId);
                            adapter.setData(core.messages.load(peer.deviceId));
                        }
                        Ui.toast(ChatActivity.this, "已删除");
                    }
                },
                getString(R.string.cancel), null);
    }

    private void showMessageMenuOld(final ChatMessage m) {
        if (m.isFile()) {
            boolean running = ChatMessage.ST_SENDING.equals(m.status)
                    || ChatMessage.ST_RECEIVING.equals(m.status);
            if (running) {
                Ui.confirm(this, "传输中", getString(R.string.stop_transfer) + "？",
                        getString(R.string.confirm), new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                NetService s = core.service();
                                if (s != null) s.transfers().cancel(m.fileId);
                                m.status = ChatMessage.ST_CANCELLED;
                                core.messages.update(m);
                                adapter.update(m);
                            }
                        },
                        getString(R.string.cancel), null);
            } else if (ChatMessage.ST_FAILED.equals(m.status) && m.isOutgoing() && m.sourceUri != null) {
                Ui.confirm(this, "重试", "重新发送 " + m.fileName + "？",
                        getString(R.string.retry), new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                NetService s = core.service();
                                if (s == null || peer == null) return;
                                m.status = ChatMessage.ST_SENDING;
                                m.error = null;
                                m.progress = 0;
                                core.messages.update(m);
                                adapter.update(m);
                                s.sendFile(peer, m, Uri.parse(m.sourceUri), m.sourcePath);
                            }
                        },
                        getString(R.string.cancel), null);
            } else if (ChatMessage.ST_DONE.equals(m.status) && !m.isOutgoing()) {
                Ui.confirm(this, m.fileName, "已保存到：\n" + m.localPath,
                        "打开", new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                openFile(m);
                            }
                        },
                        "复制路径", new Ui.OnClick() {
                            @Override
                            public void onClick() {
                                android.content.ClipboardManager cm =
                                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                if (cm != null) {
                                    com.jiuyue.lanmesh.core.ClipSync.suppressOnce(ChatActivity.this,
                                            m.localPath);
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("path", m.localPath));
                                    Ui.toast(ChatActivity.this, "已复制");
                                }
                            }
                        });
            }
        } else {
            Ui.confirm(this, "文本消息", m.text,
                    "复制", new Ui.OnClick() {
                        @Override
                        public void onClick() {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) {
                                com.jiuyue.lanmesh.core.ClipSync.suppressOnce(ChatActivity.this,
                                        Util.safe(m.text));
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("msg", Util.safe(m.text)));
                                Ui.toast(ChatActivity.this, "已复制");
                            }
                        }
                    },
                    getString(R.string.cancel), null);
        }
    }

    private void showChatMenu() {
        if (peer == null) return;
        final boolean trusted = core.prefs.isTrusted(peer.deviceId);
        Ui.confirm(this, getString(R.string.trust_title),
                "设备：" + peer.displayName() + "\n设备编号：" + peer.shortId() + "\n地址：" + peer.address()
                        + "\n信任状态：" + (trusted ? "已信任" : "未信任"),
                trusted ? "已信任该设备（点击取消信任）" : "信任该设备", new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        if (trusted) {
                            core.prefs.untrust(peer.deviceId);
                            peer.trusted = false;
                        } else {
                            core.prefs.trust(peer.deviceId);
                            peer.trusted = true;
                        }
                        updateStatus();
                    }
                },
                "清空聊天记录", new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        Ui.confirm(ChatActivity.this, "清空聊天记录",
                                "仅删除本机保存的记录，不影响对方。",
                                "清空", new Ui.OnClick() {
                                    @Override
                                    public void onClick() {
                                        clearChatWithFiles();
                                    }
                                },
                                getString(R.string.cancel), null);
                    }
                });
    }

    private void manualAdd() {
        Ui.input(this, getString(R.string.manual_title), getString(R.string.manual_hint), "",
                new Ui.OnText() {
                    @Override
                    public void onText(String text) {
                        if (text == null || text.trim().length() == 0) return;
                        String v = text.trim();
                        String host = v;
                        int port = com.jiuyue.lanmesh.core.Const.DEFAULT_TCP_PORT;
                        int idx = v.lastIndexOf(':');
                        if (idx > 0) {
                            host = v.substring(0, idx).trim();
                            try {
                                port = Integer.parseInt(v.substring(idx + 1).trim());
                            } catch (Throwable t) {
                                Ui.toast(ChatActivity.this, getString(R.string.manual_invalid));
                                return;
                            }
                        }
                        NetService s = core.service();
                        if (s != null) s.connectManual(host, port);
                    }
                });
    }

    // ---------------- Bus ----------------

    @Override
    public void onEvent(String type, Object payload) {
        if (Bus.MESSAGE_NEW.equals(type) && payload instanceof ChatMessage) {
            ChatMessage m = (ChatMessage) payload;
            if (peer != null && peer.deviceId.equals(m.peerDeviceId)) {
                adapter.add(m);
                scrollToBottom();
            }
        } else if (Bus.MESSAGE_UPDATED.equals(type) && payload instanceof ChatMessage) {
            ChatMessage m = (ChatMessage) payload;
            if (peer != null && peer.deviceId.equals(m.peerDeviceId)) {
                adapter.update(m);
            }
            // 队头那条进入终态（完成 / 失败 / 取消）才放行下一个文件。
            // 暂停不算终态：用户暂停就是要它停在那里，队列整体跟着停。
            if (m.fileId != null && m.fileId.equals(activeQueueFileId) && isTerminal(m.status)) {
                finishQueueItem();
            }
        } else if (Bus.PEERS_CHANGED.equals(type) || Bus.PEER_UPDATED.equals(type)) {
            Peer fresh = core.peers.get(peerId);
            if (fresh != null) {
                peer = fresh;
                adapter.setPeer(peer);
            }
            updateStatus();
        } else if (Bus.TOAST.equals(type) && payload instanceof String) {
            Ui.toast(this, (String) payload);
        } else if (Bus.FILE_REQUEST.equals(type) && payload instanceof NetService.FileRequest) {
            showFileRequest((NetService.FileRequest) payload);
        } else if (Bus.TRUST_REQUEST.equals(type) && payload instanceof NetService.TrustRequest) {
            trustQueue.add((NetService.TrustRequest) payload);
            showNextTrust();
        }
    }

    private void showNextTrust() {
        if (trustShowing) return;
        final NetService.TrustRequest req = trustQueue.poll();
        if (req == null) return;
        trustShowing = true;
        String msg = getString(R.string.trust_msg,
                TextUtils.isEmpty(req.nickname) ? getString(R.string.unknown_peer) : req.nickname,
                Util.shortId(req.deviceId));
        android.app.Dialog d = Ui.confirm(this, getString(R.string.trust_title), msg,
                getString(R.string.trust_allow), new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        NetService s = core.service();
                        if (s != null) s.answerTrust(req.deviceId, true);
                    }
                },
                getString(R.string.trust_deny), new Ui.OnClick() {
                    @Override
                    public void onClick() {
                        NetService s = core.service();
                        if (s != null) s.answerTrust(req.deviceId, false);
                    }
                });
        if (d != null) {
            // 用户点空白处 / 按返回关闭时按钮回调不会执行，不复位的话 trustShowing
            // 永远是 true，之后所有信任请求都只入队不弹窗，对方干等 60 秒超时。
            d.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
                @Override
                public void onDismiss(android.content.DialogInterface di) {
                    trustShowing = false;
                    android.view.View anchor = status;
                    if (anchor == null) return;
                    anchor.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            showNextTrust();
                        }
                    }, 120);
                }
            });
        }
    }
}
