package com.jingxin.jingxinmusic.util;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * FLAC 元数据写入：VORBIS_COMMENT（TITLE / ARTIST / LYRICS）+ PICTURE（front cover）。
 * 保留 STREAMINFO 等原有块，丢弃旧 VORBIS_COMMENT / PICTURE / PADDING 后重建；
 * 音频帧流式拷贝（FLAC 帧无绝对字节偏移，插入元数据不影响解码）。
 */
public final class FlacMetadataWriter {

    private static final String TAG = "FlacMetadataWriter";
    private static final int BUF = 64 * 1024;
    private static final int MAX_BLOCK = 0xFFFFFF;

    public static boolean embed(File file, byte[] cover, String lyric, String title, String artist) {
        File tmp = new File(file.getParent(), file.getName() + ".flac.tmp");
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] magic = new byte[4];
            if (raf.read(magic) < 4 || magic[0] != 'f' || magic[1] != 'L' || magic[2] != 'a' || magic[3] != 'C') {
                return false;
            }
            List<byte[]> blocks = new ArrayList<>();
            while (true) {
                int header = raf.read();
                if (header < 0) return false;
                boolean last = (header & 0x80) != 0;
                int type = header & 0x7F;
                byte[] sizeBuf = new byte[3];
                raf.readFully(sizeBuf);
                int size = ((sizeBuf[0] & 0xFF) << 16) | ((sizeBuf[1] & 0xFF) << 8) | (sizeBuf[2] & 0xFF);
                if (type == 1 || type == 4 || type == 6) {
                    raf.seek(raf.getFilePointer() + size); // 丢弃 padding / 旧 comment / 旧 picture
                } else {
                    byte[] raw = new byte[4 + size];
                    raw[0] = (byte) type; // last 位在写出时统一设置
                    System.arraycopy(sizeBuf, 0, raw, 1, 3);
                    raf.readFully(raw, 4, size);
                    blocks.add(raw);
                }
                if (last) break;
            }
            long audioStart = raf.getFilePointer();

            blocks.add(vorbisBlock(title, artist, lyric));
            byte[] pic = cover != null && cover.length > 0 ? pictureBlock(cover) : null;
            if (pic != null) blocks.add(pic);

            try (OutputStream os = new FileOutputStream(tmp)) {
                os.write(new byte[]{'f', 'L', 'a', 'C'});
                for (int i = 0; i < blocks.size(); i++) {
                    byte[] blk = blocks.get(i);
                    blk[0] = (byte) (i == blocks.size() - 1 ? (blk[0] | 0x80) : (blk[0] & 0x7F));
                    os.write(blk, 0, blk.length);
                }
                copyFrom(raf, audioStart, os);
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

    private static byte[] vorbisBlock(String title, String artist, String lyric) {
        List<byte[]> entries = new ArrayList<>(3);
        addEntry(entries, "TITLE", title);
        addEntry(entries, "ARTIST", artist);
        addEntry(entries, "LYRICS", lyric);

        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] vendor = "jingxin".getBytes(StandardCharsets.UTF_8);
        writeLE32(data, vendor.length);
        data.write(vendor, 0, vendor.length);
        writeLE32(data, entries.size());
        for (byte[] e : entries) {
            writeLE32(data, e.length);
            data.write(e, 0, e.length);
        }
        return block(4, data.toByteArray());
    }

    private static void addEntry(List<byte[]> list, String key, String value) {
        if (value == null || value.trim().isEmpty()) return;
        list.add((key + "=" + value).getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] pictureBlock(byte[] jpg) {
        if (jpg.length > MAX_BLOCK - 64) return null;
        int[] wh = jpegSize(jpg);
        byte[] mime = "image/jpeg".getBytes(StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream d = new ByteArrayOutputStream();
        writeBE32(d, 3);            // picture type = front cover
        writeBE32(d, mime.length);
        d.write(mime, 0, mime.length);
        writeBE32(d, 0);            // description 空
        writeBE32(d, wh[0]);
        writeBE32(d, wh[1]);
        writeBE32(d, 24);           // depth
        writeBE32(d, 0);            // colors
        writeBE32(d, jpg.length);
        d.write(jpg, 0, jpg.length);
        return block(6, d.toByteArray());
    }

    /** 块头：[last|type(1)][size(3, BE)]，last 位此处为 0 */
    private static byte[] block(int type, byte[] data) {
        if (data.length > MAX_BLOCK) return null;
        byte[] out = new byte[4 + data.length];
        out[0] = (byte) type;
        out[1] = (byte) ((data.length >> 16) & 0xFF);
        out[2] = (byte) ((data.length >> 8) & 0xFF);
        out[3] = (byte) (data.length & 0xFF);
        System.arraycopy(data, 0, out, 4, data.length);
        return out;
    }

    /** 从 JPEG 的 SOF 段取宽高（失败返回 0,0；部分播放器不要求非零） */
    private static int[] jpegSize(byte[] j) {
        int p = 2;
        while (p + 9 < j.length) {
            if ((j[p] & 0xFF) != 0xFF) {
                p++;
                continue;
            }
            int marker = j[p + 1] & 0xFF;
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                p += 2;
                continue;
            }
            boolean sof = marker >= 0xC0 && marker <= 0xCF
                    && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
            if (sof) {
                int h = ((j[p + 5] & 0xFF) << 8) | (j[p + 6] & 0xFF);
                int w = ((j[p + 7] & 0xFF) << 8) | (j[p + 8] & 0xFF);
                return new int[]{w, h};
            }
            int len = ((j[p + 2] & 0xFF) << 8) | (j[p + 3] & 0xFF);
            if (len < 2) break;
            p += 2 + len;
        }
        return new int[]{0, 0};
    }

    private static void writeLE32(ByteArrayOutputStream os, int v) {
        os.write(v & 0xFF);
        os.write((v >> 8) & 0xFF);
        os.write((v >> 16) & 0xFF);
        os.write((v >> 24) & 0xFF);
    }

    private static void writeBE32(ByteArrayOutputStream os, int v) {
        os.write((v >> 24) & 0xFF);
        os.write((v >> 16) & 0xFF);
        os.write((v >> 8) & 0xFF);
        os.write(v & 0xFF);
    }

    private static void copyFrom(RandomAccessFile raf, long from, OutputStream os) throws Exception {
        raf.seek(from);
        byte[] buf = new byte[BUF];
        int n;
        while ((n = raf.read(buf)) > 0) os.write(buf, 0, n);
    }

    private FlacMetadataWriter() {
    }
}
