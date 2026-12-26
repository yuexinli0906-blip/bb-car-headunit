package com.hangsheng.bilimusic;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 封面图片加载器。
 *
 *  - 内存缓存按字节数封顶（6 MB），车机内存紧张，不能无限缓存
 *  - 列表滚动时同一个 ImageView 会被复用，所以用 tag 校验，图片回来时
 *    只有仍是同一首歌才贴上去，避免封面错位
 *  - 加载失败不报错，只留占位底色 —— 行车中弹错误提示比没有封面更糟
 *
 * B 站图床支持在路径后加 @宽w_高h_质量q 缩放，省流量也省解码时间；
 * 不支持时退回本地降采样。
 */
public final class CoverLoader {

    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<String, Bitmap>(6 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getRowBytes() * value.getHeight();
                }
            };

    private static final ExecutorService POOL = Executors.newFixedThreadPool(3);
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private CoverLoader() {
    }

    /** 读取缓存；命中时可直接同步贴图。 */
    public static Bitmap cached(String url, int px) {
        if (url == null || url.length() == 0) {
            return null;
        }
        return CACHE.get(url + "@" + px);
    }

    /**
     * 异步加载封面到 ImageView。
     *
     * @param url 封面地址，为空时清空图片
     * @param px  目标边长（像素）
     */
    public static void load(final ImageView iv, final String url, final int px) {
        if (url == null || url.length() == 0) {
            iv.setTag("");
            iv.setImageDrawable(null);
            return;
        }
        final String key = url + "@" + px;
        iv.setTag(key);

        Bitmap hit = CACHE.get(key);
        if (hit != null) {
            iv.setImageBitmap(hit);
            return;
        }
        iv.setImageDrawable(null);

        POOL.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bmp = null;
                try {
                    bmp = fetch(url, px);
                } catch (Throwable ignored) {
                    // 网络失败：保留占位色，不打扰用户
                }
                final Bitmap result = bmp;
                if (result != null) {
                    CACHE.put(key, result);
                }
                UI.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!key.equals(iv.getTag())) {
                            // 这个 ImageView 已经被复用到别的歌了
                            return;
                        }
                        if (result != null) {
                            iv.setImageBitmap(result);
                        }
                    }
                });
            }
        });
    }

    private static Bitmap fetch(String url, int px) throws Exception {
        byte[] data = BiliHttp.getBytes(scaled(url, px));

        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);

        int sample = 1;
        while (o.outWidth > 0 && o.outWidth / sample > px * 2 && sample < 8) {
            sample *= 2;
        }
        o.inJustDecodeBounds = false;
        o.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(data, 0, data.length, o);
    }

    /**
     * 给图床地址加上缩放后缀。
     *
     * B 站图片地址形如 https://i0.hdslb.com/bfs/archive/xxx.jpg，
     * 支持 xxx.jpg@200w_200h_1c 这样的后缀。
     * 已经带后缀或不是 hdslb 域名时原样返回，靠本地降采样兜底。
     */
    private static String scaled(String url, int px) {
        if (url == null) {
            return "";
        }
        if (url.indexOf("hdslb.com") < 0 || url.indexOf('@') >= 0) {
            return url;
        }
        // 按 2 倍取，给高分屏留余量
        int want = px * 2;
        return url + "@" + want + "w_" + want + "h_1c";
    }
}
