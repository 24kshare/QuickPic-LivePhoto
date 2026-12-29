package io.quickpic.livephoto;

import android.content.Context;
import android.content.res.Resources;
import android.text.format.Formatter;
import android.util.Pair;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Locale;

/**
 * 看图页「详情」对话框的动态照片补充信息。
 *
 * 由 scripts/patch_livephoto.py 注入到 com.alensw.ui.c.df（详情对话框）：
 * 在原有条目列表构建完成后、渲染之前追加几行：
 *   协议 / 时长 / 视频大小 / 封面时间点
 * 只有真正识别为动态照片（isLive）时才追加，普通图片完全不受影响。
 *
 * 时长直接解析内嵌 MP4/MOV 的 moov -> mvhd 盒子，不切文件、不依赖系统解码器。
 */
public final class LivePhotoDetails {

    private static final String[] LABEL_NAMES = {
            "lp_detail_protocol",
            "lp_detail_duration",
            "lp_detail_video_size",
            "lp_detail_cover",
    };
    private static final int[] LABEL_IDS = new int[LABEL_NAMES.length];

    private LivePhotoDetails() {
    }

    /**
     * 供 smali 调用：pairs 是详情对话框的 ArrayList&lt;Pair&lt;Integer, String&gt;&gt;。
     */
    public static void append(Context context, ArrayList pairs, String path) {
        if (context == null || pairs == null || path == null || path.length() == 0) return;
        File file = new File(path);
        if (!file.isFile()) return;

        LivePhotoInfo info;
        try {
            info = LivePhotoDetector.detect(file);
        } catch (Throwable throwable) {
            return;
        }
        if (info == null || !info.isLive()) return;

        add(context, pairs, 0, protocolName(info));

        long durationMs = readDurationMs(file, info.videoOffset, info.videoLength);
        if (durationMs > 0) {
            add(context, pairs, 1, formatDuration(durationMs));
        }
        if (info.videoLength > 0) {
            add(context, pairs, 2, Formatter.formatFileSize(context, info.videoLength));
        }
        if (info.coverTimestampUs >= 0) {
            add(context, pairs, 3, String.format(Locale.US, "%.2f 秒", info.coverTimestampUs / 1000000.0));
        }
    }

    private static void add(Context context, ArrayList pairs, int index, String value) {
        int id = labelId(context, index);
        if (id == 0 || value == null || value.length() == 0) return;
        pairs.add(new Pair<Integer, String>(id, value));
    }

    private static int labelId(Context context, int index) {
        if (LABEL_IDS[index] != 0) return LABEL_IDS[index];
        try {
            Resources resources = context.getResources();
            int id = resources.getIdentifier(LABEL_NAMES[index], "string", context.getPackageName());
            if (id != 0) LABEL_IDS[index] = id;
            return id;
        } catch (Throwable throwable) {
            return 0;
        }
    }

    private static String protocolName(LivePhotoInfo info) {
        String name;
        switch (info.protocol) {
            case GOOGLE_V2:
                name = "Google Motion Photo V2";
                break;
            case GOOGLE_V1:
                name = "Google MicroVideo V1";
                break;
            case OPPO:
                name = "OPPO / 一加 / realme";
                break;
            case MPF:
                name = "MPF 多图（三星等）";
                break;
            case DUAL_FILE:
                name = "同名视频配对";
                break;
            case HUAWEI_HEIF:
                name = "华为 Moving Photo";
                break;
            default:
                name = "未知";
                break;
        }
        if (info.container != null && info.container.length() > 0) {
            name = name + " · " + info.container.toUpperCase(Locale.US);
        }
        if (info.lowConfidence) {
            name = name + "（推测）";
        }
        return name;
    }

    private static String formatDuration(long ms) {
        long tenths = Math.round(ms / 100.0);
        long minutes = tenths / 600;
        long rest = tenths % 600;
        if (minutes > 0) {
            return String.format(Locale.US, "%d:%04.1f", minutes, rest / 10.0);
        }
        return String.format(Locale.US, "%.1f 秒", rest / 10.0);
    }

    // ------------------------------------------------------------ MP4 时长

    /** 从 [offset, offset+length) 的 ISO-BMFF 数据里读 moov/mvhd，返回毫秒；失败返回 -1。 */
    private static long readDurationMs(File file, long offset, long length) {
        if (offset < 0 || length < 8) return -1;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long fileLen = raf.length();
            long end = Math.min(fileLen, offset + length);
            long pos = offset;
            while (pos + 8 <= end) {
                raf.seek(pos);
                long size = readU32(raf);
                String type = readType(raf);
                long header = 8;
                if (size == 1) {
                    if (pos + 16 > end) break;
                    size = raf.readLong();
                    header = 16;
                } else if (size == 0) {
                    size = end - pos;
                }
                if (size < header || pos + size > end) break;
                if ("moov".equals(type)) {
                    return readMoovDuration(raf, pos + header, size - header);
                }
                pos += size;
            }
        } catch (IOException ignored) {
        }
        return -1;
    }

    private static long readMoovDuration(RandomAccessFile raf, long start, long length) throws IOException {
        long end = start + length;
        long pos = start;
        while (pos + 8 <= end) {
            raf.seek(pos);
            long size = readU32(raf);
            String type = readType(raf);
            long header = 8;
            if (size == 1) {
                if (pos + 16 > end) break;
                size = raf.readLong();
                header = 16;
            } else if (size == 0) {
                size = end - pos;
            }
            if (size < header || pos + size > end) break;
            if ("mvhd".equals(type)) {
                return parseMvhd(raf, pos + header, size - header);
            }
            pos += size;
        }
        return -1;
    }

    private static long parseMvhd(RandomAccessFile raf, long start, long length) throws IOException {
        if (length < 20) return -1;
        raf.seek(start);
        int version = raf.readUnsignedByte();
        raf.skipBytes(3); // flags
        long timescale;
        long duration;
        if (version == 1) {
            if (length < 32) return -1;
            raf.skipBytes(16); // creation + modification (64-bit)
            timescale = readU32(raf);
            duration = raf.readLong();
        } else {
            raf.skipBytes(8); // creation + modification (32-bit)
            timescale = readU32(raf);
            duration = readU32(raf);
            if (duration == 0xFFFFFFFFL) return -1;
        }
        if (timescale <= 0 || duration <= 0) return -1;
        return duration * 1000L / timescale;
    }

    private static long readU32(RandomAccessFile raf) throws IOException {
        int a = raf.readUnsignedByte();
        int b = raf.readUnsignedByte();
        int c = raf.readUnsignedByte();
        int d = raf.readUnsignedByte();
        return ((long) a << 24) | ((long) b << 16) | ((long) c << 8) | d;
    }

    private static String readType(RandomAccessFile raf) throws IOException {
        byte[] b = new byte[4];
        raf.readFully(b);
        return new String(b, "US-ASCII");
    }
}
