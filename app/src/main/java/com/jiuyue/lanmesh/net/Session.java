package com.jiuyue.lanmesh.net;

import android.content.Context;
import android.util.Log;

import com.jiuyue.lanmesh.core.Bus;
import com.jiuyue.lanmesh.core.Const;
import com.jiuyue.lanmesh.core.Prefs;
import com.jiuyue.lanmesh.core.Util;
import com.jiuyue.lanmesh.model.ChatMessage;
import com.jiuyue.lanmesh.model.MessageStore;
import com.jiuyue.lanmesh.model.Peer;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.util.BitSet;

/**
 * 一条入站 TCP 连接的处理器（服务端侧）。
 *
 * 每条连接都是"短连接 + 多帧"：握手一次后可连续发文本或完成一个文件，
 * 完成后关闭。这样不需要维护长连接心跳，切后台被系统冻结也不会留下
 * 半死不活的 socket。
 */
public class Session implements Runnable {
    /** 单个入站文件的大小上限，防对端用超大 fileSize 把接收端存储写满 */
    private static final long MAX_INCOMING_BYTES = 64L * 1024 * 1024 * 1024;

    private static final String TAG = "LanMeshSession";

    public interface FileGate {
        /**
         * 询问用户是否接收文件（阻塞到用户点按或 60 秒超时）。
         *
         * @param batchIndex 这一批里的第几个（1 起）；对端没带时为 0
         * @param batchTotal 这一批共几个；对端没带时为 0
         */
        boolean askAccept(String deviceId, String fileName, long size, int batchIndex, int batchTotal);
    }

    public interface TrustGate {
        /**
         * 询问用户是否信任该设备。实现方需要阻塞等待用户点击（带 60 秒超时）。
         */
        boolean askTrust(String deviceId, String nickname, String host);
    }

    private final Context ctx;
    private final Socket socket;
    private final Prefs prefs;
    private final MessageStore store;
    private final PeerRegistry peers;
    private final TransferManager transfer;
    private final TrustGate trustGate;
    private final FileGate fileGate;

    public Session(Context ctx, Socket socket, Prefs prefs, MessageStore store,
                   PeerRegistry peers, TransferManager transfer, TrustGate gate, FileGate fileGate) {
        this.ctx = ctx.getApplicationContext();
        this.socket = socket;
        this.prefs = prefs;
        this.store = store;
        this.peers = peers;
        this.transfer = transfer;
        this.trustGate = gate;
        this.fileGate = fileGate;
    }

