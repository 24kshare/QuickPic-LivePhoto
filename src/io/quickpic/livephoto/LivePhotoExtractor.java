package io.quickpic.livephoto;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * 把动态照片尾部的视频区间原样切出来。
 *
 * 只做字节搬运：不改原文件、不转码、不重封装，因此对任何品牌都安全。
 */
public final class LivePhotoExtractor {

    private static final int BUF = 64 * 1024;

    private LivePhotoExtractor() {
    }

    /**
     * @param src  原始动态照片
     * @param info 探测结果
     * @param dst  输出 mp4（调用方负责放在 cache 目录，用完删除）
     * @return 写出的字节数
     */
    public static long extract(File src, LivePhotoInfo info, File dst) throws IOException {
        if (info == null || !info.isPlayable()) {
            throw new IOException("not a playable live photo: " + info);
        }
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }

        byte[] buf = new byte[BUF];
        long remaining = info.videoLength;
        long written = 0;

        try (RandomAccessFile in = new RandomAccessFile(src, "r");
             BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(dst), BUF)) {
            in.seek(info.videoOffset);
            while (remaining > 0) {
                int want = (int) Math.min(BUF, remaining);
                int r = in.read(buf, 0, want);
                if (r < 0) throw new IOException("unexpected EOF at " + in.getFilePointer());
                out.write(buf, 0, r);
                written += r;
                remaining -= r;
            }
        }
        if (written != info.videoLength) {
            // 写坏了就别留给播放器
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            throw new IOException("short extract: " + written + "/" + info.videoLength);
        }
        return written;
    }

    /** 缓存文件名建议：路径 + 大小 + 修改时间，避免同一张图重复切。 */
    public static String cacheKey(File src, LivePhotoInfo info) {
        return Integer.toHexString((src.getAbsolutePath() + ":" + src.length() + ":" + src.lastModified()
                + ":" + info.videoOffset + ":" + info.videoLength).hashCode());
    }
}
