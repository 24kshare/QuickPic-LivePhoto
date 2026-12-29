package io.quickpic.livephoto;

/**
 * 一张动态照片的解析结果。不可变，可安全跨线程传递。
 *
 * videoOffset / videoLength 指向原文件内部的字节区间，不复制数据。
 */
public final class LivePhotoInfo {

    public enum Protocol {
        /** Google Motion Photo V2：Camera:MotionPhoto=1 + Container:Directory。Pixel / HyperOS 新机型 */
        GOOGLE_V2,
        /** Google MicroVideo V1：GCamera:MicroVideo=1 + MicroVideoOffset。MIUI / 老 Pixel */
        GOOGLE_V1,
        /** OPPO / 一加 / realme：OpCamera:OLivePhotoVersion + VideoLength */
        OPPO,
        /** 通过 JPEG APP2 的 MPF 索引定位第二张"图"（实为 MP4）。三星等 */
        MPF,
        /** 独立文件配对（jpg + 同名 mp4）。vivo 旧方案 / 部分机型 */
        DUAL_FILE,
        /** 华为 Moving Photo：HEIF 容器，需 ISO-BMFF item 解析（本版本只识别不拆解） */
        HUAWEI_HEIF,
        NONE
    }

    public final Protocol protocol;
    public final long fileSize;
    public final long videoOffset;
    public final long videoLength;
    /** "mp4" / "mov" */
    public final String container;
    /** 封面帧在视频中的时间点，微秒；未知为 -1 */
    public final long coverTimestampUs;
    /** 低置信度：靠尾部扫描或同名文件猜出来的，UI 上建议弱化展示 */
    public final boolean lowConfidence;
    /** 诊断信息，便于日志排查 */
    public final String detail;

    private LivePhotoInfo(Protocol protocol, long fileSize, long videoOffset, long videoLength,
                          String container, long coverTimestampUs, boolean lowConfidence, String detail) {
        this.protocol = protocol;
        this.fileSize = fileSize;
        this.videoOffset = videoOffset;
        this.videoLength = videoLength;
        this.container = container;
        this.coverTimestampUs = coverTimestampUs;
        this.lowConfidence = lowConfidence;
        this.detail = detail;
    }

    static LivePhotoInfo none(long fileSize, String detail) {
        return new LivePhotoInfo(Protocol.NONE, fileSize, -1, 0, null, -1, false, detail);
    }

    static LivePhotoInfo of(Protocol p, long fileSize, long offset, long length, String container,
                            long coverUs, boolean lowConfidence, String detail) {
        return new LivePhotoInfo(p, fileSize, offset, length, container, coverUs, lowConfidence, detail);
    }

    public boolean isLive() {
        return protocol != Protocol.NONE && videoOffset >= 0 && videoLength > 0;
    }

    /** 能否直接取出可播放的视频（华为 HEIF 暂不支持） */
    public boolean isPlayable() {
        return isLive() && protocol != Protocol.HUAWEI_HEIF;
    }

    @Override
    public String toString() {
        if (protocol == Protocol.NONE) return "NONE (" + detail + ")";
        return protocol + " off=" + videoOffset + " len=" + videoLength
                + " " + container + (coverTimestampUs >= 0 ? " cover=" + coverTimestampUs + "us" : "")
                + (lowConfidence ? " [low-confidence]" : "")
                + (detail != null && detail.length() > 0 ? " (" + detail + ")" : "");
    }
}
