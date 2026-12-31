package com.jingxin.jingxinmusic.util;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * 将封面、歌词、标题、歌手内嵌到 m4a（ISOBMFF）文件的 moov.udta.meta.ilst
 * 下写入 covr / ©lyr / ©nam / ©ART 标签。
 * 零第三方依赖，纯字节数组操作；只把 moov 读入内存，音频数据流式拷贝（大文件不占双份内存）。
 */
public class M4aMetadataWriter {

    private static final String TAG = "M4aMetadataWriter";

    // ©lyr 的4字节标识：0xA9 + "lyr"
    private static final byte[] TAG_LYR = new byte[]{(byte) 0xA9, 'l', 'y', 'r'};
    // ©nam 标题
    private static final byte[] TAG_NAM = new byte[]{(byte) 0xA9, 'n', 'a', 'm'};
    // ©ART 歌手
    private static final byte[] TAG_ART = new byte[]{(byte) 0xA9, 'A', 'R', 'T'};

    private static final int COPY_BUF = 64 * 1024;
    private static final long MAX_MOOV = 8L * 1024 * 1024;

    /**
     * 将元数据嵌入 m4a 文件（原地替换）
     *
     * @param m4aFile  源m4a文件
     * @param coverJpg 封面JPEG数据，null则不嵌入封面
     * @param lyrics   歌词文本（LRC格式），null则不嵌入歌词
     * @param title    标题，null/空则不嵌入
     * @param artist   歌手，null/空则不嵌入
     * @return true=成功
     */
    public static boolean embed(File m4aFile, byte[] coverJpg, String lyrics,
                                String title, String artist) {
        boolean noCover = coverJpg == null || coverJpg.length == 0;
        boolean noLyric = lyrics == null || lyrics.trim().isEmpty();
        boolean noTitle = title == null || title.trim().isEmpty();
        boolean noArtist = artist == null || artist.trim().isEmpty();
        if (noCover && noLyric && noTitle && noArtist) return true;

        File tempFile = new File(m4aFile.getParent(), m4aFile.getName() + ".meta.tmp");
        try (RandomAccessFile raf = new RandomAccessFile(m4aFile, "r")) {
            long fileLen = raf.length();

            // 1. 扫描顶层 atom，定位 moov / mdat
            long moovOffset = -1, moovSize = 0, mdatOffset = -1;
            long pos = 0;
            while (pos + 8 <= fileLen) {
                raf.seek(pos);
                int size = raf.readInt();
                String type = readType(raf);
                long real = size & 0xFFFFFFFFL;
                if (real == 1) real = raf.readLong(); // 64 位 largesize
                if (real < 8) break;
                if ("moov".equals(type)) {
                    moovOffset = pos;
                    moovSize = real;
                } else if ("mdat".equals(type)) {
                    mdatOffset = pos;
                }
                pos += real;
            }
            if (moovOffset < 0) {
                Log.e(TAG, "未找到moov atom");
                return false;
            }
            if (moovSize > MAX_MOOV) {
                Log.e(TAG, "moov 过大: " + moovSize);
                return false;
            }

            // 2. 只把 moov 读进内存
            byte[] moovBytes = new byte[(int) moovSize];
            raf.seek(moovOffset);
            raf.readFully(moovBytes);

            // 3. 构建新的 udta atom
            byte[] newUdta = buildUdtaAtom(coverJpg, lyrics, title, artist);

            // 4. 将 udta 插入/替换到 moov 中
            int udtaPos = findChildAtom(moovBytes, 8, moovBytes.length, "udta");
            byte[] newMoov;
            if (udtaPos >= 0) {
                int oldUdtaSize = readInt32BE(moovBytes, udtaPos);
                newMoov = splice(moovBytes, udtaPos, udtaPos + oldUdtaSize, newUdta);
            } else {
                newMoov = splice(moovBytes, moovBytes.length, moovBytes.length, newUdta);
            }
            writeInt32BE(newMoov, 0, newMoov.length);

            // 5. moov 在 mdat 前面时才需要修正 chunk offset
            long delta = newMoov.length - moovSize;
            if (mdatOffset >= 0 && moovOffset < mdatOffset && delta != 0) {
                fixChunkOffsets(newMoov, 8, newMoov.length, delta);
            }

            // 6. 流式重构文件：moov 之前原样 → 新 moov → moov 之后原样
            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                copyRange(raf, 0, moovOffset, fos);
                fos.write(newMoov);
                copyRange(raf, moovOffset + moovSize, fileLen, fos);
            }

            if (!m4aFile.delete()) {
                Log.e(TAG, "删除原文件失败");
                tempFile.delete();
                return false;
            }
            if (!tempFile.renameTo(m4aFile)) {
                Log.e(TAG, "重命名临时文件失败");
                return false;
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "嵌入元数据失败: " + e.getMessage());
            tempFile.delete();
            return false;
        }
    }

    // ==================== ISOBMFF atom 构建 ====================

    /** 构建 udta atom，包含 meta > hdlr + ilst */
    private static byte[] buildUdtaAtom(byte[] coverJpg, String lyrics, String title, String artist) {
        return boxAtom("udta", buildMetaAtom(coverJpg, lyrics, title, artist));
    }

    /** 构建 meta atom（full box: 4字节 ver+flags + children） */
    private static byte[] buildMetaAtom(byte[] coverJpg, String lyrics, String title, String artist) {
        byte[] hdlr = buildHdlrAtom();
        byte[] ilst = buildIlstAtom(coverJpg, lyrics, title, artist);

        int totalSize = 8 + 4 + hdlr.length + ilst.length;
        byte[] meta = new byte[totalSize];
        writeInt32BE(meta, 0, totalSize);
        writeType(meta, 4, "meta");
        // version=0, flags=0 (already zero)
        System.arraycopy(hdlr, 0, meta, 12, hdlr.length);
        System.arraycopy(ilst, 0, meta, 12 + hdlr.length, ilst.length);
        return meta;
    }

    /** 构建 hdlr atom（meta 下必需，handler_type = 'mdir'） */
    private static byte[] buildHdlrAtom() {
        // hdlr: header(8) + ver+flags(4) + pre_defined(4) + handler_type(4) + reserved(12) + name(1)
        int size = 8 + 4 + 4 + 4 + 12 + 1;
        byte[] hdlr = new byte[size];
        writeInt32BE(hdlr, 0, size);
        writeType(hdlr, 4, "hdlr");
        writeType(hdlr, 16, "mdir");
        return hdlr;
    }

    /** 构建 ilst atom：covr 封面 / ©lyr 歌词 / ©nam 标题 / ©ART 歌手 */
    private static byte[] buildIlstAtom(byte[] coverJpg, String lyrics, String title, String artist) {
        byte[] covrItem = null, lyrItem = null, namItem = null, artItem = null;

        if (coverJpg != null && coverJpg.length > 0) {
            covrItem = buildTagItem("covr", 0x0000000D, coverJpg); // type 13 = JPEG
        }
        if (lyrics != null && !lyrics.trim().isEmpty()) {
            lyrItem = buildTagItem(TAG_LYR, 0x00000001, lyrics.getBytes(StandardCharsets.UTF_8));
        }
        if (title != null && !title.trim().isEmpty()) {
            namItem = buildTagItem(TAG_NAM, 0x00000001, title.getBytes(StandardCharsets.UTF_8));
        }
        if (artist != null && !artist.trim().isEmpty()) {
            artItem = buildTagItem(TAG_ART, 0x00000001, artist.getBytes(StandardCharsets.UTF_8));
        }
        if (covrItem == null && lyrItem == null && namItem == null && artItem == null) {
            return new byte[8];
        }
        return boxAtom("ilst", covrItem, lyrItem, namItem, artItem);
    }

    /** 构建一个 ilst 标签项：[size][tag][data_atom]（字符串 tag） */
    private static byte[] buildTagItem(String tag, int flags, byte[] payload) {
        return buildTagItem(tag.getBytes(StandardCharsets.ISO_8859_1), flags, payload);
    }

    /** 构建一个 ilst 标签项：[size][tag][data_atom]（4字节 tag） */
    private static byte[] buildTagItem(byte[] tag, int flags, byte[] payload) {
        byte[] dataAtom = buildDataAtom(flags, payload);
        int size = 8 + dataAtom.length;
        byte[] item = new byte[size];
        writeInt32BE(item, 0, size);
        System.arraycopy(tag, 0, item, 4, 4);
        System.arraycopy(dataAtom, 0, item, 8, dataAtom.length);
        return item;
    }

    /** 构建 data atom：[size]['data'][ver+flags(4)][reserved(4)][payload] */
    private static byte[] buildDataAtom(int flags, byte[] payload) {
        int size = 8 + 4 + 4 + payload.length;
        byte[] atom = new byte[size];
        writeInt32BE(atom, 0, size);
        writeType(atom, 4, "data");
        writeInt32BE(atom, 8, flags);
        System.arraycopy(payload, 0, atom, 16, payload.length);
        return atom;
    }

    /** 构建容器 atom：[size][type][children...] */
    private static byte[] boxAtom(String type, byte[]... children) {
        int childrenSize = 0;
        for (byte[] child : children) {
            if (child != null) childrenSize += child.length;
        }
        int size = 8 + childrenSize;
        byte[] atom = new byte[size];
        writeInt32BE(atom, 0, size);
        writeType(atom, 4, type);
        int offset = 8;
        for (byte[] child : children) {
            if (child != null) {
                System.arraycopy(child, 0, atom, offset, child.length);
                offset += child.length;
            }
        }
        return atom;
    }

    // ==================== chunk offset 修正 ====================

    /**
     * 递归修正 moov 内所有 stco/co64 的 offset 值
     * 当 moov 变大导致 mdat 位置后移，chunk offset 需要加上 delta
     */
    private static void fixChunkOffsets(byte[] data, int start, int end, long delta) {
        int pos = start;
        while (pos + 8 <= end) {
            int size = readInt32BE(data, pos);
            String type = readType(data, pos + 4);

            if ("stco".equals(type) && pos + 16 <= end) {
                fixStco(data, pos, delta);
            } else if ("co64".equals(type) && pos + 16 <= end) {
                fixCo64(data, pos, delta);
            } else if (isContainerAtom(type)) {
                int childStart = pos + 8;
                if ("meta".equals(type)) childStart += 4; // full box
                if (size > 8) {
                    fixChunkOffsets(data, childStart, pos + size, delta);
                }
            }

            if (size <= 0) break;
            pos += size;
        }
    }

    /** 修正 stco atom 中的偏移量 */
    private static void fixStco(byte[] data, int pos, long delta) {
        try {
            int entryCount = readInt32BE(data, pos + 12);
            for (int i = 0; i < entryCount; i++) {
                int offsetPos = pos + 16 + i * 4;
                if (offsetPos + 4 > data.length) break;
                long oldOffset = readInt32BE(data, offsetPos) & 0xFFFFFFFFL;
                writeInt32BE(data, offsetPos, (int) (oldOffset + delta));
            }
        } catch (Exception e) {
            Log.w(TAG, "修正stco失败: " + e.getMessage());
        }
    }

    /** 修正 co64 atom 中的偏移量 */
    private static void fixCo64(byte[] data, int pos, long delta) {
        try {
            int entryCount = readInt32BE(data, pos + 12);
            for (int i = 0; i < entryCount; i++) {
                int offsetPos = pos + 16 + i * 8;
                if (offsetPos + 8 > data.length) break;
                long oldOffset = readInt64BE(data, offsetPos);
                writeInt64BE(data, offsetPos, oldOffset + delta);
            }
        } catch (Exception e) {
            Log.w(TAG, "修正co64失败: " + e.getMessage());
        }
    }

    /** 判断是否为容器 atom（包含子 atom） */
    private static boolean isContainerAtom(String type) {
        switch (type) {
            case "moov": case "trak": case "mdia": case "minf":
            case "stbl": case "edts": case "udta": case "meta":
            case "moof": case "traf": case "mvex":
                return true;
            default:
                return false;
        }
    }

    // ==================== atom 查找 ====================

    /** 在指定范围内查找直接子 atom；返回起始位置，-1=未找到 */
    private static int findChildAtom(byte[] data, int start, int end, String targetType) {
        int pos = start;
        while (pos + 8 <= end) {
            int size = readInt32BE(data, pos);
            String type = readType(data, pos + 4);
            if (type.equals(targetType)) return pos;
            if (size <= 0) break;
            pos += size;
        }
        return -1;
    }

    // ==================== 文件流工具 ====================

    private static String readType(RandomAccessFile raf) throws Exception {
        byte[] b = new byte[4];
        raf.readFully(b);
        return new String(b);
    }

    /** 把 [from, to) 流式拷贝到输出（不整体载入内存） */
    private static void copyRange(RandomAccessFile raf, long from, long to, FileOutputStream os)
            throws Exception {
        raf.seek(from);
        byte[] buf = new byte[COPY_BUF];
        long remaining = to - from;
        while (remaining > 0) {
            int n = raf.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n <= 0) break;
            os.write(buf, 0, n);
            remaining -= n;
        }
    }

    // ==================== 字节数组工具 ====================

    /** 替换/插入：将 src 中 [from, to) 替换为 replacement；from==to 时是插入 */
    private static byte[] splice(byte[] src, int from, int to, byte[] replacement) {
        int newLen = src.length - (to - from) + replacement.length;
        byte[] result = new byte[newLen];
        System.arraycopy(src, 0, result, 0, from);
        System.arraycopy(replacement, 0, result, from, replacement.length);
        System.arraycopy(src, to, result, from + replacement.length, src.length - to);
        return result;
    }

    private static int readInt32BE(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24)
                | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
    }

    private static void writeInt32BE(byte[] data, int offset, int value) {
        data[offset] = (byte) (value >> 24);
        data[offset + 1] = (byte) (value >> 16);
        data[offset + 2] = (byte) (value >> 8);
        data[offset + 3] = (byte) value;
    }

    private static long readInt64BE(byte[] data, int offset) {
        return ((long) (data[offset] & 0xFF) << 56)
                | ((long) (data[offset + 1] & 0xFF) << 48)
                | ((long) (data[offset + 2] & 0xFF) << 40)
                | ((long) (data[offset + 3] & 0xFF) << 32)
                | ((long) (data[offset + 4] & 0xFF) << 24)
                | ((long) (data[offset + 5] & 0xFF) << 16)
                | ((long) (data[offset + 6] & 0xFF) << 8)
                | (long) (data[offset + 7] & 0xFF);
    }

    private static void writeInt64BE(byte[] data, int offset, long value) {
        data[offset] = (byte) (value >> 56);
        data[offset + 1] = (byte) (value >> 48);
        data[offset + 2] = (byte) (value >> 40);
        data[offset + 3] = (byte) (value >> 32);
        data[offset + 4] = (byte) (value >> 24);
        data[offset + 5] = (byte) (value >> 16);
        data[offset + 6] = (byte) (value >> 8);
        data[offset + 7] = (byte) value;
    }

    private static String readType(byte[] data, int offset) {
        return new String(data, offset, 4, StandardCharsets.ISO_8859_1);
    }

    private static void writeType(byte[] data, int offset, String type) {
        byte[] bytes = type.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(bytes, 0, data, offset, 4);
    }
}