    @Override
    public void run() {
        boolean pendingTrust = false;
        Protocol.Reader reader = null;
        Protocol.Writer writer = null;
        try {
            socket.setSoTimeout(Const.SOCKET_TIMEOUT_MS);
            socket.setReceiveBufferSize(256 * 1024);
            reader = new Protocol.Reader(socket.getInputStream());
            writer = new Protocol.Writer(socket.getOutputStream());

            Protocol.Frame first = reader.read();
            if (first == null || first.type != Protocol.T_HELLO) {
                Log.w(TAG, "非 HELLO 首帧，关闭");
                return;
            }
            JSONObject hello = first.json();
            if (!Protocol.MAGIC.equals(hello.optString("magic", ""))) {
                Log.w(TAG, "magic 不匹配，关闭");
                return;
            }
            final String deviceId = hello.optString("deviceId", "");
            final String nickname = hello.optString("nickname", "");
            final int listenPort = hello.optInt("port", 0);
            if (deviceId.length() < 8) return;
            if (deviceId.equals(prefs.deviceId())) return;

            final String host = socket.getInetAddress().getHostAddress();
            Peer peer = peers.get(deviceId);
            if (peer == null) {
                peers.upsert(deviceId, nickname, host, listenPort > 0 ? listenPort : Const.DEFAULT_TCP_PORT, Peer.SRC_MANUAL);
                peer = peers.get(deviceId);
            }
            if (peer == null) return;
            peer.nickname = nickname;
            peer.lastSeen = System.currentTimeMillis();
            boolean trusted = prefs.isTrusted(deviceId);
            // deviceId 是对方自称的，来源 IP 也不是身份。已信任设备的地址只允许由
            // 发现广播或本机主动连接更新，否则同网段任何人发一个伪造 HELLO
            // 就能把"你朋友"的地址改到自己身上，之后发过去的文件全进了攻击者手里。
            if (!trusted) {
                if (listenPort > 0) peer.port = listenPort;
                peer.host = host;
                prefs.rememberPeerAddress(deviceId, host, listenPort > 0 ? listenPort : peer.port);
            }
            if (!trusted) {
                if (prefs.isDenied(deviceId)) {
                    JSONObject o = new JSONObject();
                    o.put("reason", "已被拒绝");
                    writer.writeJson(Protocol.T_TRUST_DENIED, o);
                    return;
                }
                JSONObject req = new JSONObject();
                req.put("deviceId", prefs.deviceId());
                req.put("nickname", prefs.nickname());
                writer.writeJson(Protocol.T_TRUST_REQUEST, req);

                boolean allow = trustGate != null && trustGate.askTrust(deviceId, nickname, host);
                if (!allow) {
                    // 注意：拒绝列表由 NetService 在"用户明确点拒绝"时写入；
                    // 用户不在场导致的超时不能永久拉黑，否则以后再也连不上。
                    JSONObject o = new JSONObject();
                    o.put("reason", "对方拒绝");
                    writer.writeJson(Protocol.T_TRUST_DENIED, o);
                    return;
                }
                pendingTrust = true; // 先不落库：等确认对端口令一致（首帧能解开）再记住
            }

            JSONObject ack = new JSONObject();
            ack.put("ok", true);
            ack.put("deviceId", prefs.deviceId());
            ack.put("nickname", prefs.nickname());
            ack.put("port", 0);

            // 加密协商：在 ACK 之前算好，ACK 之后双方同时切换
            String myNonce = EncHandshake.attachAck(ack, prefs);
            Protocol.Secure sec;
            try {
                sec = EncHandshake.build(hello, myNonce, prefs);
            } catch (Exception enc) {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("reason", EncHandshake.why(enc));
                writer.writeJson(Protocol.T_HELLO_ACK, err);
                Log.w(TAG, "enc negotiation failed: " + EncHandshake.why(enc));
                return;
            }

            writer.writeJson(Protocol.T_HELLO_ACK, ack);
            // 注意：这两行之间不要再插入任何写帧，对端此刻已经/即将切到加密通道
            if (sec != null) {
                writer.setSecure(sec);
                reader.setSecure(sec);
            } else if (pendingTrust) {
                // 明文会话没有"口令一致性"可验，维持原来的行为
                prefs.trust(deviceId);
                peer.trusted = true;
                pendingTrust = false;
                Bus.post(Bus.PEERS_CHANGED, null);
            }

            // 握手后可以连续多帧：文本 → ACK；文件 → 收完再继续
            while (true) {
                Protocol.Frame f = reader.read();
                if (f == null) break;
                if (pendingTrust) {
                    // 能解开第一帧 = 对端口令与本机一致，此时才把设备写进信任列表
                    pendingTrust = false;
                    prefs.trust(deviceId);
                    peer.trusted = true;
                    Bus.post(Bus.PEERS_CHANGED, null);
                }
                if (f.type == Protocol.T_TEXT) {
                    handleText(f.json(), peer, writer);
                } else if (f.type == Protocol.T_FILE_OFFER) {
                    handleFileOffer(f.json(), peer, reader, writer);
                } else if (f.type == Protocol.T_PING) {
                    writer.writeJson(Protocol.T_PONG, new JSONObject());
                } else if (f.type == Protocol.T_CANCEL) {
                    String fid = f.json().optString("fileId", "");
                    transfer.cancel(fid);
                } else if (f.type == Protocol.T_BYE) {
                    break;
                }
            }
        } catch (Protocol.DecryptException de) {
            Log.w(TAG, "decrypt failed", de);
            Bus.toast("有设备尝试连接，但两端口令不一致");
        } catch (Throwable t) {
            String m = t.getMessage();
            if (m != null && m.contains("Socket closed")) {
                Log.i(TAG, "socket closed");
            } else {
                Log.w(TAG, "session error", t);
            }
        } finally {
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void handleText(JSONObject o, Peer peer, Protocol.Writer writer) {
        try {
            String text = o.optString("text", "");
            if (text.length() == 0) return;
            // 发送端 UI 有这个上限，接收端原来没有：对端发一个 2MB 文本帧就整段落库
            if (text.length() > Const.MAX_TEXT_CHARS) text = text.substring(0, Const.MAX_TEXT_CHARS);
            ChatMessage msg = new ChatMessage();
            msg.msgId = o.optString("msgId", msg.msgId);
            msg.peerDeviceId = peer.deviceId;
            msg.direction = ChatMessage.DIR_IN;
            msg.type = ChatMessage.TYPE_TEXT;
            msg.text = text;
            msg.timestamp = o.optLong("timestamp", System.currentTimeMillis());
            msg.status = ChatMessage.ST_SENT;
            store.append(msg);
            peer.lastSeen = System.currentTimeMillis();
            peers.touch(peer.deviceId, peer.host, peer.port);
            Bus.post(Bus.MESSAGE_NEW, msg);
            Bus.post(Bus.PEERS_CHANGED, null);
            transfer.notifyMessage(peer.displayName(), text);

            JSONObject ack = new JSONObject();
            ack.put("msgId", msg.msgId);
            ack.put("ok", true);
            writer.writeJson(Protocol.T_TEXT_ACK, ack);
        } catch (Throwable t) {
            Log.w(TAG, "handleText failed", t);
        }
    }

    // ---------------- 文件接收 ----------------

    private void handleFileOffer(JSONObject offer, Peer peer, Protocol.Reader reader, Protocol.Writer writer) {
        String fileId = offer.optString("fileId", "");
        String fileName = Util.safeFileName(offer.optString("fileName", "file"));
        long fileSize = offer.optLong("fileSize", 0);
        int chunkSize = offer.optInt("chunkSize", Const.CHUNK_SIZE);
        String sha = offer.optString("sha256", "");
        if (fileId.length() == 0 || fileSize <= 0 || chunkSize <= 0) {
            reject(writer, fileId, "参数不合法");
            return;
        }
        if (chunkSize > Const.MAX_FRAME_BYTES - 8) {
            reject(writer, fileId, "分块过大");
            return;
        }
        // chunkSize 只校验了上界：对端给个 1 字节的 chunkSize + 2GB 大小，
        // totalChunks 就是 20 亿，下面的 new BitSet(2e9) 直接 OOM（或强转负数抛 NegativeArraySize）。
        if (chunkSize < 1024) {
            reject(writer, fileId, "分块过小");
            return;
        }
        long totalChunksL = (fileSize + chunkSize - 1) / chunkSize;
        if (totalChunksL <= 0 || totalChunksL > (1L << 22)) {
            reject(writer, fileId, "分块数量非法");
            return;
        }

        // 关闭"自动接收"后，先问用户是否接收（60 秒超时按拒绝处理）
        int batchIndex = offer.optInt("batchIndex", 0);
        int batchTotal = offer.optInt("batchTotal", 0);
        if (!prefs.autoAcceptFiles()) {
            boolean accept = fileGate != null
                    && fileGate.askAccept(peer.deviceId, fileName, fileSize, batchIndex, batchTotal);
            if (!accept) {
                reject(writer, fileId, "对方未接受文件");
                return;
            }
        }

        File dir = getReceiveDir();
        if (dir == null) {
            reject(writer, fileId, "无法创建保存目录");
            return;
        }
        // fileSize 完全由对端决定，且后面会 raf.setLength(fileSize)。
        // 一个 6TB 的声称值在 free==0 的机型上能直接跳过检查、把 .part 撑爆磁盘。
        if (fileSize <= 0 || fileSize > MAX_INCOMING_BYTES) {
            reject(writer, fileId, "文件过大或大小非法");
            return;
        }
        long free = dir.getUsableSpace();
        if (free <= 0 || free < fileSize + 8L * 1024 * 1024) {
            reject(writer, fileId, "对方存储空间不足");
            return;
        }

        int totalChunks = (int) totalChunksL;
        File partFile = new File(dir, ".part-" + fileId);
        File stateFile = new File(dir, ".state-" + fileId);

        BitSet bits = new BitSet(totalChunks);
        boolean resumable = false;
        if (partFile.isFile() && stateFile.isFile()) {
            try {
                String s = readSmall(stateFile);
                JSONObject st = new JSONObject(s);
                if (st.optLong("size", -1) == fileSize
                        && st.optInt("chunkSize", -1) == chunkSize
                        && st.optInt("total", -1) == totalChunks
                        && partFile.length() == fileSize) {
                    bits = Protocol.bitsetFromBase64(st.optString("bits", ""));
                    resumable = true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "resume state broken, restart", t);
            }
        }
        if (!resumable) {
            // 重新开始：清掉旧碎片，避免随机写残留脏数据
            if (partFile.exists()) partFile.delete();
            if (stateFile.exists()) stateFile.delete();
            bits.clear();
        }

        // 先把"已收到哪些块"告诉发送方，再开始收
        try {
            JSONObject acc = new JSONObject();
            acc.put("fileId", fileId);
            acc.put("bitmap", Protocol.bitsetToBase64(bits));
            acc.put("chunkSize", chunkSize);
            writer.writeJson(Protocol.T_FILE_ACCEPT, acc);
        } catch (Throwable t) {
            Log.w(TAG, "send accept failed", t);
            return;
        }

        ChatMessage msg;
        boolean isNew = false;
        ChatMessage existing = store.find(peer.deviceId, "file-" + fileId);
        if (existing != null) {
            // 同一 fileId 重传（断点续传/重试）：复用原消息，避免聊天记录出现两条
            msg = existing;
            msg.fileName = fileName;
            msg.fileSize = fileSize;
            msg.sha256 = sha;
            msg.status = ChatMessage.ST_RECEIVING;
            msg.error = null;
            msg.speed = 0;
            msg.progress = (int) (Protocol.countSet(bits, totalChunks) * 100L / Math.max(1, totalChunks));
            store.update(msg);
        } else {
            msg = new ChatMessage();
            msg.msgId = "file-" + fileId;
            msg.peerDeviceId = peer.deviceId;
            msg.direction = ChatMessage.DIR_IN;
            msg.type = ChatMessage.TYPE_FILE;
            msg.fileId = fileId;
            msg.fileName = fileName;
            msg.fileSize = fileSize;
            msg.sha256 = sha;
            msg.timestamp = System.currentTimeMillis();
            msg.status = ChatMessage.ST_RECEIVING;
            msg.transferMode = "local";
            msg.progress = (int) (Protocol.countSet(bits, totalChunks) * 100L / Math.max(1, totalChunks));
            store.append(msg);
            isNew = true;
        }
        Bus.post(isNew ? Bus.MESSAGE_NEW : Bus.MESSAGE_UPDATED, msg);

        TransferManager.Job job = new TransferManager.Job(fileId, msg, fileSize);
        job.bytes = (long) Protocol.countSet(bits, totalChunks) * chunkSize;
        if (job.bytes > fileSize) job.bytes = fileSize;
        job.socket = socket;
        transfer.register(job);

        RandomAccessFile raf = null;
        boolean ok = false;
        String error = "";
        try {
            raf = new RandomAccessFile(partFile, "rw");
            raf.setLength(fileSize);

            long lastStateAt = 0;
            long lastUiAt = 0;
            long lastSpeedAt = System.currentTimeMillis();
            long lastSpeedBytes = job.bytes;
            // 原来是"单文件 10 分钟绝对超时"：慢 Wi-Fi 传 1GB、或者传一半暂停一会儿，
            // 到点就被判「接收超时」。改成空闲超时：只要还在收数据就一直往后顺延。
            final long idleLimit = 60 * 1000L;
            long deadline = System.currentTimeMillis() + idleLimit;

            boolean pausedPosted = false;
            while (!job.cancelled) {
                if (job.paused) {
                    if (!pausedPosted) {
                        pausedPosted = true;
                        msg.status = ChatMessage.ST_PAUSED;
                        msg.speed = 0;
                        store.update(msg);
                        Bus.post(Bus.MESSAGE_UPDATED, msg);
                    }
                    try { Thread.sleep(150); } catch (InterruptedException ie) { break; }
                    continue;
                }
                if (pausedPosted) {
                    pausedPosted = false;
                    msg.status = ChatMessage.ST_RECEIVING;
                    store.update(msg);
                    Bus.post(Bus.MESSAGE_UPDATED, msg);
                    deadline = System.currentTimeMillis() + idleLimit;
                }
                if (System.currentTimeMillis() > deadline) {
                    error = "接收超时";
                    break;
                }
                Protocol.Frame f = reader.read();
                if (f == null) {
                    error = "连接中断";
                    break;
                }
                if (f.type == Protocol.T_CHUNK) {
                    if (f.payload.length < 5) continue;
                    int idx = ((f.payload[0] & 0xFF) << 24) | ((f.payload[1] & 0xFF) << 16)
                            | ((f.payload[2] & 0xFF) << 8) | (f.payload[3] & 0xFF);
                    int len = f.payload.length - 4;
                    if (idx < 0 || idx >= totalChunks) continue;
                    long off = (long) idx * chunkSize;
                    if (off + len > fileSize) len = (int) (fileSize - off);
                    if (len <= 0) continue;
                    raf.seek(off);
                    raf.write(f.payload, 4, len);
                    bits.set(idx);
                    job.bytes += len;
                    if (job.bytes > fileSize) job.bytes = fileSize;

                    long now = System.currentTimeMillis();
                    if (now - lastSpeedAt >= 1000) {
                        job.speed = (job.bytes - lastSpeedBytes) * 1000L
                                / Math.max(1L, now - lastSpeedAt);
                        lastSpeedAt = now;
                        lastSpeedBytes = job.bytes;
                    }
                    if (now - lastUiAt > 200) {
                        lastUiAt = now;
                        msg.progress = job.percent();
                        msg.speed = job.speed;
                        Bus.post(Bus.MESSAGE_UPDATED, msg);
                        transfer.updateProgress(job);
                    }
                    // 每 32 块（4MB）落一次位图，兼顾断电续传与 IO 开销
                    if (now - lastStateAt > 1500) {
                        lastStateAt = now;
                        writeState(stateFile, fileSize, chunkSize, totalChunks, bits);
                    }
                    deadline = now + idleLimit;
                } else if (f.type == Protocol.T_FILE_DONE) {
                    String senderSha = f.json().optString("sha256", sha);
                    if (senderSha.length() > 0) sha = senderSha;
                    // "对方发完了"不等于"我收全了"：中间有块丢了也会走到这里。
                    // 不数位图就直接 ok=true，会得到一个满是空洞、却标成已完成的文件。
                    int got = 0;
                    for (int i = 0; i < totalChunks; i++) if (bits.get(i)) got++;
                    if (got != totalChunks) {
                        error = "对方提前结束，缺 " + (totalChunks - got) + " 块";
                        break;
                    }
                    ok = true;
                    break;
                } else if (f.type == Protocol.T_PAUSE) {
                    msg.status = ChatMessage.ST_PAUSED;
                    msg.error = "对方已暂停";
                    msg.speed = 0;
                    store.update(msg);
                    Bus.post(Bus.MESSAGE_UPDATED, msg);
                } else if (f.type == Protocol.T_RESUME) {
                    // 本机也处于暂停时，不要被对方的 RESUME 覆盖
                    if (!job.paused) {
                        msg.status = ChatMessage.ST_RECEIVING;
                        msg.error = null;
                        store.update(msg);
                        Bus.post(Bus.MESSAGE_UPDATED, msg);
                    }
                } else if (f.type == Protocol.T_CANCEL) {
                    error = "对方取消";
                    break;
                } else if (f.type == Protocol.T_BYE) {
                    error = "对方断开";
                    break;
                } else if (f.type == Protocol.T_PING) {
                    writer.writeJson(Protocol.T_PONG, new JSONObject());
                    deadline = System.currentTimeMillis() + idleLimit;
                }
            }
            if (job.cancelled) error = "已取消";
        } catch (Throwable t) {
            Log.w(TAG, "receive failed", t);
            error = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        } finally {
            Util.closeQuietly(raf);
            writeState(stateFile, fileSize, chunkSize, totalChunks, bits);
            transfer.unregister(job);
        }

        if (!ok) {
            boolean cancelled = job.cancelled;
            msg.status = cancelled ? ChatMessage.ST_CANCELLED : ChatMessage.ST_FAILED;
            msg.error = error;
            msg.speed = 0;
            store.update(msg);
            Bus.post(Bus.MESSAGE_UPDATED, msg);
            try {
                JSONObject r = new JSONObject();
                r.put("fileId", fileId);
                r.put("ok", false);
                r.put("error", error);
                writer.writeJson(Protocol.T_FILE_RESULT, r);
            } catch (Throwable ignored) {
            }
            return;
        }

        // 校验 SHA-256（流式，内存恒定）
        msg.progress = 100;
        msg.speed = 0;
        msg.status = ChatMessage.ST_RECEIVING;
        Bus.post(Bus.MESSAGE_UPDATED, msg);

        String actual;
        try {
            actual = Util.sha256(partFile);
        } catch (Throwable t) {
            actual = "";
        }
        // 原来写成"没有校验值就算通过"，等于把安全判断交给对端：
        // 只要它不发 sha256，传一半断开也会被当成成功。
        boolean hashOk = sha.length() == 64 && actual.length() == 64
                && actual.equalsIgnoreCase(sha);
        if (!hashOk) {
            msg.status = ChatMessage.ST_FAILED;
            msg.error = "SHA-256 校验失败";
            store.update(msg);
            Bus.post(Bus.MESSAGE_UPDATED, msg);
            try {
                JSONObject r = new JSONObject();
                r.put("fileId", fileId);
                r.put("ok", false);
                r.put("error", "SHA-256 校验失败");
                r.put("sha256", actual);
                writer.writeJson(Protocol.T_FILE_RESULT, r);
            } catch (Throwable ignored) {
            }
            // 保留 .part，但删掉状态位图：否则下次续传会认为"所有块都收到了"，
            // 直接跳过数据只等 FILE_DONE，反复校验失败
            stateFile.delete();
            return;
        }

        File target = Util.uniqueFile(dir, fileName);
        if (partFile.renameTo(target)) {
            stateFile.delete();
            // 先回执再做后续处理：往 SAF 目录复制 4GB 要几分钟，
            // 而发送端只等 120 秒 —— 晚回会让它显示"发送失败"，这边却显示已接收。
            try {
                JSONObject early = new JSONObject();
                early.put("fileId", fileId);
                early.put("ok", true);
                early.put("sha256", actual);
                writer.writeJson(Protocol.T_FILE_RESULT, early);
            } catch (Throwable ignored) {
            }
            // 如果用户在设置里选了 SAF 目录（公共文件夹），把文件复制过去，
            // 否则 Android/data 下的文件第三方文件管理器没有权限打开。
            String tree = prefs.saveTreeUri();
            String moved = null;
            if (tree != null && tree.length() > 0) {
                moved = copyToTree(tree, target, fileName);
                if (moved != null) {
                    // 复制成功就删掉应用目录里的副本，避免占两份空间
                    target.delete();
                }
            }
            msg.status = ChatMessage.ST_DONE;
            msg.localPath = moved != null ? moved : target.getAbsolutePath();
            msg.sha256 = actual;
            msg.progress = 100;
            store.update(msg);
            Bus.post(Bus.MESSAGE_UPDATED, msg);
            recordHistory(msg, true, null, peer);
            Bus.toast("已接收 " + target.getName());
            transfer.notifyDone("已接收 " + target.getName());
        } else {
            msg.status = ChatMessage.ST_FAILED;
            msg.error = "文件重命名失败";
            store.update(msg);
            Bus.post(Bus.MESSAGE_UPDATED, msg);
            // 不回执的话发送端要空等到读超时，用户看到的是"发送失败：Read timed out"
            try {
                JSONObject r = new JSONObject();
                r.put("fileId", fileId);
                r.put("ok", false);
                r.put("error", "对方保存文件失败");
                writer.writeJson(Protocol.T_FILE_RESULT, r);
            } catch (Throwable ignored) {
            }
        }
    }

    private void reject(Protocol.Writer writer, String fileId, String reason) {
        try {
            JSONObject o = new JSONObject();
            o.put("fileId", fileId);
            o.put("reason", reason);
            writer.writeJson(Protocol.T_FILE_REJECT, o);
        } catch (Throwable ignored) {
        }
    }

    private void writeState(File f, long size, int chunkSize, int total, BitSet bits) {
        FileOutputStream out = null;
        try {
            JSONObject o = new JSONObject();
            o.put("size", size);
            o.put("chunkSize", chunkSize);
            o.put("total", total);
            o.put("bits", Protocol.bitsetToBase64(bits));
            out = new FileOutputStream(f);
            out.write(o.toString().getBytes("UTF-8"));
            out.flush();
        } catch (Throwable t) {
            Log.w(TAG, "write resume state failed", t);
        } finally {
            Util.closeQuietly(out);
        }
    }

    private String readSmall(File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            byte[] buf = new byte[(int) Math.min(f.length(), 256 * 1024)];
            int n = 0;
            while (n < buf.length) {
                int r = in.read(buf, n, buf.length - n);
                if (r < 0) break;
                n += r;
            }
            return new String(buf, 0, n, "UTF-8");
        } finally {
            Util.closeQuietly(in);
        }
    }

    /** 把文件复制到 SAF 选定的目录，返回 content:// URI；失败返回 null。 */
    private String copyToTree(String treeUri, File src, String name) {
        java.io.InputStream in = null;
        java.io.OutputStream out = null;
        try {
            android.net.Uri tree = android.net.Uri.parse(treeUri);
            androidx.documentfile.provider.DocumentFile dir =
                    androidx.documentfile.provider.DocumentFile.fromTreeUri(ctx, tree);
            if (dir == null || !dir.canWrite()) return null;
            androidx.documentfile.provider.DocumentFile doc = dir.createFile(mimeOf(name), name);
            if (doc == null) return null;
            in = new java.io.FileInputStream(src);
            out = ctx.getContentResolver().openOutputStream(doc.getUri());
            if (out == null) return null;
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            Log.i(TAG, "copied to tree: " + doc.getUri());
            return doc.getUri().toString();
        } catch (Throwable t) {
            Log.w(TAG, "copy to tree failed", t);
            return null;
        } finally {
            Util.closeQuietly(in);
            Util.closeQuietly(out);
        }
    }

    private String mimeOf(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    /** 接收侧历史。文件落在哪个绝对路径也要记，历史项点一下就能打开。 */
    private void recordHistory(ChatMessage msg, boolean ok, String error, Peer peer) {
        try {
            if (msg == null || msg.type != ChatMessage.TYPE_FILE) return;
            com.jiuyue.lanmesh.core.History.Entry e = new com.jiuyue.lanmesh.core.History.Entry();
            e.peerName = peer == null ? "?" : peer.displayName();
            e.peerId = peer == null ? null : peer.deviceId;
            e.fileName = msg.fileName;
            e.size = msg.fileSize;
            e.ts = System.currentTimeMillis();
            e.dir = com.jiuyue.lanmesh.core.History.DIR_RECV;
            e.ok = ok;
            e.error = error;
            e.localPath = msg.localPath;
            com.jiuyue.lanmesh.core.History.add(ctx, e);
        } catch (Throwable ignored) {
        }
    }


    private File getReceiveDir() {
        File dir = com.jiuyue.lanmesh.core.StorageUtil.downloadDir(ctx);
        if (dir == null) return null;
        if (!dir.exists() && !dir.mkdirs()) return null;
        return dir;
    }
}
