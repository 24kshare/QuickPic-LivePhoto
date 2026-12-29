package io.quickpic.livephoto;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 动态照片识别器：只读文件头，不复制数据，纯 Java，无 Android 依赖。
 *
 * 协议规则对齐 live-photo-box 的 Native 探测层（GPL-3.0 项目的协议事实，非代码复制）：
 *   - Google Motion Photo V2  : Camera:MotionPhoto=1 + Container:Directory[Item:Semantic=MotionPhoto]
 *   - Google MicroVideo V1    : GCamera:MicroVideo=1 + GCamera:MicroVideoOffset
 *   - OPPO / 一加 / realme    : OpCamera:OLivePhotoVersion + OpCamera:VideoLength
 *   - MPF（三星等）           : JPEG APP2 "MPF\0" 索引里的第二幅"图"
 *   - 双文件（vivo 旧方案）   : 同名 jpg + mp4
 *   - 华为 Moving Photo       : HEIF，仅识别
 *
 * 用法：
 *   LivePhotoInfo info = LivePhotoDetector.detect(file);
 *   if (info.isPlayable()) LivePhotoExtractor.extract(file, info, outMp4);
 */
public final class LivePhotoDetector {

    // XMP 命名空间（https 变体也接受）
    private static final String NS_CAMERA    = "http://ns.google.com/photos/1.0/camera/";
    private static final String NS_CONTAINER = "http://ns.google.com/photos/1.0/container/";
    private static final String NS_ITEM      = "http://ns.google.com/photos/1.0/container/item/";
    private static final String NS_OPPO      = "http://ns.oplus.com/photos/1.0/camera/";
    private static final String NS_VIVO      = "http://ns.vivo.com/photos/1.0/camera/";
    private static final String NS_XIAOMI    = "http://ns.xiaomi.com/photos/1.0/camera/";

    private static final String XMP_SIG = "http://ns.adobe.com/xap/1.0/";

    private static final int HEAD_LIMIT = 256 * 1024;    // XMP 在 APP1 里，256KB 足够；可按需调小
    private static final int TAIL_LIMIT = 4 * 1024 * 1024;  // 尾部兜底扫描窗口（动图视频常见 1–3MB）

    private static final Pattern TAG = Pattern.compile("<([A-Za-z_][\\w.:\\-]*)((?:[^>\"']|\"[^\"]*\"|'[^']*')*?)/?>");
    private static final Pattern ATTR = Pattern.compile("([A-Za-z_][\\w.:\\-]*)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern XMLNS = Pattern.compile("xmlns:([A-Za-z_][\\w.\\-]*)\\s*=\\s*\"([^\"]+)\"");

    private LivePhotoDetector() {
    }

    public static LivePhotoInfo detect(File file) {
        return detect(file, HEAD_LIMIT, false);
    }

    /** 允许"同名 jpg + mp4"配对（vivo 旧方案等）。默认关闭，避免把普通图+视频误判成动图。 */
    public static LivePhotoInfo detectWithPairing(File file) {
        return detect(file, HEAD_LIMIT, true);
    }

    /**
     * @param headLimit 只读文件头多少字节。网格里批量预判可传 64KB 降低 IO。
     */
    public static LivePhotoInfo detect(File file, int headLimit) {
        return detect(file, headLimit, false);
    }

