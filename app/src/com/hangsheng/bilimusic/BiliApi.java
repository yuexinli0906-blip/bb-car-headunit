package com.hangsheng.bilimusic;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * B 站接口封装。
 *
 * 只实现「把收藏夹当音乐播放器」所需的最小集合：
 * 扫码登录、账号信息、收藏夹列表、收藏夹内容、视频分P、音频流地址。
 *
 * 接口地址与参数取自开源项目 BBPlayer（MIT）的实现，
 * 并在本机以游客身份实测通过（nav / view / playurl 均返回 code 0）。
 */
public final class BiliApi {

    /** 音质档位：30280=192K，30232=132K，30216=64K。 */
    public static final int Q_192 = 30280;
    public static final int Q_132 = 30232;
    public static final int Q_64 = 30216;

    private BiliApi() {
    }

    // ------------------------------------------------------------ 异常

    /** 业务异常：携带 B 站返回的 code 与 message。 */
    public static class ApiException extends Exception {
        public final int code;

        public ApiException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** 解析响应并检查 code，code != 0 时抛异常。 */
    private static JSONObject data(String body) throws Exception {
        JSONObject root = new JSONObject(body);
        int code = root.optInt("code", -1);
        if (code != 0) {
            throw new ApiException(code, root.optString("message", "接口返回错误"));
        }
        JSONObject d = root.optJSONObject("data");
        return d == null ? new JSONObject() : d;
    }

    // ------------------------------------------------------------ 扫码登录

    /** 二维码登录状态。 */
    public static final int QR_SUCCESS = 0;
    public static final int QR_EXPIRED = 86038;
    public static final int QR_UNCONFIRMED = 86090;
    public static final int QR_SCANNED = 86091;

    /** 生成登录二维码。 */
    public static String[] qrCreate() throws Exception {
        String body = BiliHttp.get(
                BiliHttp.PASSPORT + "/x/passport-login/web/qrcode/generate",
                BiliHttp.UA_APP, false);
        JSONObject d = data(body);
        String url = d.optString("url", "");
        String key = d.optString("qrcode_key", "");
        if (url.length() == 0 || key.length() == 0) {
            throw new Exception("二维码生成失败");
        }
        return new String[]{url, key};
    }

    /**
     * 轮询扫码状态。
     *
     * @param key    qrcode_key
     * @param cookie 输出参数；成功时写入 Cookie 串
     * @return 状态码；0 表示登录成功
     */
    public static int qrPoll(String key, String[] cookie) throws Exception {
        String[] ck = new String[1];
        String body = BiliHttp.getWithCookies(
                BiliHttp.PASSPORT + "/x/passport-login/web/qrcode/poll?qrcode_key=" + key,
                BiliHttp.UA_APP, ck);
        JSONObject root = new JSONObject(body);
        if (root.optInt("code", -1) != 0) {
            throw new Exception(root.optString("message", "轮询失败"));
        }
        JSONObject d = root.optJSONObject("data");
        if (d == null) {
            throw new Exception("轮询无数据");
        }
        int status = d.optInt("code", -1);
        if (status == QR_SUCCESS) {
            if (cookie != null && cookie.length > 0) {
                cookie[0] = ck[0];
            }
        }
        return status;
    }

    // ------------------------------------------------------------ 账号

    /** 账号信息。 */
    public static class Account {
        public long mid;
        public String nickname = "";
        public String avatar = "";
        /** 大会员等级：0 普通，1 月度，2 年度。 */
        public int vipStatus;
        public String vipLabel = "";
        public boolean logged;
    }

    /**
     * 取登录账号信息。
     *
     * nav 接口未登录时 code 为 -101，这里不按 code 判失败而是返回未登录状态，
     * 这样 WBI key 刷新和登录态探测可以共用一次请求。
     */
    public static Account account() throws Exception {
        String body = BiliHttp.api("/x/web-interface/nav");
        JSONObject root = new JSONObject(body);
        Account a = new Account();
        JSONObject d = root.optJSONObject("data");
        if (d == null) {
            return a;
        }
        a.logged = d.optBoolean("isLogin", false);
        if (!a.logged) {
            return a;
        }
        a.mid = d.optLong("mid", 0);
        a.nickname = d.optString("uname", "");
        a.avatar = fixUrl(d.optString("face", ""));
        JSONObject vip = d.optJSONObject("vip");
        if (vip != null) {
            a.vipStatus = vip.optInt("status", 0);
            JSONObject label = vip.optJSONObject("label");
            if (label != null) {
                a.vipLabel = label.optString("text", "");
            }
        }
        return a;
    }

