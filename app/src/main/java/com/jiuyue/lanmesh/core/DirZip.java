package com.jiuyue.lanmesh.core;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.BufferedOutputStream;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.util.zip.ZipFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 把 SAF 选中的整个目录打包成 zip。
 *
 * 为什么用 zip 而不是自己定一套目录清单协议：接收端拿到的是普通文件，
 * 断点续传、校验、历史记录、转发全都能直接复用，不需要在帧协议里
 * 增加新类型，也不会让老版本客户端解析失败。
 *
 * 中文文件名靠 ZipOutputStream 的 UTF-8 条目名（Java 7 起默认），
 * 接收端用系统解压工具打开即可，不会乱码。
 */
public class DirZip {

    /**
     * 本 App 打包时写在压缩包最前面的标记条目。
     *
     * 有了它，接收方一看就知道"这是我们自己打的包"，可以直接给一个
     * 「解压到文件夹」按钮，而不是让用户去装第三方解压工具。第三方解压器
     * 会把这个条目当成一个普通隐藏文件忽略掉，不影响互通。
     */
    public static final String MARKER = ".lanmesh-pack";

    /** 解压条目数上限：一个恶意/异常压缩包能有上百万个条目，逐个建文件会把手机卡死。 */
    private static final int MAX_ENTRIES = 200000;

    public interface Progress {
        /** 已写入字节数、当前处理的文件名 */
        void onProgress(long bytes, String name);
    }

