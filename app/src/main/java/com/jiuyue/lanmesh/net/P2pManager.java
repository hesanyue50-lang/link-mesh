package com.jiuyue.lanmesh.net;

import android.content.Context;
import android.util.Log;

import com.jiuyue.lanmesh.core.Bus;
import com.jiuyue.lanmesh.core.Prefs;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 阶段二的 P2P 会话管理器（进程内单例）。
 *
 * 状态机：IDLE → OFFER_READY → CONNECTING → CONNECTED / FAILED
 *          IDLE → ANSWER_READY → CONNECTING → CONNECTED / FAILED
 *
 * 信令完全手动：本端生成邀请码/应答码由用户复制给对方，不经过任何服务器。
 */
public class P2pManager {
    /** 单个入站文件上限，防止对端用超大 fileSize 把接收端磁盘写满 */
    private static final long MAX_P2P_BYTES = 64L * 1024 * 1024 * 1024;

    private static final String TAG = "LanMeshP2p";

    /**
     * 收文件确认用的"设备标识"。原来是固定值 "p2p-remote"：用户点了"本批全部接受"后
     * 这个 key 的 2 分钟窗口与具体连接无关，断开换一台设备连上仍会被静默自动接收。
     * 现在每次新建连接都换一个随机 key。
     */
    private String gateId = "p2p-remote";

    public static final String ST_IDLE = "idle";
    public static final String ST_OFFER_READY = "offer_ready";
    public static final String ST_ANSWER_READY = "answer_ready";
    public static final String ST_CONNECTING = "connecting";
    public static final String ST_CONNECTED = "connected";
    public static final String ST_FAILED = "failed";

    private static P2pManager instance;

    private final Context ctx;
    private final Prefs prefs;
    private WebRtcSession session;
    private String state = ST_IDLE;
    private String detail = "";
    private String localCode = "";
    // addLog 会被 WebRTC 回调线程调用，logs() 在主线程拷贝：必须用线程安全的实现
    private final List<String> logs = new java.util.concurrent.CopyOnWriteArrayList<String>();

    // ---- P2P 文件传输状态 ----
    private static final int P2P_CHUNK = 16 * 1024;
    private final java.util.concurrent.LinkedBlockingQueue<JSONObject> fileCtl =
            new java.util.concurrent.LinkedBlockingQueue<JSONObject>();
    private java.io.RandomAccessFile recvRaf;
    private java.io.File recvPart;
    private java.io.File recvTarget;
    private String recvFileId = "";
    private String recvName = "";
    private String recvSha = "";
    private int recvChunk = P2P_CHUNK;
    private long recvSize;
    private long recvBytes;
    private long recvLastUi;

    public static synchronized P2pManager get(Context c) {
        if (instance == null) instance = new P2pManager(c.getApplicationContext());
        return instance;
    }

    private P2pManager(Context c) {
        this.ctx = c;
        this.prefs = com.jiuyue.lanmesh.core.AppCore.get(c).prefs;
    }

    public String state() {
        return state;
    }

    public String detail() {
        return detail;
    }

    public String localCode() {
        return localCode;
    }

    private void setState(String s, String d) {
        state = s;
        detail = d == null ? "" : d;
        addLog("[" + state + "] " + detail);
        Bus.post(Bus.P2P_STATE, s);
        Bus.post(Bus.P2P_DETAIL, this.detail);
    }

    private void addLog(String line) {
        if (line == null) return;
        logs.add(line);
        while (logs.size() > 60) logs.remove(0);
        Bus.post(Bus.P2P_LOG, line);
    }

    /** UI 回到前台时用它恢复状态与日志（Bus 事件在后台会丢）。 */
    public List<String> logs() {
        return new ArrayList<String>(logs);
    }

    public void clearLogs() {
        logs.clear();
    }

    public void startOffer() {
        close();
        gateId = "p2p-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        setState(ST_CONNECTING, "正在准备连接二维码…");
        session = new WebRtcSession();
        session.startOffer(ctx, new SessionCallback());
    }

    public void acceptOffer(String code) {
        Log.i(TAG, "acceptOffer codeLen=" + (code == null ? 0 : code.length()));
        close();
        gateId = "p2p-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        setState(ST_CONNECTING, "正在准备确认码…");
        session = new WebRtcSession();
        session.acceptOffer(ctx, code, new SessionCallback());
    }

