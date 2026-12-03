package com.jiuyue.lanmesh.core;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 解压是"对端发来的不可信文件 → 我们往磁盘写文件"，是这套代码里最容易出安全问题的
 * 一处（Zip Slip）。这些用例就是钉死边界：穿越条目必须被丢弃，合法条目必须原样还原。
 */
public class DirZipExtractTest {

    private File tempDir;

    private File temp() throws Exception {
        if (tempDir == null) {
            tempDir = File.createTempFile("unzip-test", "");
            tempDir.delete();
            tempDir.mkdirs();
        }
        return tempDir;
    }

    /** 造一个 zip：entries 是 "名字" 和 "内容" 交替。 */
    private File makeZip(String name, String... entries) throws Exception {
        File f = new File(temp(), name);
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(f));
        for (int i = 0; i + 1 < entries.length; i += 2) {
            zos.putNextEntry(new ZipEntry(entries[i]));
            zos.write(entries[i + 1].getBytes("UTF-8"));
            zos.closeEntry();
        }
        zos.close();
        return f;
    }

    private static String read(File f) throws Exception {
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    @Test
    public void extractsNestedFilesAndKeepsUtf8Names() throws Exception {
        File zip = makeZip("pack.zip",
                DirZip.MARKER, "{\"app\":\"LinkMesh\"}",
                "照片/a.txt", "hello",
                "照片/sub/b.txt", "world");
        File dest = new File(temp(), "out1");
        int n = DirZip.extract(zip, dest, null);
        assertEquals(2, n);
        assertEquals("hello", read(new File(dest, "照片/a.txt")));
        assertEquals("world", read(new File(dest, "照片/sub/b.txt")));
        // 标记条目不该被解出来
        assertFalse(new File(dest, DirZip.MARKER).exists());
    }

    @Test
    public void dropsZipSlipEntries() throws Exception {
        File zip = makeZip("slip.zip",
                "ok.txt", "ok",
                "../../evil.txt", "pwned",
                "a/../../evil2.txt", "pwned");
        File dest = new File(temp(), "out2");
        int n = DirZip.extract(zip, dest, null);
        assertEquals("只应解出合法的那一个文件", 1, n);
        assertTrue(new File(dest, "ok.txt").isFile());
        // 不能在上级目录留下任何东西
        assertFalse(new File(dest.getParentFile(), "evil.txt").exists());
        assertFalse(new File(dest.getParentFile(), "evil2.txt").exists());
        assertFalse(new File(tempDir.getParentFile(), "evil.txt").exists());
    }

    @Test
    public void stripsAbsoluteAndDriveLetters() throws Exception {
        File zip = makeZip("abs.zip",
                "/etc/passwd", "x",
                "C:/windows/win.ini", "y");
        File dest = new File(temp(), "out3");
        int n = DirZip.extract(zip, dest, null);
        assertEquals(2, n);
        // 绝对路径被降级成相对路径，落在解压目录里
        assertTrue(new File(dest, "etc/passwd").isFile());
        assertTrue(new File(dest, "windows/win.ini").isFile());
        assertFalse(new File("/etc/passwd.lanmesh").exists());
    }

    @Test
    public void rejectsEmptyArchive() throws Exception {
        File zip = makeZip("empty.zip");
        try {
            DirZip.extract(zip, new File(temp(), "out4"), null);
            fail("空压缩包应当抛异常，而不是静默成功");
        } catch (Exception expected) {
            // ok
        }
    }

    @Test
    public void safeEntryRules() {
        assertNull(DirZip.safeEntry("../a"));
        assertNull(DirZip.safeEntry("a/../../b"));
        assertNull(DirZip.safeEntry(""));
        assertNull(DirZip.safeEntry("/"));
        assertEquals("a/b.txt", DirZip.safeEntry("/a/./b.txt"));
        assertEquals("a/b.txt", DirZip.safeEntry("a\\b.txt"));
        assertEquals("windows/x", DirZip.safeEntry("C:/windows/x"));
    }

    @Test
    public void detectsOwnMarker() throws Exception {
        File mine = makeZip("mine.zip", DirZip.MARKER, "{}", "a.txt", "a");
        File other = makeZip("other.zip", "a.txt", "a");
        assertTrue(DirZip.isPackedByApp(mine));
        assertFalse(DirZip.isPackedByApp(other));
        // 不是 zip / 不存在，都不能炸
        File notZip = new File(temp(), "notzip.zip");
        FileOutputStream fos = new FileOutputStream(notZip);
        fos.write("这不是压缩包".getBytes("UTF-8"));
        fos.close();
        assertFalse(DirZip.isPackedByApp(notZip));
        assertFalse(DirZip.isPackedByApp(new File(temp(), "nope.zip")));
    }

    /**
     * 打包端写的标记必须能被解包端的识别逻辑认出来：两边共用 MARKER 常量，
     * 这里锁死"pack 写出来的包 → isPackedByApp 为 true → 解压时跳过标记"。
     */
    @Test
    public void packMarkerRoundTrips() throws Exception {
        File f = new File(temp(), "packed.zip");
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(f));
        DirZip.writeMarker(zos);
        zos.putNextEntry(new ZipEntry("照片/a.txt"));
        zos.write("x".getBytes("UTF-8"));
        zos.closeEntry();
        zos.close();

        assertTrue(DirZip.isPackedByApp(f));
        File dest = new File(temp(), "out-marker");
        assertEquals(1, DirZip.extract(f, dest, null));
        assertEquals("x", read(new File(dest, "照片/a.txt")));
        assertFalse(new File(dest, DirZip.MARKER).exists());
    }
}