    /**
     * @param treeUri ACTION_OPEN_DOCUMENT_TREE 拿到的目录 URI
     * @param out     目标 zip 文件
     * @return 成功返回文件大小，失败抛异常
     */
    public static long pack(Context ctx, Uri treeUri, File out, Progress cb) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        String rootId = DocumentsContract.getTreeDocumentId(treeUri);
        String rootName = queryName(cr, DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId));
        if (rootName == null || rootName.length() == 0) rootName = "folder";
        rootName = safe(rootName);

        ZipOutputStream zos = null;
        long[] written = new long[]{0};
        try {
            zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out), 64 * 1024));
            zos.setLevel(6);
            writeMarker(zos);
            walk(cr, treeUri, rootId, rootName + "/", zos, cb, written);
            zos.finish();
        } finally {
            try {
                if (zos != null) zos.close();
            } catch (Throwable ignored) {
            }
        }
        return out.length();
    }

    /** 标记条目不计入进度、不算用户文件。 */
    static void writeMarker(ZipOutputStream zos) throws IOException {
        zos.putNextEntry(new ZipEntry(MARKER));
        zos.write("{\"app\":\"LinkMesh\"}".getBytes("UTF-8"));
        zos.closeEntry();
    }

    /**
     * 这个 zip 是不是本 App 打包的（带标记条目）。
     *
     * 只读中央目录，不解压：几百 MB 的包也是毫秒级。文件损坏/不是 zip
     * 一律返回 false，交给调用方走"普通文件"路径 —— 千万不要在这里抛异常。
     */
    public static boolean isPackedByApp(File zip) {
        if (zip == null || !zip.isFile()) return false;
        ZipFile zf = null;
        try {
            zf = new ZipFile(zip);
            return zf.getEntry(MARKER) != null;
        } catch (Throwable t) {
            return false;
        } finally {
            if (zf != null) {
                try {
                    zf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 把 zip 解压到 destDir（目录不存在会自动建）。
     *
     * 解压来源是对端发来的文件，属于不可信输入，所以：
     *  - 拒绝任何带 ".." 的条目（Zip Slip：一个 ../../ 就能往系统目录写文件）；
     *  - 去掉开头的 "/" 和 Windows 盘符，全部当相对路径处理；
     *  - 再用 getCanonicalPath 复核一次必须落在 destDir 内（防符号链接绕过）；
     *  - 条目数与解压后总体积都设上限，剩余空间不足直接中止。
     *
     * @return 实际写出的文件数（目录与标记条目不计）
     */
    public static int extract(File zip, File destDir, Progress cb) throws Exception {
        if (zip == null || !zip.isFile()) throw new IOException("压缩包不存在");
        if (!destDir.exists() && !destDir.mkdirs()) throw new IOException("无法创建解压目录");
        String rootPrefix = destDir.getCanonicalPath() + File.separator;
        String rootSelf = rootPrefix.substring(0, rootPrefix.length() - 1);
        long usable = destDir.getUsableSpace();
        long budget = usable > 0 ? usable - 8L * 1024 * 1024 : Long.MAX_VALUE / 2;

        ZipInputStream zis = null;
        byte[] buf = new byte[64 * 1024];
        int files = 0;
        int entries = 0;
        long written = 0;
        try {
            zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 64 * 1024));
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) throw new IOException("压缩包条目过多，已中止");
                String rel = safeEntry(e.getName());
                if (rel == null) continue; // 空名 / 穿越条目：直接跳过
                if (MARKER.equals(rel)) continue; // 我们自己写的标记，不是用户文件
                File out = new File(destDir, rel);
                String canon = out.getCanonicalPath();
                if (!canon.equals(rootSelf) && !canon.startsWith(rootPrefix)) continue;
                if (e.isDirectory()) {
                    out.mkdirs();
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                FileOutputStream fos = null;
                try {
                    fos = new FileOutputStream(out);
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        written += n;
                        if (written > budget) throw new IOException("空间不足，已中止解压");
                        fos.write(buf, 0, n);
                        if (cb != null) cb.onProgress(written, rel);
                    }
                    fos.flush();
                    files++;
                } finally {
                    if (fos != null) {
                        try {
                            fos.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } finally {
            if (zis != null) {
                try {
                    zis.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (files == 0) throw new IOException("压缩包里没有可解压的文件");
        return files;
    }

    /** 条目名清洗：不安全的返回 null（整条丢弃），否则返回相对路径。 */
    static String safeEntry(String name) {
        if (name == null) return null;
        String n = name.replace('\\', '/');
        while (n.startsWith("/")) n = n.substring(1);
        if (n.length() > 1 && n.charAt(1) == ':') n = n.substring(2); // C:/xxx
        StringBuilder sb = new StringBuilder();
        for (String part : n.split("/")) {
            if (part.length() == 0 || ".".equals(part)) continue;
            if ("..".equals(part)) return null;
            if (sb.length() > 0) sb.append('/');
            sb.append(part);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void walk(ContentResolver cr, Uri treeUri, String docId, String prefix,
                             ZipOutputStream zos, Progress cb, long[] written) throws Exception {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        String[] cols = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        Cursor c = null;
        try {
            c = cr.query(children, cols, null, null, null);
            if (c == null) return;
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (id == null) continue;
                if (name == null || name.length() == 0) name = "unnamed";
                name = safe(name);
                String path = prefix + name;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    zos.putNextEntry(new ZipEntry(path + "/"));
                    zos.closeEntry();
                    walk(cr, treeUri, id, path + "/", zos, cb, written);
                } else {
                    Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                    InputStream in = null;
                    try {
                        in = cr.openInputStream(fileUri);
                        if (in == null) continue;
                        zos.putNextEntry(new ZipEntry(path));
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            zos.write(buf, 0, n);
                            written[0] += n;
                            if (cb != null) cb.onProgress(written[0], path);
                        }
                        zos.closeEntry();
                    } catch (Throwable t) {
                        // 单个文件读不出来不该让整包失败，跳过继续
                        try {
                            zos.closeEntry();
                        } catch (Throwable ignored) {
                        }
                    } finally {
                        try {
                            if (in != null) in.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } finally {
            try {
                if (c != null) c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String queryName(ContentResolver cr, Uri docUri) {
        Cursor c = null;
        try {
            c = cr.query(docUri, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Throwable ignored) {
        } finally {
            try {
                if (c != null) c.close();
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * 只取目录名（不含路径），用于给打包出来的 zip 起名：
     * 「照片.zip」比「folder-1712345678901.zip」对接收方友好得多，
     * 而且系统解压出来的顶层目录名也就对上了。
     */
    public static String rootName(Context ctx, Uri treeUri) {
        try {
            ContentResolver cr = ctx.getContentResolver();
            String rootId = DocumentsContract.getTreeDocumentId(treeUri);
            String n = queryName(cr, DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId));
            if (n == null || n.length() == 0) return "folder";
            return safe(n);
        } catch (Throwable t) {
            return "folder";
        }
    }

    /** zip 条目里不能出现路径分隔符穿越，也不能有控制字符 */
    private static String safe(String n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char ch = n.charAt(i);
            if (ch == '/' || ch == '\\' || ch < 0x20) sb.append('_');
            else sb.append(ch);
        }
        String out = sb.toString().trim();
        if (out.length() == 0) out = "unnamed";
        if (out.length() > 100) {
            // 直接砍尾部会让"前缀相同、后缀不同"的长文件名撞成同名，
            // putNextEntry 抛 duplicate entry 后被上层 catch 吞掉 → 文件静默丢失。
            // 保留尾部（后缀往往才是区分点），中间用 ~ 标记省略。
            out = out.substring(0, 60) + "~" + out.substring(out.length() - 39);
        }
        return out;
    }
}