    public void applyAnswer(String code) {
        if (session == null) {
            setState(ST_FAILED, "这次连接已经结束了，重新点「我来发起」或「我来加入」");
            return;
        }
        setState(ST_CONNECTING, "正在连接…");
        session.applyAnswer(code);
    }

    public boolean sendText(String text) {
        if (session == null || !session.isConnected()) {
            Bus.toast("还没连上，先在「远程」页发起或加入连接");
            return false;
        }
        boolean ok = session.sendText(text);
        if (ok) {
            addLog("我: " + text);
            Bus.post(Bus.P2P_TEXT, "我: " + text);
        }
        return ok;
    }

    /** 一个待发文件（ContentResolver 能读到的 uri 即可，file:// 也支持）。 */
    public static final class P2pFile {
        public final android.net.Uri uri;
        public final String name;
        public final long size;
        /** 这一批里的第几个（1 起）；0 = 单发。接收方据此显示"第 2/5 个"。 */
        public int batchIndex;
        /** 这一批共几个；<=1 表示单发。 */
        public int batchTotal;

        public P2pFile(android.net.Uri uri, String name, long size) {
            this.uri = uri;
            this.name = name;
            this.size = size;
        }
    }

    // DataChannel 只有一条，接收端同一时刻也只维护一个接收会话（新的 FILE_OFFER
    // 会 closeReceive 掉上一个），所以多选必须串行排队：并发会互相踢掉会话。
    private final java.util.ArrayDeque<P2pFile> fileQueue = new java.util.ArrayDeque<P2pFile>();
    private boolean fileQueueRunning = false;
    /** close() 时递增：把上一轮那条发送线程踢出去，别让它继续消费新队列。 */
    private int fileQueueGen = 0;

    /** 兼容旧调用：单个文件也进队列（同一时刻只发一个）。 */
    public void sendFile(android.net.Uri uri, String name, long size) {
        java.util.ArrayList<P2pFile> one = new java.util.ArrayList<P2pFile>();
        one.add(new P2pFile(uri, name, size));
        sendFiles(one);
    }