    /** B 站部分接口返回的地址不带协议头，补上 https。 */
    public static String fixUrl(String u) {
        if (u == null || u.length() == 0) {
            return "";
        }
        if (u.startsWith("//")) {
            return "https:" + u;
        }
        return u;
    }

    // ------------------------------------------------------------ 收藏夹

    /** 收藏夹。 */
    public static class FavFolder {
        public long id;
        public String title = "";
        public int count;
        public String cover = "";
    }

    /** 取自己创建的收藏夹列表。 */
    public static List<FavFolder> favFolders(long mid) throws Exception {
        String body = BiliHttp.api("/x/v3/fav/folder/created/list-all?up_mid=" + mid);
        JSONObject d = data(body);
        JSONArray arr = d.optJSONArray("list");
        List<FavFolder> out = new ArrayList<FavFolder>();
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            FavFolder f = new FavFolder();
            f.id = o.optLong("id", 0);
            f.title = o.optString("title", "");
            f.count = o.optInt("media_count", 0);
            f.cover = fixUrl(o.optString("cover", ""));
            if (f.id > 0) {
                out.add(f);
            }
        }
        return out;
    }

    /**
     * 取收藏夹里的视频。
     *
     * 接口返回的 medias 里可能有已失效稿件（attr 含 9），保留但打标记，
     * 播放时给出明确提示而不是静默失败。
     */
    public static List<Track> favContents(long favId, int pn) throws Exception {
        String body = BiliHttp.api("/x/v3/fav/resource/list?media_id=" + favId
                + "&pn=" + pn + "&ps=40&order=mtime&type=0");
        JSONObject d = data(body);
        JSONArray arr = d.optJSONArray("medias");
        List<Track> out = new ArrayList<Track>();
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String bvid = o.optString("bvid", "");
            if (bvid.length() == 0) {
                continue;
            }
            Track t = new Track();
            t.bvid = bvid;
            // 注意：这里 medias[].id 是 avid（稿件号），不是 cid。
            // 真正的 cid 要调 pagelist 或 view 才有，所以这里不赋值，
            // 由 pages() 负责补齐 —— 直接拿 avid 当 cid 请求 playurl 会失败。
            t.favId = favId;
            t.title = o.optString("title", "");
            JSONObject upper = o.optJSONObject("upper");
            t.author = upper != null ? upper.optString("name", "") : "";
            t.cover = fixUrl(o.optString("cover", ""));
            t.duration = o.optLong("duration", 0) * 1000L;
            t.invalid = (o.optInt("attr", 0) & 9) != 0;
            out.add(t);
        }
        return out;
    }

    // ------------------------------------------------------------ 视频

    /**
     * 取视频的分P列表。
     *
     * 收藏夹接口只给 bvid 和首 P 的 cid，长视频有多 P 时要把每个分P当一首独立
     * 的歌列出来 —— 这是把「视频」当「歌」的关键处理。
     */
    public static List<Track> pages(Track base) throws Exception {
        String body = BiliHttp.api("/x/player/pagelist?bvid=" + base.bvid);
        JSONObject root = new JSONObject(body);
        int code = root.optInt("code", -1);
        if (code != 0) {
            throw new ApiException(code, root.optString("message", "取分P失败"));
        }
        // pagelist 的 data 直接就是数组，不是 {data:{...}} —— 按对象取会得到 null
        JSONArray arr = root.optJSONArray("data");
        List<Track> out = new ArrayList<Track>();
        if (arr == null || arr.length() == 0) {
            // 没有分P信息：退到 view 接口取首 P 的 cid
            long cid = cidFromView(base.bvid);
            if (cid > 0) {
                base.cid = cid;
                base.page = 1;
                out.add(base);
            }
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            Track t = new Track();
            t.bvid = base.bvid;
            t.cid = o.optLong("cid", 0);
            t.page = o.optInt("page", i + 1);
            t.author = base.author;
            t.cover = base.cover;
            t.favId = base.favId;
            t.invalid = base.invalid;
            String part = o.optString("part", "");
            // 多 P 时标题带上分P名，便于区分
            if (arr.length() > 1 && part.length() > 0) {
                t.title = base.title + " · " + part;
            } else {
                t.title = base.title;
            }
            t.duration = o.optLong("duration", 0) * 1000L;
            if (t.cid > 0) {
                out.add(t);
            }
        }
        return out;
    }

    /** 从 view 接口取首 P 的 cid（pagelist 不可用时的兜底）。 */
    private static long cidFromView(String bvid) throws Exception {
        String body = BiliHttp.api("/x/web-interface/view?bvid=" + bvid);
        JSONObject d = data(body);
        return d.optLong("cid", 0);
    }

    /** 音频流地址。 */
    public static class Stream {
        public String url = "";
        public String backup = "";
        public int quality;
        /** 码率（bps），用于界面展示。 */
        public long bandwidth;
        public String codecs = "";
    }

    /**
     * 取音频流地址。
     *
     * 关键点：
     *  - 必须走 WBI 签名，缺 w_rid 会 -403
     *  - fnval=4048 才会返回 dash（纯音频流），否则返回带视频的 durl
     *  - 拿到的是 fMP4，需要经 M4sToAac 转换才能在 Android 4.4 播放
     *
     * @param quality 期望音质；接口没返回该档位时自动降档
     */
    public static Stream audioStream(String bvid, long cid, int quality) throws Exception {
        JSONObject p = new JSONObject();
        p.put("bvid", bvid);
        p.put("cid", String.valueOf(cid));
        p.put("fnval", "4048");
        p.put("fnver", "0");
        p.put("fourk", "1");
        p.put("qlt", String.valueOf(quality));
        p.put("voice_balance", "1");

        String query = BiliWbi.sign(p);
        String body = BiliHttp.get(BiliHttp.HOST + "/x/player/wbi/playurl?" + query,
                BiliHttp.UA_WEB, true);
        JSONObject d = data(body);

        JSONObject dash = d.optJSONObject("dash");
        if (dash == null) {
            throw new Exception("接口未返回 dash 音频流");
        }

        // 优先 Hi-Res / 杜比（大会员才有），否则按请求档位，退而求其次取最高
        JSONObject flac = dash.optJSONObject("flac");
        if (flac != null) {
            JSONObject fa = flac.optJSONObject("audio");
            if (fa != null && fa.optString("baseUrl", "").length() > 0) {
                Stream s = new Stream();
                s.url = fa.optString("baseUrl", "");
                s.backup = firstBackup(fa);
                s.quality = fa.optInt("id", 0);
                s.bandwidth = fa.optLong("bandwidth", 0);
                s.codecs = fa.optString("codecs", "");
                return s;
            }
        }

        JSONArray audio = dash.optJSONArray("audio");
        if (audio == null || audio.length() == 0) {
            throw new Exception("接口未返回音频流");
        }

        JSONObject best = null;
        JSONObject fallback = null;
        long bestBw = -1;
        for (int i = 0; i < audio.length(); i++) {
            JSONObject a = audio.optJSONObject(i);
            if (a == null) {
                continue;
            }
            int id = a.optInt("id", 0);
            long bw = a.optLong("bandwidth", 0);
            if (id == quality) {
                best = a;
                bestBw = bw;
                break;
            }
            if (bw > bestBw) {
                bestBw = bw;
                fallback = a;
            }
        }
        if (best == null) {
            best = fallback;
        }
        if (best == null) {
            throw new Exception("未找到可用音频流");
        }

        Stream s = new Stream();
        s.url = best.optString("baseUrl", "");
        s.backup = firstBackup(best);
        s.quality = best.optInt("id", 0);
        s.bandwidth = best.optLong("bandwidth", 0);
        s.codecs = best.optString("codecs", "");
        if (s.url.length() == 0) {
            throw new Exception("音频流地址为空");
        }
        return s;
    }

    private static String firstBackup(JSONObject a) {
        JSONArray b = a.optJSONArray("backupUrl");
        if (b == null) {
            b = a.optJSONArray("backup_url");
        }
        if (b != null && b.length() > 0) {
            return b.optString(0, "");
        }
        return "";
    }

    /** 音质档位的显示名。 */
    public static String qualityLabel(int q) {
        if (q >= 30280) {
            return "192K";
        }
        if (q >= 30232) {
            return "132K";
        }
        if (q >= 30216) {
            return "64K";
        }
        if (q == 0) {
            return "Hi-Res";
        }
        return q + "K";
    }
}