    public static LivePhotoInfo detect(File file, int headLimit, boolean allowPairing) {
        if (file == null || !file.isFile()) return LivePhotoInfo.none(0, "not a file");
        long size = file.length();
        if (size < 100) return LivePhotoInfo.none(size, "too small");

        byte[] head;
        try {
            head = readHead(file, Math.max(4096, headLimit));
        } catch (IOException e) {
            return LivePhotoInfo.none(size, "io: " + e.getMessage());
        }

        boolean jpeg = head.length >= 2 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8;

        if (!jpeg) {
            // HEIF / HEIC：华为 Moving Photo 走这条，本版本只标记不拆解
            if (isIsoBmff(head) && indexOf(head, "MovingPhoto".getBytes(StandardCharsets.US_ASCII)) >= 0) {
                return LivePhotoInfo.of(LivePhotoInfo.Protocol.HUAWEI_HEIF, size, -1, 0, "heic",
                        -1, false, "HEIF Moving Photo, 需 ISO-BMFF item 解析");
            }
            return LivePhotoInfo.none(size, "not jpeg/heif");
        }

        JpegSegments seg = parseSegments(head);
        if (seg.xmp == null) {
            if (seg.mpf != null) {
                LivePhotoInfo mpf = tryMpf(file, size, seg);
                if (mpf != null) return mpf;
            }
            // 没有 XMP：可能是双文件方案，或根本不是
            File pair = allowPairing ? siblingVideo(file) : null;
            if (pair != null && pair.length() > 0) {
                return LivePhotoInfo.of(LivePhotoInfo.Protocol.DUAL_FILE, size, -1, pair.length(), "mp4",
                        -1, true, "同名视频: " + pair.getName());
            }
            return LivePhotoInfo.none(size, "no XMP");
        }

        Xmp xmp = Xmp.parse(seg.xmp);

        long motion = xmp.i64(NS_CAMERA, "MotionPhoto");
        long micro = xmp.i64(NS_CAMERA, "MicroVideo");
        long microOffset = xmp.i64(NS_CAMERA, "MicroVideoOffset");
        long coverUs = xmp.i64(NS_CAMERA, "MotionPhotoPresentationTimestampUs");
        if (coverUs < 0) coverUs = xmp.i64(NS_CAMERA, "MicroVideoPresentationTimestampUs");

        long oppoVer = xmp.i64(NS_OPPO, "OLivePhotoVersion");
        long oppoVideoLen = xmp.i64(NS_OPPO, "VideoLength");

        Xmp.Item motionItem = xmp.lastItem("MotionPhoto");

        // 1) OPPO 系：MotionPhoto item 尾部 = 视频 + 厂商私有记录，VideoLength 才是纯视频长度
        if (oppoVer > 0 && oppoVideoLen > 0 && motionItem != null && motionItem.length > 0
                && motionItem.length < size) {
            long start = size - motionItem.length;
            if (oppoVideoLen <= motionItem.length && isIsoBmffAt(file, start, 12)) {
                return LivePhotoInfo.of(LivePhotoInfo.Protocol.OPPO, size, start, oppoVideoLen, "mp4",
                        coverUs, false, "OLivePhotoVersion=" + oppoVer);
            }
        }

        // 2) Google V2：最后一个 item 是 MotionPhoto，视频紧贴文件尾部
        if (motion == 1 && motionItem != null && motionItem.length > 0 && motionItem.length < size) {
            long start = size - motionItem.length;
            if (isIsoBmffAt(file, start, 12)) {
                String c = "video/quicktime".equals(motionItem.mime) ? "mov" : "mp4";
                return LivePhotoInfo.of(LivePhotoInfo.Protocol.GOOGLE_V2, size, start, motionItem.length, c,
                        coverUs, false, "Container:Directory");
            }
        }

        // 3) Google V1 / 小米：MicroVideoOffset 就是从文件尾部往回的字节数
        if (micro == 1 && microOffset > 0 && microOffset < size) {
            long start = size - microOffset;
            if (isIsoBmffAt(file, start, 12)) {
                return LivePhotoInfo.of(LivePhotoInfo.Protocol.GOOGLE_V1, size, start, microOffset, "mp4",
                        coverUs, false, "MicroVideoOffset");
            }
        }

        // 4) MPF（三星等）：索引里第二幅图实际是 MP4
        if (seg.mpf != null) {
            LivePhotoInfo mpf = tryMpf(file, size, seg);
            if (mpf != null) return mpf;
        }

        // 5) 有动态标记但长度字段异常：尾部扫描兜底
        if (motion == 1 || micro == 1 || oppoVer > 0) {
            long[] r = scanTailForIsoBmff(file, size);
            if (r != null) {
                return LivePhotoInfo.of(motion == 1 ? LivePhotoInfo.Protocol.GOOGLE_V2
                                : micro == 1 ? LivePhotoInfo.Protocol.GOOGLE_V1
                                : LivePhotoInfo.Protocol.OPPO,
                        size, r[0], r[1], "mp4", coverUs, true, "tail scan");
            }
        }

        // 6) 双文件兜底
        File pair = allowPairing ? siblingVideo(file) : null;
        if (pair != null && pair.length() > 0 && (xmp.i64(NS_VIVO, "VMotionPhotoVersion") > 0)) {
            return LivePhotoInfo.of(LivePhotoInfo.Protocol.DUAL_FILE, size, -1, pair.length(), "mp4",
                    -1, true, "vivo 双文件: " + pair.getName());
        }

        return LivePhotoInfo.none(size, "XMP without motion markers");
    }