    /** 批量发送：逐个串行，前一个等到对方的 FILE_RESULT 才发下一个。 */
    public void sendFiles(final java.util.List<P2pFile> files) {
        if (files == null || files.isEmpty()) return;
        if (!isConnected()) {
            Bus.toast("还没连上，先在「远程」页发起或加入连接");
            return;
        }
        int added = 0;
        int valid = 0;
        for (P2pFile f : files) {
            if (f != null && f.uri != null && f.size > 0) valid++;
        }
        synchronized (fileQueue) {
            for (P2pFile f : files) {
                if (f != null && f.uri != null && f.size > 0) {
                    // 本次一起选中的文件算一批：接收方据此显示"第 2/5 个"
                    if (valid > 1) {
                        f.batchIndex = added + 1;
                        f.batchTotal = valid;
                    }
                    fileQueue.addLast(f);
                    added++;
                }
            }
            if (added == 0) return;
            if (fileQueueRunning) {
                Bus.post(Bus.P2P_LOG, "已加入队列，还有 " + fileQueue.size() + " 个待发");
                return;
            }
            fileQueueRunning = true;
        }
        if (added > 1) Bus.post(Bus.P2P_LOG, "开始发送 " + added + " 个文件（依次发送）");
        final int myGen;
        synchronized (fileQueue) {
            myGen = fileQueueGen;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    final P2pFile f;
                    synchronized (fileQueue) {
                        // 这一轮队列已经被 close() 作废了就让位给新线程，别抢新队列的文件
                        if (myGen != fileQueueGen) return;
                        f = fileQueue.pollFirst();
                        if (f == null) {
                            fileQueueRunning = false;
                            return;
                        }
                    }
                    try {
                        sendFileNow(f);
                    } catch (Throwable t) {
                        // 一个文件失败不能拖垮整条队列
                        Bus.post(Bus.P2P_LOG, "发送失败：" + t.getMessage());
                    }
                }
            }
        }, "p2p-send-queue").start();
    }

    /** 通过 DataChannel 发送文件：16KB 分块 + SHA-256 校验 + 背压。 */
    private void sendFileNow(final P2pFile file) {
                final android.net.Uri uri = file.uri;
                final String name = file.name;
                final long size = file.size;
                java.io.InputStream in = null;
                final WebRtcSession s = session;
                if (s == null) {
                    Bus.post(Bus.P2P_LOG, "发送失败：连接已关闭");
                    return;
                }
                try {
                    final String fileId = java.util.UUID.randomUUID().toString();
                    in = ctx.getContentResolver().openInputStream(uri);
                    if (in == null) throw new IllegalStateException("无法打开文件");
                    String sha = com.jiuyue.lanmesh.core.Util.sha256(in);
                    in.close();
                    in = null;

                    JSONObject offer = new JSONObject();
                    offer.put("fileId", fileId);
                    offer.put("fileName", name);
                    offer.put("fileSize", size);
                    offer.put("chunkSize", P2P_CHUNK);
                    offer.put("sha256", sha);
                    if (file.batchIndex > 0 && file.batchTotal > 1) {
                        offer.put("batchIndex", file.batchIndex);
                        offer.put("batchTotal", file.batchTotal);
                    }
                    if (!s.sendFrame(Protocol.T_FILE_OFFER,
                            offer.toString().getBytes("UTF-8"))) {
                        throw new IllegalStateException("发送文件请求失败");
                    }

                    JSONObject acc = null;
                    long until = System.currentTimeMillis() + 60000;
                    while (System.currentTimeMillis() < until) {
                        JSONObject o = fileCtl.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (o == null) continue;
                        int t = o.optInt("__t", -1);
                        if (t == Protocol.T_FILE_ACCEPT) { acc = o; break; }
                        if (t == Protocol.T_FILE_REJECT) {
                            throw new IllegalStateException("对方拒绝接收: "
                                    + o.optString("reason", ""));
                        }
                    }
                    if (acc == null) throw new IllegalStateException("对方未确认接收（超时）");

                    in = ctx.getContentResolver().openInputStream(uri);
                    byte[] buf = new byte[P2P_CHUNK];
                    int idx = 0;
                    long sent = 0;
                    long lastUi = 0;
                    while (in != null) {
                        // 必须读满一块：接收端按 idx*chunk 定位，短读（云端 provider 常见）
                        // 会让后面所有块整体错位，最后 SHA-256 必然不一致。
                        int n = readFully(in, buf);
                        if (n <= 0) break;
                        byte[] payload = new byte[4 + n];
                        payload[0] = (byte) (idx >>> 24);
                        payload[1] = (byte) (idx >>> 16);
                        payload[2] = (byte) (idx >>> 8);
                        payload[3] = (byte) idx;
                        System.arraycopy(buf, 0, payload, 4, n);
                        if (!s.sendFrame(Protocol.T_CHUNK, payload)) {
                            throw new IllegalStateException("发送中断（连接已断开）");
                        }
                        sent += n;
                        idx++;
                        long now = System.currentTimeMillis();
                        if (now - lastUi > 500) {
                            lastUi = now;
                            int pc = size <= 0 ? 0 : (int) Math.min(100, sent * 100 / size);
                            Bus.post(Bus.P2P_LOG, "发送 " + name + "  " + pc + "%  "
                                    + com.jiuyue.lanmesh.core.Util.humanSize(sent) + " / "
                                    + com.jiuyue.lanmesh.core.Util.humanSize(size));
                        }
                    }
                    in.close();
                    in = null;

                    JSONObject done = new JSONObject();
                    done.put("fileId", fileId);
                    done.put("sha256", sha);
                    done.put("size", size);
                    s.sendFrame(Protocol.T_FILE_DONE, done.toString().getBytes("UTF-8"));

                    JSONObject res = null;
                    long waitRes = System.currentTimeMillis() + 120000;
                    while (System.currentTimeMillis() < waitRes) {
                        JSONObject o = fileCtl.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (o == null) continue;
                        if (o.optInt("__t", -1) == Protocol.T_FILE_RESULT) { res = o; break; }
                    }
                    if (res == null) {
                        Bus.post(Bus.P2P_LOG, "文件已发出，但没等到对方校验结果");
                    } else if (!res.optBoolean("ok", false)) {
                        Bus.post(Bus.P2P_LOG, "对方校验失败：" + res.optString("error", ""));
                    } else {
                        Bus.post(Bus.P2P_LOG, "已发送 " + name + "（SHA-256 校验通过）");
                    }
                } catch (Throwable t) {
                    String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    Bus.post(Bus.P2P_LOG, "发送失败：" + m);
                } finally {
                    try { if (in != null) in.close(); } catch (Throwable ignored) {}
                }
    }

    /** 把当前链路信息（直连/P2P、RTT、收发字节）写进日志。 */
    public void requestStats() {
        if (session == null) return;
        session.requestStats(new WebRtcSession.StatsCallback() {
            @Override
            public void onStats(String text) {
                addLog("链路: " + text);
            }
        });
    }

    public boolean isConnected() {
        return session != null && session.isConnected();
    }

    public void close() {
        if (session != null) {
            session.close();
            session = null;
        }
        // 接收中的 .p2p-* 句柄要关掉，否则它一直留在下载目录里（索引被 setLength 撑满）
        closeReceive();
        // 清掉待发队列并作废当前的发送线程：否则上一轮那条线程在 ACCEPT/RESULT 等待
        // 超时醒来后会重新读 session 字段，把旧队列里的文件发给新连上的对端。
        synchronized (fileQueue) {
            fileQueue.clear();
            fileQueueGen++;
            fileQueueRunning = false;
        }
        if (!ST_FAILED.equals(state)) {
            setState(ST_IDLE, "");
        }
    }

    private class SessionCallback implements WebRtcSession.Callback {
        @Override
        public void onLocalSignal(P2pSignal signal) {
            localCode = signal.encode();
            Log.i(TAG, "onLocalSignal type=" + signal.type + " codeLen=" + localCode.length());
            if (LOCAL_TYPE_OFFER.equals(signal.type)) {
                setState(ST_OFFER_READY, "让对方扫上面的二维码；对方扫完会回给你一个确认码，点「粘贴对方的确认码」填进来");
            } else {
                setState(ST_ANSWER_READY, "把这个码回给对方，等它连上");
            }
        }

        @Override
        public void onConnected() {
            setState(ST_CONNECTED, "");
            // 1.5 秒后读一次链路统计（此时 candidate-pair 已选中）
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    new Runnable() {
                        @Override
                        public void run() {
                            requestStats();
                        }
                    }, 1500);
        }

        @Override
        public void onFrame(int type, byte[] payload) {
            try {
                if (type == Protocol.T_TEXT) {
                    JSONObject o = new JSONObject(new String(payload, "UTF-8"));
                    String msg = "对方: " + o.optString("text", "");
                    addLog(msg);
                    Bus.post(Bus.P2P_TEXT, msg);
                } else if (type == Protocol.T_FILE_OFFER) {
                    handleFileOffer(payload);
                } else if (type == Protocol.T_CHUNK) {
                    handleFileChunk(payload);
                } else if (type == Protocol.T_FILE_DONE) {
                    handleFileDone(payload);
                } else if (type == Protocol.T_FILE_ACCEPT || type == Protocol.T_FILE_REJECT
                        || type == Protocol.T_FILE_RESULT) {
                    JSONObject o = new JSONObject(new String(payload, "UTF-8"));
                    o.put("__t", type);
                    fileCtl.offer(o);
                }
            } catch (Throwable t) {
                Log.w(TAG, "frame parse failed", t);
            }
        }

        @Override
        public void onCountdown(int seconds) {
            if (seconds > 0) addLog("[倒计时] 剩余 " + seconds + " 秒");
        }

        @Override
        public void onClosed(String reason) {
            setState(ST_IDLE, reason);
            // 对端断开后把已关闭的 session 字段清掉，isConnected()/applyAnswer 才会走到正确分支
            if (session != null) {
                session.close();
                session = null;
            }
        }

        @Override
        public void onError(String message) {
            setState(ST_FAILED, message);
            // 失败的 session 内部已经 closed，但字段还挂着它：用户再点「粘贴确认码」会走
            // applyAnswer → session.applyAnswer → pc==null → fail() 被 closed 守卫吞掉，
            // 没有任何回调，界面永远停在「正在连接…」。这里把字段清掉。
            if (session != null) {
                session.close();
                session = null;
            }
        }
    }

    // ---------------- 文件接收 ----------------

    private void handleFileOffer(byte[] payload) {
        try {
            JSONObject o = new JSONObject(new String(payload, "UTF-8"));
            final String fileId = o.optString("fileId", "");
            final String name = com.jiuyue.lanmesh.core.Util.safeFileName(o.optString("fileName", "file"));
            final long size = o.optLong("fileSize", 0);
            int chunk = o.optInt("chunkSize", P2P_CHUNK);
            if (fileId.length() == 0 || size <= 0) return;
            // chunkSize 完全由对端决定：0 会让每块的写入偏移都算成 0（互相覆盖，
            // 文件被写坏还校验不过），过小或过大同样会错位。限定到合理区间。
            if (chunk < 1024 || chunk > 256 * 1024) chunk = P2P_CHUNK;
            if (size > MAX_P2P_BYTES) {
                sendReject(fileId, "文件过大");
                Bus.post(Bus.P2P_LOG, "拒绝接收 " + name + "：文件过大");
                return;
            }
            final int bIdx = o.optInt("batchIndex", 0);
            final int bTotal = o.optInt("batchTotal", 0);
            final int fChunk = chunk;
            final String fSha = o.optString("sha256", "");

            // 关掉"自动接收"时，P2P 以前是直接收的：同一个开关走 P2P 就静默落盘了，
            // 和局域网通道行为不一致。这里补上确认（批量窗口、"本批全部接受"共用同一套）。
            //
            // 询问必须放到独立线程：这段代码跑在 WebRTC 的 DataChannel 回调线程上，
            // 在里面 await 用户点击会把 ICE/心跳一起卡住。
            if (!prefs.autoAcceptFiles()) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        NetService svc = com.jiuyue.lanmesh.core.AppCore.get(ctx).service();
                        boolean ok = svc != null && svc.askFileAccept(gateId, name, size,
                                bIdx, bTotal, com.jiuyue.lanmesh.core.Const.P2P_ACCEPT_WAIT_MS);
                        if (!ok) {
                            sendReject(fileId, "对方未接受文件");
                            Bus.post(Bus.P2P_LOG, "已拒绝接收 " + name);
                            return;
                        }
                        beginReceive(fileId, name, size, fChunk, fSha);
                    }
                }, "p2p-filegate").start();
                return;
            }
            beginReceive(fileId, name, size, chunk, fSha);
        } catch (Throwable t) {
            addLog("接收失败：" + t.getMessage());
        }
    }

    /** 真正开始接收：落 .part、回 FILE_ACCEPT。字段先就位再回 ACCEPT（对端收到后立刻发块）。 */
    private void beginReceive(String fileId, String name, long size, int chunk, String sha) {
        try {
            closeReceive();
            java.io.File dir = com.jiuyue.lanmesh.core.StorageUtil.downloadDir(ctx);
            long free = dir.getUsableSpace();
            // free<=0 时原来整个检查被跳过，于是 setLength(size) 会把 .part 撑成对端说的那么大
            if (free <= 0 || free < size + 16L * 1024 * 1024) {
                sendReject(fileId, "存储空间不足");
                Bus.post(Bus.P2P_LOG, "拒绝接收 " + name + "：存储空间不足");
                return;
            }
            recvPart = new java.io.File(dir, ".p2p-" + fileId);
            recvTarget = com.jiuyue.lanmesh.core.Util.uniqueFile(dir, name);
            recvRaf = new java.io.RandomAccessFile(recvPart, "rw");
            recvRaf.setLength(size);
            recvFileId = fileId;
            recvName = name;
            recvSize = size;
            recvChunk = chunk;
            recvSha = sha;
            recvBytes = 0;
            recvLastUi = 0;
            JSONObject acc = new JSONObject();
            acc.put("fileId", fileId);
            acc.put("bitmap", "");
            acc.put("chunkSize", chunk);
            WebRtcSession s = session;
            if (s == null) {
                closeReceive();
                return;
            }
            s.sendFrame(Protocol.T_FILE_ACCEPT, acc.toString().getBytes("UTF-8"));
            Bus.post(Bus.P2P_LOG, "接收 " + name + "（"
                    + com.jiuyue.lanmesh.core.Util.humanSize(size) + "）…");
        } catch (Throwable t) {
            addLog("接收失败：" + t.getMessage());
        }
    }

    private void sendReject(String fileId, String reason) {
        try {
            JSONObject rej = new JSONObject();
            rej.put("fileId", fileId);
            rej.put("reason", reason);
            WebRtcSession s = session;
            if (s != null) s.sendFrame(Protocol.T_FILE_REJECT, rej.toString().getBytes("UTF-8"));
        } catch (Throwable ignored) {
        }
    }

    private void handleFileChunk(byte[] payload) {
        if (recvRaf == null || payload.length < 5) return;
        try {
            int idx = ((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16)
                    | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
            int len = payload.length - 4;
            if (idx < 0) return;
            long off = (long) idx * recvChunk;
            if (off + len > recvSize) len = (int) (recvSize - off);
            if (len <= 0) return;
            recvRaf.seek(off);
            recvRaf.write(payload, 4, len);
            recvBytes += len;
            long now = System.currentTimeMillis();
            if (now - recvLastUi > 500) {
                recvLastUi = now;
                int pc = recvSize <= 0 ? 0 : (int) Math.min(100, recvBytes * 100 / recvSize);
                Bus.post(Bus.P2P_LOG, "接收 " + recvName + "  " + pc + "%  "
                        + com.jiuyue.lanmesh.core.Util.humanSize(recvBytes) + " / "
                        + com.jiuyue.lanmesh.core.Util.humanSize(recvSize));
            }
        } catch (Throwable t) {
            addLog("写入失败：" + t.getMessage());
        }
    }

    private void handleFileDone(byte[] payload) {
        String okSha = "";
        String err = "";
        boolean ok = false;
        try {
            JSONObject o = new JSONObject(new String(payload, "UTF-8"));
            String fileId = o.optString("fileId", "");
            if (!fileId.equals(recvFileId)) throw new IllegalStateException("文件标识不匹配");
            if (recvRaf != null) { recvRaf.close(); recvRaf = null; }
            java.io.InputStream in = new java.io.FileInputStream(recvPart);
            String actual = com.jiuyue.lanmesh.core.Util.sha256(in);
            in.close();
            okSha = actual;
            if (recvSha.length() > 0 && !recvSha.equalsIgnoreCase(actual)) {
                err = "SHA-256 不一致";
            } else if (recvPart.renameTo(recvTarget)) {
                ok = true;
            } else {
                err = "无法保存文件";
            }
        } catch (Throwable t) {
            err = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        }
        try {
            JSONObject res = new JSONObject();
            res.put("fileId", recvFileId);
            res.put("ok", ok);
            res.put("sha256", okSha);
            res.put("error", err);
            if (session != null) {
                session.sendFrame(Protocol.T_FILE_RESULT, res.toString().getBytes("UTF-8"));
            }
        } catch (Throwable ignored) {
        }
        Bus.post(Bus.P2P_LOG, ok
                ? "已接收 " + recvName + "（SHA-256 校验通过）→ " + recvTarget.getName()
                : "接收失败：" + err);
        closeReceive();
    }

    private void closeReceive() {
        try { if (recvRaf != null) recvRaf.close(); } catch (Throwable ignored) {}
        recvRaf = null;
        if (recvPart != null && recvPart.exists()) recvPart.delete();
        recvPart = null;
        recvTarget = null;
        recvFileId = "";
        recvName = "";
        recvSha = "";
        recvBytes = 0;
    }

    /** 尽量读满整个缓冲，只有文件尾才允许短。 */
    private static int readFully(java.io.InputStream in, byte[] buf) throws java.io.IOException {
        int off = 0;
        while (off < buf.length) {
            int r = in.read(buf, off, buf.length - off);
            if (r < 0) break;
            off += r;
        }
        return off == 0 ? -1 : off;
    }

    private static final String LOCAL_TYPE_OFFER = P2pSignal.TYPE_OFFER;
}
