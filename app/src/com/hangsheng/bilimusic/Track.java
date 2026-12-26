package com.hangsheng.bilimusic;

/** 一首「歌」——对应 B 站的一个视频分P。 */
public class Track {

    public String bvid = "";
    public long cid;
    /** 分P序号，从 1 开始。 */
    public int page;
    public String title = "";
    public String author = "";
    /** 封面地址（不带协议头）。 */
    public String cover = "";
    public long duration; // 毫秒

    /** 所属收藏夹 id，仅在收藏夹视图里有意义。 */
    public long favId;
    /** 失效标记：收藏夹里的视频被删或转私有时接口会标 attr=9。 */
    public boolean invalid;

    /** 播放所需的音频地址，由 playurl 接口填充。 */
    public String audioUrl = "";
    /** 备用地址，CDN 抽风时换。 */
    public String audioUrlBackup = "";
    /** 音质档位 id。 */
    public int quality;

    public Track() {
    }

    /** 列表副标题：UP主 · 时长 */
    public String subTitle() {
        StringBuilder sb = new StringBuilder();
        if (author != null && author.length() > 0) {
            sb.append(author);
        }
        if (duration > 0) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(fmtDuration(duration));
        }
        return sb.toString();
    }

    /** 用于去重的键：同一个视频的不同分P要算不同的歌。 */
    public String key() {
        return bvid + "#" + cid;
    }

    public static String fmtDuration(long ms) {
        if (ms <= 0) {
            return "--:--";
        }
        long total = ms / 1000L;
        long h = total / 3600L;
        long m = (total % 3600L) / 60L;
        long s = total % 60L;
        StringBuilder sb = new StringBuilder();
        if (h > 0) {
            sb.append(h).append(':');
            if (m < 10) {
                sb.append('0');
            }
        }
        sb.append(m).append(':');
        if (s < 10) {
            sb.append('0');
        }
        sb.append(s);
        return sb.toString();
    }

    @Override
    public String toString() {
        return title + " - " + author;
    }
}
