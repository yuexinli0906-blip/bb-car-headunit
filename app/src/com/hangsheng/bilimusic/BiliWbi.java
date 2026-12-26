package com.hangsheng.bilimusic;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * WBI 签名。
 *
 * B 站的 playurl、搜索、space 等接口要求参数带 w_rid 签名，缺了返回 -403。
 * 算法：
 *  1. 从 nav 接口拿 img_key / sub_key（从 wbi_img 的两个 URL 里截文件名）
 *  2. 两个 key 拼接后按固定置换表重排，取前 32 位得到 mixinKey
 *  3. 参数加 wts 时间戳，按 key 字典序排序，值里去掉 !'()*
 *  4. 拼成 query 串（key 和 value 都要百分号编码），MD5(query + mixinKey) 得到 w_rid
 *
 * 置换表和算法取自公开的第三方实现，已在本机实测通过
 * （游客身份请求 playurl 返回 code 0 并成功取到音频流）。
 */
public final class BiliWbi {

    private static final int[] MIXIN_TAB = {
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
            33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40, 61,
            26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36,
            20, 34, 44, 52
    };

    /** WBI key 每天会变，缓存到当天结束即可。 */
    private static String imgKey = "";
    private static String subKey = "";
    private static long keyDay = -1;

    private BiliWbi() {
    }

    /**
     * 刷新 WBI key（按天缓存）。
     *
     * nav 接口未登录时 code 为 -101，但 data.wbi_img 仍然有值，
     * 所以这里不能按 code 判失败。
     */
    public static synchronized void refreshKeys() throws Exception {
        long today = System.currentTimeMillis() / 86400000L;
        if (keyDay == today && imgKey.length() > 0 && subKey.length() > 0) {
            return;
        }
        String body = BiliHttp.apiAnon("/x/web-interface/nav");
        JSONObject root = new JSONObject(body);
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            throw new Exception("nav 无 data");
        }
        JSONObject wbi = data.optJSONObject("wbi_img");
        if (wbi == null) {
            throw new Exception("nav 无 wbi_img");
        }
        String imgUrl = wbi.optString("img_url", "");
        String subUrl = wbi.optString("sub_url", "");
        String ik = fileNameNoExt(imgUrl);
        String sk = fileNameNoExt(subUrl);
        if (ik.length() < 32 || sk.length() < 32) {
            throw new Exception("wbi key 长度异常");
        }
        imgKey = ik;
        subKey = sk;
        keyDay = today;
    }

    /** 取 URL 最后一段的文件名，去掉扩展名。 */
    private static String fileNameNoExt(String url) {
        if (url == null || url.length() == 0) {
            return "";
        }
        int slash = url.lastIndexOf('/');
        String name = slash < 0 ? url : url.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** 由两个 key 生成 32 位 mixinKey。 */
    public static String mixinKey() {
        String orig = imgKey + subKey;
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < MIXIN_TAB.length && sb.length() < 32; i++) {
            int idx = MIXIN_TAB[i];
            if (idx < orig.length()) {
                sb.append(orig.charAt(idx));
            }
        }
        return sb.toString();
    }

    /**
     * 给参数加 wts 与 w_rid，返回可直接拼在路径后的 query 串。
     *
     * @param params 形如 {"bvid": "BV1xx", "cid": "123"}，值用字符串
     */
    public static String sign(JSONObject params) throws Exception {
        refreshKeys();

        JSONObject p = new JSONObject(params.toString());
        p.put("wts", String.valueOf(System.currentTimeMillis() / 1000L));

        List<String> keys = new ArrayList<String>();
        java.util.Iterator<String> it = p.keys();
        while (it.hasNext()) {
            keys.add(it.next());
        }
        Collections.sort(keys);

        StringBuilder q = new StringBuilder();
        for (int i = 0; i < keys.size(); i++) {
            String k = keys.get(i);
            String v = p.optString(k, "");
            // 服务端会先剔除这四个字符再参与签名
            v = v.replace("!", "").replace("'", "")
                    .replace("(", "").replace(")", "").replace("*", "");
            if (q.length() > 0) {
                q.append('&');
            }
            q.append(BiliHttp.enc(k)).append('=').append(BiliHttp.enc(v));
        }

        String mixin = mixinKey();
        String rid = BiliHttp.md5Hex(q.toString() + mixin);
        return q.toString() + "&w_rid=" + rid;
    }
}
