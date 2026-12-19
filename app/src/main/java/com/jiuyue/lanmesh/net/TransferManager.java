package com.jiuyue.lanmesh.net;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.jiuyue.lanmesh.R;
import com.jiuyue.lanmesh.core.Bus;
import com.jiuyue.lanmesh.core.Const;
import com.jiuyue.lanmesh.core.Prefs;
import com.jiuyue.lanmesh.core.Util;
import com.jiuyue.lanmesh.model.ChatMessage;
import com.jiuyue.lanmesh.model.MessageStore;
import com.jiuyue.lanmesh.model.Peer;
import com.jiuyue.lanmesh.ui.ChatActivity;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 传输调度：负责"发送文件"与"通知/取消"两条横切逻辑。
 *
 * 接收入口在 Session（因为接收要按帧顺序读同一个 socket），但接收任务同样
 * 在 here 注册，取消与进度展示才能统一。
 */
public class TransferManager {

    private static final String TAG = "LanMeshTransfer";

    /** 一个进行中的传输（发送或接收）。 */
    public static class Job {
        public final String fileId;
        public final ChatMessage msg;
        public volatile boolean cancelled = false;
        public volatile boolean paused = false;
        /** LocalSend 传输没有暂停这个概念（协议没有这回事），UI 要据此禁用暂停按钮。 */
        public volatile boolean canPause = true;
        public volatile Socket socket;
        public long total;
        public long bytes;
        public long startedAt = System.currentTimeMillis();
        public long lastSampleAt = startedAt;
        public long lastSampleBytes = 0;
        public long speed; // B/s

        public Job(String fileId, ChatMessage msg, long total) {
            this.fileId = fileId;
            this.msg = msg;
            this.total = total;
        }

        public int percent() {
            if (total <= 0) return 0;
            int p = (int) (bytes * 100 / total);
            if (p > 100) p = 100;
            if (p < 0) p = 0;
            return p;
        }

        public void pause() { paused = true; }

        public void resume() { paused = false; }

        public void cancel() {
            cancelled = true;
            Socket s = socket;
            if (s != null) {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private final Context ctx;
    private final Prefs prefs;
    private final MessageStore store;
    private final PeerRegistry peers;
    private final Map<String, Job> jobs = new HashMap<String, Job>();
    private NotificationManager nm;
    private long lastNotifyAt = 0;

    public TransferManager(Context ctx, Prefs prefs, MessageStore store, PeerRegistry peers) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = prefs;
        this.store = store;
        this.peers = peers;
        this.nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        ensureChannel();
    }

    private static final String CH_DONE = "lanmesh_done";

    private void ensureDoneChannel() {
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CH_DONE,
                    "传输完成提醒", NotificationManager.IMPORTANCE_HIGH);
            ch.enableVibration(true);
            ch.setShowBadge(true);
            nm.createNotificationChannel(ch);
        }
    }

