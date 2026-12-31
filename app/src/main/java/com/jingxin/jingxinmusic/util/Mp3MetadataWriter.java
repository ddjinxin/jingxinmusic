package com.jingxin.jingxinmusic.util;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * MP3 元数据写入（ID3v2.4，UTF-8）：TIT2 标题 / TPE1 歌手 / APIC 封面 / USLT 歌词。
 * 原 ID3 标签整体替换，音频帧流式拷贝（内存只占新标签，不载入整个文件）。
 */
public final class Mp3MetadataWriter {

    private static final String TAG = "Mp3MetadataWriter";
    private static final int BUF = 64 * 1024;

    public static boolean embed(File file, byte[] cover, String lyric, String title, String artist) {
        File tmp = new File(file.getParent(), file.getName() + ".id3.tmp");
        try {
            long audioStart = audioStartOf(file);
            byte[] tag = buildTag(cover, lyric, title, artist);
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = new FileOutputStream(tmp)) {
                out.write(tag);
                skipFully(in, audioStart);
                byte[] buf = new byte[BUF];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (!file.delete()) {
                tmp.delete();
                return false;
            }
            if (!tmp.renameTo(file)) {
                tmp.delete();
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "写入失败: " + e.getMessage());
            tmp.delete();
            return false;
        }
    }

    /** 原 ID3 标签之后的音频起始偏移；无标签为 0 */
    private static long audioStartOf(File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] h = new byte[10];
            if (raf.read(h) < 10) return 0;
            if (h[0] != 'I' || h[1] != 'D' || h[2] != '3') return 0;
            int ver = h[3] & 0xFF;
            int flags = h[5] & 0xFF;
            long total = 10 + syncsafe(h, 6);
            if (ver == 4 && (flags & 0x10) != 0) total += 10; // footer
            return Math.min(total, raf.length());
        } catch (Exception e) {
            return 0;
        }
    }

    private static byte[] buildTag(byte[] cover, String lyric, String title, String artist) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeFrame(body, "TIT2", textFrame(title));
        writeFrame(body, "TPE1", textFrame(artist));
        if (cover != null && cover.length > 0) writeFrame(body, "APIC", apicFrame(cover));
        if (lyric != null && !lyric.trim().isEmpty()) writeFrame(body, "USLT", usltFrame(lyric));

        byte[] frames = body.toByteArray();
        byte[] tag = new byte[10 + frames.length];
        tag[0] = 'I';
        tag[1] = 'D';
        tag[2] = '3';
        tag[3] = 4; // v2.4.0
        tag[4] = 0;
        tag[5] = 0;
        writeSyncsafe(tag, 6, frames.length);
        System.arraycopy(frames, 0, tag, 10, frames.length);
        return tag;
    }

    /** 文本帧：enc(1) + UTF-8 文本 */
    private static byte[] textFrame(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[1 + b.length];
        out[0] = 3; // UTF-8
        System.arraycopy(b, 0, out, 1, b.length);
        return out;
    }

    /** 封面帧：enc + mime\0 + pictureType(3=front) + 空描述\0 + 图片字节 */
    private static byte[] apicFrame(byte[] jpg) {
        byte[] mime = "image/jpeg".getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        os.write(3);
        os.write(mime, 0, mime.length);
        os.write(0);
        os.write(3);
        os.write(0);
        os.write(jpg, 0, jpg.length);
        return os.toByteArray();
    }

    /** 非同步歌词帧：enc + lang(3) + 空描述\0 + 歌词文本 */
    private static byte[] usltFrame(String lyric) {
        byte[] t = lyric.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[5 + t.length];
        out[0] = 3;
        out[1] = 'u';
        out[2] = 'n';
        out[3] = 'd';
        out[4] = 0;
        System.arraycopy(t, 0, out, 5, t.length);
        return out;
    }

    /** 帧：[id(4)][size syncsafe(4)][flags(2)][payload] */
    private static void writeFrame(ByteArrayOutputStream body, String id, byte[] payload) {
        if (payload == null) return;
        byte[] h = new byte[10];
        byte[] idb = id.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(idb, 0, h, 0, 4);
        writeSyncsafe(h, 4, payload.length);
        body.write(h, 0, 10);
        body.write(payload, 0, payload.length);
    }

    private static void writeSyncsafe(byte[] d, int off, int v) {
        d[off] = (byte) ((v >> 21) & 0x7F);
        d[off + 1] = (byte) ((v >> 14) & 0x7F);
        d[off + 2] = (byte) ((v >> 7) & 0x7F);
        d[off + 3] = (byte) (v & 0x7F);
    }

    private static long syncsafe(byte[] d, int off) {
        return ((long) (d[off] & 0x7F) << 21)
                | ((long) (d[off + 1] & 0x7F) << 14)
                | ((long) (d[off + 2] & 0x7F) << 7)
                | (d[off + 3] & 0x7F);
    }

    private static void skipFully(InputStream in, long n) throws Exception {
        while (n > 0) {
            long skipped = in.skip(n);
            if (skipped <= 0) {
                if (in.read() < 0) return;
                skipped = 1;
            }
            n -= skipped;
        }
    }

    private Mp3MetadataWriter() {
    }
}