    // ---------------------------------------------------------------- JPEG 段

    static final class JpegSegments {
        String xmp;
        byte[] mpf;
        int mpfTiffOffset;   // MPF 载荷内 TIFF 头相对 payload 的偏移（固定 4）
        long mpfTiffAbs;     // TIFF 头在文件中的绝对偏移，MPEntry 的 offset 以此为基准
    }

    static JpegSegments parseSegments(byte[] b) {
        JpegSegments out = new JpegSegments();
        int pos = 2;
        int n = b.length;
        while (pos + 4 <= n) {
            if ((b[pos] & 0xFF) != 0xFF) { pos++; continue; }
            int marker = b[pos + 1] & 0xFF;
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) { pos += 2; continue; }
            if (marker == 0xD9 || marker == 0xDA) break;                 // EOI / SOS 之后不再有元数据
            int len = ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
            if (len < 2 || pos + 2 + len > n) break;
            int payload = pos + 4;
            int payloadLen = len - 2;

            if (marker == 0xE1 && out.xmp == null && startsWith(b, payload, XMP_SIG)) {
                int xmlStart = payload + XMP_SIG.length() + 1;   // 跳过结尾 NUL
                out.xmp = new String(b, xmlStart, Math.max(0, pos + 2 + len - xmlStart),
                        StandardCharsets.UTF_8);
            } else if (marker == 0xE2 && out.mpf == null && startsWith(b, payload, "MPF\0")) {
                out.mpf = new byte[payloadLen];
                System.arraycopy(b, payload, out.mpf, 0, payloadLen);
                out.mpfTiffOffset = 4;
                out.mpfTiffAbs = payload + 4L;
            }
            pos += 2 + len;
        }
        return out;
    }

    // ---------------------------------------------------------------- MPF

    private static LivePhotoInfo tryMpf(File file, long size, JpegSegments seg) {
        byte[] p = seg.mpf;
        int tiff = seg.mpfTiffOffset;
        if (p == null || p.length < tiff + 8) return null;
        boolean little;
        if (p[tiff] == 'I' && p[tiff + 1] == 'I') little = true;
        else if (p[tiff] == 'M' && p[tiff + 1] == 'M') little = false;
        else return null;

        long ifd0 = u32(p, tiff + 4, little);
        if (ifd0 <= 0 || ifd0 + 2 > p.length - tiff) return null;
        int ifd = (int) (tiff + ifd0);
        int count = u16(p, ifd, little);
        long mpEntryOffset = -1;
        long mpEntryCount = 0;

        for (int i = 0; i < count; i++) {
            int e = ifd + 2 + i * 12;
            if (e + 12 > p.length) return null;
            int tag = u16(p, e, little);
            long cnt = u32(p, e + 4, little);
            long val = u32(p, e + 8, little);
            if (tag == 0xB002) {          // MPEntry
                mpEntryOffset = val;
                mpEntryCount = cnt;
            }
        }
        if (mpEntryOffset < 0 || mpEntryCount < 32) return null;

        int base = (int) (tiff + mpEntryOffset);
        int images = (int) (mpEntryCount / 16);
        for (int i = 1; i < images; i++) {           // 第 0 幅是主图
            int e = base + i * 16;
            if (e + 12 > p.length) break;
            long len = u32(p, e + 4, little);
            long off = u32(p, e + 8, little);
            if (len <= 0 || len > size) continue;
            long[] candidates = {seg.mpfTiffAbs + off, off};   // 规范：相对 TIFF 头；部分实现：相对文件头
            for (long abs : candidates) {
                if (abs <= 0 || abs + len > size) continue;
                if (isIsoBmffAt(file, abs, 12)) {
                    return LivePhotoInfo.of(LivePhotoInfo.Protocol.MPF, size, abs, len, "mp4",
                            -1, false, "MPF image #" + i);
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 兜底

    /** 在文件尾部窗口里找一段"从某处开始、正好铺到文件末尾"的 ISO-BMFF。 */
    private static long[] scanTailForIsoBmff(File file, long size) {
        int window = (int) Math.min(TAIL_LIMIT, size);
        long base = size - window;
        byte[] tail = new byte[window];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(base);
            raf.readFully(tail);
        } catch (IOException e) {
            return null;
        }
        for (int i = 0; i + 16 < window; i++) {
            if (tail[i + 4] != 'f' || tail[i + 5] != 't' || tail[i + 6] != 'y' || tail[i + 7] != 'p') continue;
            long boxSize = ((long) (tail[i] & 0xFF) << 24) | ((tail[i + 1] & 0xFF) << 16)
                    | ((tail[i + 2] & 0xFF) << 8) | (tail[i + 3] & 0xFF);
            if (boxSize < 8) continue;
            long end = i + boxSize;
            if (end == window || (end + 8 <= window && isBoxType(tail, (int) end))) {
                return new long[]{base + i, window - i};
            }
        }
        return null;
    }

    private static boolean isBoxType(byte[] b, int pos) {
        if (pos + 8 > b.length) return false;
        String t = new String(b, pos + 4, 4, StandardCharsets.US_ASCII);
        return "moov".equals(t) || "mdat".equals(t) || "free".equals(t) || "wide".equals(t) || "ftyp".equals(t);
    }

    private static boolean isIsoBmffAt(File file, long offset, int probe) {
        if (offset < 0) return false;
        byte[] b = new byte[probe];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(offset);
            raf.readFully(b);
        } catch (IOException e) {
            return false;
        }
        if (b.length < 12) return false;
        long boxSize = ((long) (b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
        if (boxSize < 8) return false;
        String type = new String(b, 4, 4, StandardCharsets.US_ASCII);
        return "ftyp".equals(type) || "moov".equals(type) || "mdat".equals(type) || "wide".equals(type);
    }

    private static File siblingVideo(File jpeg) {
        String name = jpeg.getName();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        File dir = jpeg.getParentFile();
        if (dir == null) return null;
        String[] exts = {".mp4", ".MP4", ".mov", ".MOV"};
        for (String ext : exts) {
            File f = new File(dir, stem + ext);
            if (f.isFile() && !f.equals(jpeg)) return f;
        }
        return null;
    }

    // ---------------------------------------------------------------- XMP

    static final class Xmp {
        private final Map<String, String> values = new HashMap<>();   // "uri|local" -> value
        private final List<Item> items = new ArrayList<>();

        static final class Item {
            String semantic = "";
            String mime = "";
            long length = -1;
        }

        static Xmp parse(String xml) {
            Xmp x = new Xmp();
            Map<String, String> ns = new HashMap<>();
            Matcher nm = XMLNS.matcher(xml);
            while (nm.find()) {
                String prefix = nm.group(1);
                if (!ns.containsKey(prefix)) ns.put(prefix, canon(nm.group(2)));
            }

            Matcher tm = TAG.matcher(xml);
            while (tm.find()) {
                String tag = tm.group(1);
                String attrs = tm.group(2);
                String tagUri = resolve(ns, prefixOf(tag));
                String tagLocal = localOf(tag);

                Item item = null;
                // Google 写的是 <Container:Item Item:Mime=.../>，元素名与属性命名空间不同，按 local name 收
                if ("Item".equals(tagLocal)) {
                    item = new Item();
                }

                Matcher am = ATTR.matcher(attrs);
                while (am.find()) {
                    String name = am.group(1);
                    String value = am.group(2);
                    if ("xmlns".equals(name) || name.startsWith("xmlns:")) continue;
                    String uri = resolve(ns, prefixOf(name));
                    String local = localOf(name);
                    if (uri == null) continue;
                    String key = uri + "|" + local;
                    if (!x.values.containsKey(key)) x.values.put(key, value);
                    if (item != null) {
                        if (NS_ITEM.equals(uri)) {
                            if ("Semantic".equals(local)) item.semantic = value;
                            else if ("Mime".equals(local)) item.mime = value;
                            else if ("Length".equals(local)) item.length = parseLong(value);
                        }
                    }
                }
                if (item != null) x.items.add(item);
            }
            return x;
        }

        long i64(String uri, String local) {
            String v = values.get(uri + "|" + local);
            return v == null ? -1 : parseLong(v);
        }

        Item lastItem(String semantic) {
            for (int i = items.size() - 1; i >= 0; i--) {
                if (semantic.equals(items.get(i).semantic)) return items.get(i);
            }
            return null;
        }

        private static String canon(String uri) {
            return uri.startsWith("https://") ? "http://" + uri.substring(8) : uri;
        }

        private static String resolve(Map<String, String> ns, String prefix) {
            if (prefix == null) return null;
            return ns.get(prefix);
        }

        private static String prefixOf(String qname) {
            int i = qname.indexOf(':');
            return i > 0 ? qname.substring(0, i) : null;
        }

        private static String localOf(String qname) {
            int i = qname.indexOf(':');
            return i > 0 ? qname.substring(i + 1) : qname;
        }
    }

    // ---------------------------------------------------------------- 工具

    private static long parseLong(String s) {
        if (s == null) return -1;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean startsWith(byte[] b, int pos, String ascii) {
        byte[] s = ascii.getBytes(StandardCharsets.US_ASCII);
        if (pos + s.length > b.length) return false;
        for (int i = 0; i < s.length; i++) if (b[pos + i] != s[i]) return false;
        return true;
    }

    private static int indexOf(byte[] b, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= b.length; i++) {
            for (int j = 0; j < needle.length; j++) if (b[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static boolean isIsoBmff(byte[] b) {
        return b.length > 12 && "ftyp".equals(new String(b, 4, 4, StandardCharsets.US_ASCII).toLowerCase(Locale.US));
    }

    private static int u16(byte[] b, int pos, boolean little) {
        int a = b[pos] & 0xFF, c = b[pos + 1] & 0xFF;
        return little ? (c << 8) | a : (a << 8) | c;
    }

    private static long u32(byte[] b, int pos, boolean little) {
        long a = b[pos] & 0xFFL, c = b[pos + 1] & 0xFFL, d = b[pos + 2] & 0xFFL, e = b[pos + 3] & 0xFFL;
        return little ? (e << 24) | (d << 16) | (c << 8) | a : (a << 24) | (c << 16) | (d << 8) | e;
    }

    private static byte[] readHead(File f, int limit) throws IOException {
        long n = Math.min(f.length(), limit);
        byte[] buf = new byte[(int) n];
        try (FileInputStream in = new FileInputStream(f)) {
            int read = 0;
            while (read < buf.length) {
                int r = in.read(buf, read, buf.length - read);
                if (r < 0) break;
                read += r;
            }
            if (read < buf.length) {
                byte[] t = new byte[read];
                System.arraycopy(buf, 0, t, 0, read);
                return t;
            }
        }
        return buf;
    }
}