    /** 传输完成的强提醒：高优先级通知 + 震动。 */
    public void notifyDone(String text) {
        try {
            ensureDoneChannel();
            if (nm == null) return;
            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CH_DONE)
                    .setSmallIcon(R.drawable.ic_stat_notify)
                    .setContentTitle("传输完成")
                    .setContentText(text)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(NotificationCompat.DEFAULT_VIBRATE | NotificationCompat.DEFAULT_SOUND);
            nm.notify(2100 + (int) (System.currentTimeMillis() % 1000), b.build());
        } catch (Throwable t) {
            Log.w(TAG, "notify done failed", t);
        }
    }

    /** 收到文本消息的强提醒（高优先级 + 震动）。 */
    public void notifyMessage(String from, String text) {
        try {
            ensureDoneChannel();
            if (nm == null) return;
            String body = (from == null ? "" : from + "：") + (text == null ? "" : text);
            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, CH_DONE)
                    .setSmallIcon(R.drawable.ic_stat_notify)
                    .setContentTitle("新消息")
                    .setContentText(body)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(NotificationCompat.DEFAULT_VIBRATE | NotificationCompat.DEFAULT_SOUND);
            nm.notify(3100 + (int) (System.currentTimeMillis() % 1000), b.build());
        } catch (Throwable t) {
            Log.w(TAG, "notify message failed", t);
        }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel("lanmesh_transfer",
                    ctx.getString(R.string.service_channel_name), NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(ctx.getString(R.string.service_channel_desc));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    // ---------------- 发送 ----------------

    /**
     * 发送文件。在后台线程执行，调用方（UI）只负责先落一条 sending 消息。
     *
     * @param uri  通过 ACTION_GET_CONTENT 拿到的 Uri（可为 null，若 path 有效）
     * @param path 本地真实路径（可为 null，若 uri 有效）
     */
    /** 传输历史：失败的成功的一起记，用户才能知道上次为什么没发出去。 */
    private void recordHistory(Peer peer, ChatMessage msg) {
        try {
            if (msg == null || msg.type != ChatMessage.TYPE_FILE) return;
            com.jiuyue.lanmesh.core.History.Entry e = new com.jiuyue.lanmesh.core.History.Entry();
            e.peerName = peer == null ? "?" : peer.displayName();
            e.peerId = peer == null ? null : peer.deviceId;
            e.fileName = msg.fileName;
            e.size = msg.fileSize;
            e.ts = System.currentTimeMillis();
            e.dir = com.jiuyue.lanmesh.core.History.DIR_SEND;
            e.ok = msg.status == ChatMessage.ST_DONE;
            e.error = msg.error;
            e.localPath = msg.sourcePath;
            e.batchId = msg.msgId;
            com.jiuyue.lanmesh.core.History.add(ctx, e);
        } catch (Throwable ignored) {
        }
    }

    public void sendFile(final Peer peer, final ChatMessage msg, final Uri uri, final String path) {
        final Job job = new Job(msg.fileId, msg, msg.fileSize);
        register(job);
        new Thread(new Runnable() {
            @Override
            public void run() {
                doSendFile(peer, msg, uri, path, job);
            }
        }, "lanmesh-send-" + msg.fileId).start();
    }

    private InputStream openInput(Uri uri, String path) throws Exception {
        if (path != null) {
            File f = new File(path);
            if (f.isFile()) return new FileInputStream(f);
        }
        if (uri == null) throw new IllegalStateException("没有可读取的文件来源");
        ContentResolver cr = ctx.getContentResolver();
        InputStream in = cr.openInputStream(uri);
        if (in == null) throw new IllegalStateException("无法打开文件流");
        return in;
    }

    /** 用 LocalSend v2 API 推给对方（官方客户端只认这个协议）。 */
    private void sendViaLocalSend(Peer peer, ChatMessage msg, Uri uri, String path, Job job) {
        InputStream in = null;
        try {
            msg.status = ChatMessage.ST_SENDING;
            msg.progress = 0;
            Bus.post(Bus.MESSAGE_UPDATED, msg);

            com.jiuyue.lanmesh.net.ls.LsDiscovery d =
                    com.jiuyue.lanmesh.core.AppCore.get(ctx).lsDiscovery();
            com.jiuyue.lanmesh.net.ls.LsDevice dev =
                    d == null ? null : d.byFingerprint(peer.lsFingerprint());
            if (dev == null) throw new IllegalStateException("对端已离线");

            in = openInput(uri, path);
            final ChatMessage fmsg = msg;
            com.jiuyue.lanmesh.net.ls.LsClient.Result r =
                    com.jiuyue.lanmesh.net.ls.LsClient.sendFile(ctx, dev, msg.fileName,
                            guessMime(msg.fileName, uri), msg.fileSize, in,
                            new com.jiuyue.lanmesh.net.ls.LsClient.Progress() {
                                @Override
                                public void onProgress(long sent, long total) {
                                    // LocalSend 协议没有暂停/取消接口，只能靠中断本地写入来停
                                    if (job.cancelled) throw new IllegalStateException("已取消");
                                    if (total <= 0) return;
                                    fmsg.progress = (int) (sent * 100 / total);
                                    fmsg.speed = 0;
                                    Bus.post(Bus.MESSAGE_UPDATED, fmsg);
                                }
                            });

            if (r.ok) {
                msg.status = ChatMessage.ST_DONE;
                msg.progress = 100;
                msg.sha256 = null; // LocalSend 没回校验值
                msg.error = null;
            } else if (job.cancelled) {
                msg.status = ChatMessage.ST_CANCELLED;
                msg.error = null;
            } else {
                msg.status = ChatMessage.ST_FAILED;
                msg.error = r.error;
            }
            store.update(msg);
            Bus.post(Bus.MESSAGE_UPDATED, msg);
        } catch (Throwable t) {
            msg.status = job.cancelled ? ChatMessage.ST_CANCELLED : ChatMessage.ST_FAILED;
            msg.error = job.cancelled ? null
                    : (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            store.update(msg);
            Bus.post(Bus.MESSAGE_UPDATED, msg);
        } finally {
            Util.closeQuietly(in);
        }
    }

    private String guessMime(String name, Uri uri) {
        try {
            if (uri != null && "content".equals(uri.getScheme())) {
                String t = ctx.getContentResolver().getType(uri);
                if (t != null && t.length() > 0) return t;
            }
        } catch (Throwable ignored) {
        }
        if (name != null) {
            String n = name.toLowerCase(java.util.Locale.US);
            if (n.endsWith(".png")) return "image/png";
            if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
            if (n.endsWith(".gif")) return "image/gif";
            if (n.endsWith(".webp")) return "image/webp";
            if (n.endsWith(".mp4")) return "video/mp4";
            if (n.endsWith(".mp3")) return "audio/mpeg";
            if (n.endsWith(".pdf")) return "application/pdf";
            if (n.endsWith(".txt")) return "text/plain";
            if (n.endsWith(".zip")) return "application/zip";
            if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        }
        return "application/octet-stream";
    }

    // ---------------- 文件哈希缓存 ----------------
    // 同一个文件重复发（很常见：发错了再发、发给第二台设备）不必重算，
    // 1GB 文件的 SHA-256 在手机 eMMC 上要 5-10 秒，期间用户看到的是 0%。

    private static final int SHA_CACHE_MAX = 200;
    private java.util.Map<String, String> shaCache;

    private synchronized java.util.Map<String, String> shaCache() {
        if (shaCache != null) return shaCache;
        shaCache = new java.util.HashMap<String, String>();
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "sha_cache.txt");
            if (f.isFile()) {
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
                String line;
                while ((line = r.readLine()) != null) {
                    int i = line.indexOf('\t');
                    if (i > 0) shaCache.put(line.substring(0, i), line.substring(i + 1));
                }
                r.close();
            }
        } catch (Throwable ignored) {
        }
        return shaCache;
    }

    private synchronized void shaCachePut(String key, String value) {
        java.util.Map<String, String> map = shaCache();
        map.put(key, value);
        if (map.size() > SHA_CACHE_MAX) {
            // 超量就清空重建，比维护 LRU 简单，代价可忽略
            map.clear();
            map.put(key, value);
        }
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(), "sha_cache.txt");
            java.io.BufferedWriter w = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(new java.io.FileOutputStream(f), "UTF-8"));
            for (java.util.Map.Entry<String, String> e : map.entrySet()) {
                w.write(e.getKey());
                w.write('\t');
                w.write(e.getValue());
                w.write('\n');
            }
            w.close();
        } catch (Throwable ignored) {
        }
    }

    /** 只对真实文件路径做缓存（content:// 拿不到 mtime，同大小不同内容会误命中）。 */
    private String digestOf(Uri uri, String path) throws Exception {
        String key = null;
        if (path != null) {
            try {
                java.io.File f = new java.io.File(path);
                if (f.isFile()) {
                    key = path + "|" + f.length() + "|" + f.lastModified();
                }
            } catch (Throwable ignored) {
            }
        }
        if (key != null) {
            String hit;
            synchronized (this) {
                hit = shaCache().get(key);
            }
            if (hit != null && hit.length() == 64) return hit;
        }
        InputStream in = openInput(uri, path);
        try {
            String d = Util.sha256(in);
            if (key != null && d != null && d.length() == 64) shaCachePut(key, d);
            return d;
        } finally {
            Util.closeQuietly(in);
        }
    }

    private void doSendFile(Peer peer, ChatMessage msg, Uri uri, String path, Job job) {
        retainTemp(path);
        // LocalSend 对端不跑我们的帧协议，走它的 HTTP API（明文 HTTP，无法加密）
        if (peer != null && peer.isLocalSend()) {
            // LocalSend 的 HTTP 上传没有暂停/继续，UI 那边不要再显示一个点了没用的暂停按钮
            job.canPause = false;
            if (prefs.encEnabled()) {
                // 这里是工作线程（sendFile 直接 new Thread），抛出未捕获异常会直接把进程带走，
                // 所以必须走「标记失败」的正常收尾路径，并把自己从 jobs 表里摘掉。
                msg.status = ChatMessage.ST_FAILED;
                msg.error = "已开启传输加密，而 LocalSend 设备只支持明文传输。要发给它请先关闭加密";
                msg.speed = 0;
                try {
                    store.update(msg);
                } catch (Throwable ignored) {
                }
                Bus.post(Bus.MESSAGE_UPDATED, msg);
                Bus.toast("发送失败：" + msg.error);
                recordHistory(peer, msg);
                unregister(job);
                releaseTemp(path);
                return;
            }
            try {
                sendViaLocalSend(peer, msg, uri, path, job);
            } finally {
                releaseTemp(path);
            }
            return;
        }
        Socket socket = null;
        InputStream in = null;
        String failReason = null;
        try {
            // 1) 先整文件流式算 SHA-256（内存恒定 8KB）。1GB 文件在 eMMC 上约 5-10 秒，
            //    换来的是接收端可以无条件校验完整性。
            msg.status = ChatMessage.ST_SENDING;
            msg.progress = -1; // 负数 = 正在算校验值，界面上有反馈，不是卡住
            Bus.post(Bus.MESSAGE_UPDATED, msg);

            String digest = digestOf(uri, path);
            msg.progress = 0;

            if (job.cancelled) throw new InterruptedException("已取消");

            // 2) 建立连接并握手
            socket = new Socket();
            job.socket = socket;
            socket.connect(new InetSocketAddress(peer.host, peer.port), Const.SOCKET_TIMEOUT_MS);
            // 握手与"是否接收"确认阶段，对端可能在等用户点弹窗（最长 TRUST_WAIT_MS=60s）。
            // 这里只给 15 秒的话，对方点"允许"慢一点就必失败。拿到 FILE_ACCEPT 后再调回来。
            socket.setSoTimeout((int) (Const.TRUST_WAIT_MS + 5000));
            socket.setSendBufferSize(256 * 1024);
            Protocol.Reader reader = new Protocol.Reader(socket.getInputStream());
            Protocol.Writer writer = new Protocol.Writer(socket.getOutputStream());

            JSONObject hello = new JSONObject();
            hello.put("magic", Protocol.MAGIC);
            hello.put("proto", Const.PROTO_VERSION);
            hello.put("deviceId", prefs.deviceId());
            hello.put("nickname", prefs.nickname());
            hello.put("port", 0); // 发送方不需要对方回连
            String myNonce = EncHandshake.attach(hello, prefs);
            writer.writeJson(Protocol.T_HELLO, hello);

            if (!handshake(reader, writer, peer, myNonce)) {
                throw new IllegalStateException("对方未确认连接");
            }

            JSONObject offer = new JSONObject();
            offer.put("fileId", msg.fileId);
            offer.put("fileName", msg.fileName);
            offer.put("fileSize", msg.fileSize);
            offer.put("chunkSize", Const.CHUNK_SIZE);
            offer.put("transferMode", "local");
            offer.put("sha256", digest);
            writer.writeJson(Protocol.T_FILE_OFFER, offer);

            // 3) 等接收方给出已收到的块位图（断点续传）
            // 接收方在后台时最长会等用户 10 分钟（Const.BG_FILE_WAIT_MS）才点"接受"，
            // 发送端这里只给 65 秒的话，那个"后台等确认"的功能等于没用：必超时失败。
            socket.setSoTimeout((int) (Const.BG_FILE_WAIT_MS + 5000));
            java.util.BitSet received = new java.util.BitSet();
            long deadline = System.currentTimeMillis() + Const.BG_FILE_WAIT_MS;
            while (true) {
                Protocol.Frame f = reader.read();
                if (f == null) throw new IllegalStateException("连接被中断");
                if (f.type == Protocol.T_FILE_ACCEPT) {
                    received = Protocol.bitsetFromBase64(f.json().optString("bitmap", ""));
                    break;
                } else if (f.type == Protocol.T_FILE_REJECT) {
                    throw new IllegalStateException("对方拒绝接收: " + f.json().optString("reason", "未知"));
                } else if (f.type == Protocol.T_CANCEL) {
                    throw new InterruptedException("对方取消");
                } else if (f.type == Protocol.T_BYE) {
                    throw new IllegalStateException("对方断开连接");
                }
                if (System.currentTimeMillis() > deadline) throw new IllegalStateException("等待接收确认超时");
            }

            socket.setSoTimeout(Const.SOCKET_TIMEOUT_MS); // 数据阶段恢复 15 秒

            // 4) 流式发送。断点续传时先跳过已确认的整块。
            in = openInput(uri, path);
            int chunk = Const.CHUNK_SIZE;
            byte[] buf = new byte[chunk];
            long skipped = 0;
            int totalChunks = (int) ((msg.fileSize + chunk - 1) / chunk);
            int startChunk = 0;
            boolean allReceived = false;
            if (!received.isEmpty()) {
                // 找到第一个未收到的块；它之前的都要跳过
                while (startChunk < totalChunks && received.get(startChunk)) startChunk++;
                allReceived = startChunk >= totalChunks;
                if (allReceived) {
                    // 对端已经收齐了所有块，只是没等到 FILE_DONE（最后一块之后断线）。
                    // 这时不能按 totalChunks*chunk 去 skip：那个偏移大于文件长度，
                    // skip 拿不到那么多字节就会判「源文件读取不完整」，于是这类文件
                    // 永远续传失败。直接跳过数据阶段，重发 FILE_DONE 让对端校验。
                    skipped = msg.fileSize;
                } else {
                    skipped = (long) startChunk * chunk;
                    long remain = skipped;
                    byte[] skipBuf = new byte[64 * 1024];
                    while (remain > 0) {
                        long n = in.skip(remain);
                        if (n <= 0) {
                            // 有些 provider 的流 skip() 恒返回 0。原来退化成一次读 1 字节，
                            // 断点续传 2GB 就要几百万次系统调用，界面像卡死。
                            int want = (int) Math.min(skipBuf.length, remain);
                            int r = in.read(skipBuf, 0, want);
                            if (r < 0) break;
                            n = r;
                        }
                        remain -= n;
                    }
                    if (remain > 0) throw new IllegalStateException("源文件读取不完整，无法续传");
                }
            }
            job.bytes = skipped;
            long sent = skipped;
            int index = startChunk;
            long lastUi = 0;
            long lastPing = 0;
            boolean pausedPosted = false;
            while (!job.cancelled && !allReceived) {
                if (job.paused) {
                    if (!pausedPosted) {
                        pausedPosted = true;
                        msg.status = ChatMessage.ST_PAUSED;
                        msg.speed = 0;
                        store.update(msg);
                        Bus.post(Bus.MESSAGE_UPDATED, msg);
                        updateNotification(job, "已暂停", msg.fileName);
                        try {
                            JSONObject o = new JSONObject();
                            o.put("fileId", msg.fileId);
                            writer.writeJson(Protocol.T_PAUSE, o);
                        } catch (Throwable ignored) {
                        }
                    }
                    long nowP = System.currentTimeMillis();
                    if (nowP - lastPing > 5000) {
                        lastPing = nowP;
                        try {
                            writer.writeJson(Protocol.T_PING, new JSONObject());
                        } catch (Throwable pingErr) {
                            // 对端已断开：暂停状态不能永远挂着，直接结束
                            throw new IllegalStateException("连接已断开");
                        }
                    }
                    Thread.sleep(150);
                    continue;
                }
                if (pausedPosted) {
                    pausedPosted = false;
                    msg.status = ChatMessage.ST_SENDING;
                    store.update(msg);
                    Bus.post(Bus.MESSAGE_UPDATED, msg);
                    try {
                        JSONObject o = new JSONObject();
                        o.put("fileId", msg.fileId);
                        writer.writeJson(Protocol.T_RESUME, o);
                    } catch (Throwable ignored) {
                    }
                }
                // 必须读满一块再用 index 定位写入。原来一次 read 可能只回 30KB，
                // 接收端按 index*chunkSize 落盘，中间就留出一个空洞，
                // 而且位图还标成已收到 —— 大文件永远校验失败、永远从头重传。
                int n = readFull(in, buf);
                if (n < 0) break;
                writer.writeChunk(index, buf, 0, n);
                sent += n;
                index++;
                job.bytes = sent;
                sampleSpeed(job);
                long now = System.currentTimeMillis();
                if (now - lastUi > 200) {
                    lastUi = now;
                    msg.progress = job.percent();
                    msg.speed = job.speed;
                    Bus.post(Bus.MESSAGE_UPDATED, msg);
                    updateNotification(job, "发送", msg.fileName);
                }
            }
            if (job.cancelled) throw new InterruptedException("已取消");

            // 5) 通知对端并等待校验结果
            JSONObject done = new JSONObject();
            done.put("fileId", msg.fileId);
            done.put("sha256", digest);
            done.put("size", msg.fileSize);
            writer.writeJson(Protocol.T_FILE_DONE, done);

            // 校验大文件要时间：按每 MB 1 秒追加，120 秒起、30 分钟封顶
            int resultWait = 120000 + (int) Math.min(1800000L - 120000L, msg.fileSize / 1048576L * 1000L);
            socket.setSoTimeout(Math.max(120000, resultWait));
            boolean ok = false;
            String resultSha = digest;
            String err = "";
            while (true) {
                Protocol.Frame f = reader.read();
                if (f == null) break;
                if (f.type == Protocol.T_FILE_RESULT) {
                    ok = f.json().optBoolean("ok", false);
                    resultSha = f.json().optString("sha256", digest);
                    err = f.json().optString("error", "");
                    break;
                }
                if (f.type == Protocol.T_BYE) break;
            }
            if (!ok) throw new IllegalStateException("接收方校验失败: " + err);

            msg.status = ChatMessage.ST_DONE;
            msg.progress = 100;
            notifyDone("已发送 " + msg.fileName);
            msg.sha256 = resultSha;
            msg.speed = 0;
            store.update(msg);
            Bus.post(Bus.MESSAGE_UPDATED, msg);
            recordHistory(peer, msg);
            Bus.toast("已发送 " + msg.fileName);
        } catch (InterruptedException e) {
            msg.status = ChatMessage.ST_CANCELLED;
            msg.error = "已取消";
            store.update(msg);
            Bus.post(Bus.MESSAGE_UPDATED, msg);
        } catch (Throwable t) {
            // 用户点「取消」会 socket.close()，传输线程随即抛 SocketException / IOException。
            // 不判 cancelled 的话会把刚写好的「已取消」改写成「发送失败：Socket closed」。
            if (job.cancelled) {
                msg.status = ChatMessage.ST_CANCELLED;
                msg.error = "已取消";
                msg.speed = 0;
                store.update(msg);
                Bus.post(Bus.MESSAGE_UPDATED, msg);
            } else {
                Log.w(TAG, "send file failed", t);
                failReason = describe(t);
                msg.status = ChatMessage.ST_FAILED;
                msg.error = failReason;
                msg.speed = 0;
                store.update(msg);
                Bus.post(Bus.MESSAGE_UPDATED, msg);
                recordHistory(peer, msg);
                Bus.toast("发送失败：" + failReason);
            }
        } finally {
            Util.closeQuietly(in);
            if (socket != null) {
                try {
                    socket.close();
                } catch (Throwable ignored) {
                }
            }
            unregister(job);
            updateNotification(job, "发送", msg.fileName);
            // 分享落盘 / 目录打包产生的临时文件：不论成功失败都回收。
            // 用引用计数是因为一对多广播时同一个文件会被并发发多次。
            releaseTemp(path);
        }
    }

    /** 同一个临时文件可能被多台设备并发发送（一对多广播） */
    private static final java.util.Map<String, Integer> TEMP_REFS =
            new java.util.concurrent.ConcurrentHashMap<String, Integer>();

    private static void retainTemp(String path) {
        if (path == null) return;
        synchronized (TEMP_REFS) {
            Integer n = TEMP_REFS.get(path);
            TEMP_REFS.put(path, n == null ? 1 : n + 1);
        }
    }

    /** 引用减到 0 才真删。否则第一台发完就把文件删了，其余几台 FileNotFoundException。 */
    private void releaseTemp(String path) {
        if (path == null || path.length() == 0) return;
        synchronized (TEMP_REFS) {
            Integer n = TEMP_REFS.get(path);
            if (n == null) return;
            if (n > 1) {
                TEMP_REFS.put(path, n - 1);
                return;
            }
            TEMP_REFS.remove(path);
        }
        recycleTemp(path);
    }

    /** 只删我们自己产生的临时副本，用户的原文件绝不碰。 */
    private void recycleTemp(String path) {
        if (path == null || path.length() == 0) return;
        try {
            File f = new File(path);
            File parent = f.getParentFile();
            if (parent == null) return;
            String pn = parent.getCanonicalPath();
            java.util.List<File> dirs = new java.util.ArrayList<File>();
            dirs.add(new File(ctx.getCacheDir(), "share_in"));
            dirs.add(new File(ctx.getCacheDir(), "dirpack"));
            File ext = ctx.getExternalCacheDir();
            if (ext != null) dirs.add(new File(ext, "share_in"));
            for (File d : dirs) {
                try {
                    if (pn.equals(d.getCanonicalPath())) {
                        f.delete();
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 尽量读满整个缓冲，只有文件尾才允许短。 */
    private static int readFull(java.io.InputStream in, byte[] buf) throws java.io.IOException {
        int off = 0;
        while (off < buf.length) {
            int r = in.read(buf, off, buf.length - off);
            if (r < 0) break;
            off += r;
        }
        return off == 0 ? -1 : off;
    }

    private String describe(Throwable t) {
        String m = t.getMessage();
        if (m == null) m = t.getClass().getSimpleName();
        return m;
    }

    /**
     * 客户端握手：HELLO 之后可能收到 TRUST_REQUEST（对方在等自己的用户确认），
     * 这时不是失败，需要继续等对方的最终答复。
     */
    /**
     * @param myNonce HELLO 里带的本端随机数；对端未开加密时可为 null。
     *                协商成功后在收到 HELLO_ACK 的这一步把读写切到加密。
     */
    public boolean handshake(Protocol.Reader reader, Protocol.Writer writer, Peer peer,
                             String myNonce) throws Exception {
        long deadline = System.currentTimeMillis() + Const.TRUST_WAIT_MS + 5000;
        while (System.currentTimeMillis() < deadline) {
            Protocol.Frame f;
            try {
                f = reader.read();
            } catch (Protocol.DecryptException de) {
                throw new IllegalStateException("两端加密口令不一致", de);
            }
            if (f == null) {
                if (writer.encrypted()) {
                    throw new IllegalStateException("对端解不开数据，请确认两端口令一致");
                }
                return false;
            }
            if (f.type == Protocol.T_HELLO_ACK) {
                JSONObject o = f.json();
                if (!o.optBoolean("ok", true)) {
                    String why = o.optString("reason", "");
                    throw new IllegalStateException(why.length() == 0 ? "对方拒绝连接" : why);
                }
                Protocol.Secure sec = EncHandshake.build(o, myNonce, prefs);
                if (sec != null) {
                    writer.setSecure(sec);
                    reader.setSecure(sec);
                }
                peer.nickname = o.optString("nickname", peer.nickname);
                peer.trusted = true;
                peer.lastSeen = System.currentTimeMillis();
                peers.touch(peer.deviceId, peer.host, peer.port);
                return true;
            }
            if (f.type == Protocol.T_TRUST_REQUEST) {
                // 对方正在询问它的用户；继续等待，但给 UI 一个提示
                Bus.post(Bus.TOAST, "等待对方确认连接…");
                continue;
            }
            if (f.type == Protocol.T_TRUST_DENIED) {
                return false;
            }
            if (f.type == Protocol.T_BYE) {
                return false;
            }
        }
        return false;
    }

    private void sampleSpeed(Job job) {
        long now = System.currentTimeMillis();
        long dt = now - job.lastSampleAt;
        if (dt >= 1000) {
            long db = job.bytes - job.lastSampleBytes;
            job.speed = db * 1000 / Math.max(1, dt);
            job.lastSampleAt = now;
            job.lastSampleBytes = job.bytes;
        }
    }

    // ---------------- 任务表 ----------------

    public void register(Job job) {
        synchronized (jobs) {
            jobs.put(job.fileId, job);
        }
    }

    public void unregister(Job job) {
        synchronized (jobs) {
            jobs.remove(job.fileId);
        }
        updateNotification(job, "传输", job.msg == null ? "" : job.msg.fileName);
    }

    /** 暂停：保留连接与任务，发送端每 5 秒发 PING 保活。 */
    public boolean pause(String fileId) {
        Job job = findJob(fileId);
        if (job == null || job.cancelled) return false;
        if (!job.canPause) return false;
        job.paused = true;
        job.msg.status = ChatMessage.ST_PAUSED;
        job.msg.speed = 0;
        if (store != null) store.update(job.msg);
        Bus.post(Bus.MESSAGE_UPDATED, job.msg);
        return true;
    }

    /** 这条传输能不能暂停（LocalSend 上传不支持）。 */
    public boolean canPause(String fileId) {
        Job job = findJob(fileId);
        return job != null && !job.cancelled && job.canPause;
    }

    /** 继续：恢复发送/接收循环。 */
    public boolean resume(String fileId) {
        Job job = findJob(fileId);
        if (job == null || job.cancelled) return false;
        job.paused = false;
        job.msg.status = job.msg.isOutgoing()
                ? ChatMessage.ST_SENDING : ChatMessage.ST_RECEIVING;
        if (store != null) store.update(job.msg);
        Bus.post(Bus.MESSAGE_UPDATED, job.msg);
        return true;
    }

    public boolean cancel(String fileId) {
        Job job;
        synchronized (jobs) {
            job = jobs.get(fileId);
        }
        if (job == null) return false;
        // 允许"暂停中直接取消"：先解除暂停，状态立即落库，不等传输线程
        job.paused = false;
        job.cancelled = true;
        job.msg.status = ChatMessage.ST_CANCELLED;
        job.msg.speed = 0;
        if (job.msg.error == null || job.msg.error.length() == 0) job.msg.error = "已取消";
        if (store != null) store.update(job.msg);
        Bus.post(Bus.MESSAGE_UPDATED, job.msg);
        Socket s = job.socket;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        return true;
    }

    public List<Job> activeJobs() {
        synchronized (jobs) {
            return new ArrayList<Job>(jobs.values());
        }
    }

    public Job findJob(String fileId) {
        synchronized (jobs) {
            return jobs.get(fileId);
        }
    }

    // ---------------- 通知 ----------------

    private void updateNotification(Job job, String action, String name) {
        long now = System.currentTimeMillis();
        boolean finished = job.total > 0 && job.bytes >= job.total;
        // 节流：进度通知最多 2 秒一次，低端机上避免 NotificationManager 抖动
        if (!finished && now - lastNotifyAt < 2000) return;
        lastNotifyAt = now;
        if (nm == null) return;
        try {
            Intent i = new Intent(ctx, ChatActivity.class);
            PendingIntent pi = PendingIntent.getActivity(ctx, 0, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
            NotificationCompat.Builder b = new NotificationCompat.Builder(ctx, "lanmesh_transfer")
                    .setSmallIcon(R.drawable.ic_stat_notify)
                    .setContentTitle(ctx.getString(R.string.transfer_notif_title))
                    .setContentText((name == null ? "" : name) + " · " + job.percent() + "%")
                    .setOngoing(!finished)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .setContentIntent(pi);
            if (job.total > 0) {
                b.setProgress(100, job.percent(), false);
            }
            if (job.cancelled) {
                b.setContentTitle(ctx.getString(R.string.file_cancelled)).setProgress(0, 0, false);
            }
            Notification n = b.build();
            nm.notify(Const.NOTIF_ID_TRANSFER, n);
            if (finished || job.cancelled) {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            nm.cancel(Const.NOTIF_ID_TRANSFER);
                        } catch (Throwable ignored) {
                        }
                    }
                }, 2500);
            }
        } catch (Throwable t) {
            Log.w(TAG, "notify failed", t);
        }
    }

    public void updateProgress(Job job) {
        updateNotification(job, "传输", job.msg == null ? "" : job.msg.fileName);
    }
}
