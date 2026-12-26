package com.hangsheng.bilimusic;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * B 站 HTTP 客户端。
 *
 * 相对网易云那版的关键差异：
 *  1. B 站靠 Cookie 维持登录态，不是自建加密参数
 *  2. 音频地址在 CDN 域名上，必须带 Referer 否则 403
 *  3. 登录成功后 Cookie 从 Set-Cookie 响应头里取，要自己解析
 */
public final class BiliHttp {

    /** 桌面浏览器 UA。B 站 web 接口按 UA 返回不同的字段集。 */
    public static final String UA_WEB =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/157.0.0.0 Safari/537.36";

    /** passport 登录接口要用移动端 UA，用桌面 UA 会被风控。 */
    public static final String UA_APP =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 14_0_1 like Mac OS X) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Mobile/15E148 BiliApp/6.66.0";

    public static final String HOST = "https://api.bilibili.com";
    public static final String PASSPORT = "https://passport.bilibili.com";
    public static final String REFERER = "https://www.bilibili.com/";

    private static final int CONNECT_TIMEOUT = 12000;
    private static final int READ_TIMEOUT = 30000;
    private static final int READ_TIMEOUT_STREAM = 60000;

    private static boolean tlsReady;

    private BiliHttp() {
    }

    // ------------------------------------------------------------ Cookie

    private static String cookie = "";

    public static void setCookie(String c) {
        cookie = c == null ? "" : c;
    }

    public static String getCookie() {
        return cookie;
    }

    public static boolean isLogged() {
        return cookie.indexOf("SESSDATA=") >= 0;
    }

    /** 从响应头里取出指定 Cookie 的值。 */
    public static String pickCookie(List<String> setCookies, String name) {
        if (setCookies == null) {
            return "";
        }
        String prefix = name + "=";
        for (int i = 0; i < setCookies.size(); i++) {
            String line = setCookies.get(i);
            if (line == null) {
                continue;
            }
            int at = line.indexOf(prefix);
            if (at < 0) {
                continue;
            }
            // 前面必须是分号或行首，避免 SESSDATA 命中 xxxSESSDATA=
            if (at > 0) {
                char before = line.charAt(at - 1);
                if (before != ';' && before != ' ') {
                    continue;
                }
            }
            int start = at + prefix.length();
            int end = line.indexOf(';', start);
            String value = end < 0 ? line.substring(start) : line.substring(start, end);
            if (value.length() > 0) {
                return value;
            }
        }
        return "";
    }

    /**
     * 把 Set-Cookie 响应头合并成一行 Cookie 串。
     *
     * 只保留 B 站接口真正用到的几个，避免把 buvid 等一堆无用项带上。
     */
    public static String mergeCookies(List<String> setCookies) {
        String[] want = {"SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < want.length; i++) {
            String v = pickCookie(setCookies, want[i]);
            if (v.length() > 0) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(want[i]).append('=').append(v);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 请求

    /**
     * 发起 GET 请求，返回响应体文本。
     *
     * @param url     完整地址
     * @param ua      使用哪个 UA
     * @param withCookie 是否带上登录 Cookie
     */
    public static String get(String url, String ua, boolean withCookie) throws Exception {
        HttpURLConnection conn = open(url, ua, withCookie);
        try {
            int code = conn.getResponseCode();
            if (code >= 400) {
                throw new Exception("HTTP " + code);
            }
            return readAll(conn.getInputStream());
        } finally {
            conn.disconnect();
        }
    }

    /** 带登录 Cookie 的 api.bilibili.com 请求。 */
    public static String api(String pathAndQuery) throws Exception {
        return get(HOST + pathAndQuery, UA_WEB, true);
    }

    /** 不带 Cookie 的请求（游客访问 / 登录接口）。 */
    public static String apiAnon(String pathAndQuery) throws Exception {
        return get(HOST + pathAndQuery, UA_WEB, false);
    }

    /**
     * 发起 GET 并返回响应头里的 Set-Cookie（登录轮询要用）。
     */
    public static String getWithCookies(String url, String ua, String[] cookieOut) throws Exception {
        HttpURLConnection conn = open(url, ua, false);
        try {
            int code = conn.getResponseCode();
            if (code >= 400) {
                throw new Exception("HTTP " + code);
            }
            if (cookieOut != null && cookieOut.length > 0) {
                cookieOut[0] = mergeCookies(conn.getHeaderFields().get("Set-Cookie"));
            }
            return readAll(conn.getInputStream());
        } finally {
            conn.disconnect();
        }
    }

    /**
     * 下载二进制数据到文件。
     *
     * @return 实际写入的字节数
     */
    public static long download(String url, java.io.File target, ProgressListener pl)
            throws Exception {
        ensureTls();
        HttpURLConnection conn = null;
        InputStream in = null;
        java.io.OutputStream out = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT_STREAM);
            conn.setRequestProperty("User-Agent", UA_WEB);
            // CDN 节点强制校验 Referer，缺了直接 403
            conn.setRequestProperty("Referer", REFERER);
            conn.setRequestProperty("Origin", "https://www.bilibili.com");

            int code = conn.getResponseCode();
            if (code >= 400) {
                throw new Exception("HTTP " + code);
            }
            long total = conn.getContentLength();
            in = conn.getInputStream();
            out = new java.io.FileOutputStream(target);
            byte[] buf = new byte[16384];
            long done = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                done += n;
                if (pl != null) {
                    pl.onProgress(done, total);
                }
            }
            out.flush();
            return done;
        } finally {
            closeQuietly(in);
            closeQuietly(out);
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 下载到内存（小文件用）。 */
    public static byte[] getBytes(String url) throws Exception {
        ensureTls();
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setRequestProperty("User-Agent", UA_WEB);
            conn.setRequestProperty("Referer", REFERER);
            conn.setRequestProperty("Accept", "image/*,*/*");

            int code = conn.getResponseCode();
            if (code >= 400) {
                throw new Exception("HTTP " + code);
            }
            in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            closeQuietly(in);
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static HttpURLConnection open(String url, String ua, boolean withCookie)
            throws Exception {
        ensureTls();
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT);
        conn.setReadTimeout(READ_TIMEOUT);
        conn.setRequestProperty("User-Agent", ua);
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
        conn.setRequestProperty("Referer", REFERER);
        conn.setRequestProperty("Origin", "https://www.bilibili.com");
        if (withCookie && cookie.length() > 0) {
            conn.setRequestProperty("Cookie", cookie);
        }
        return conn;
    }

    private static String readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------ 工具

    /**
     * 按 RFC 3986 编码。
     *
     * URLEncoder.encode 会把空格编成 '+'，而 B 站 WBI 签名要求编成 %20，
     * 签名和服务端算的不一致就会 -403。
     */
    public static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8")
                    .replace("+", "%20")
                    .replace("*", "%2A")
                    .replace("%7E", "~");
        } catch (Exception e) {
            return s;
        }
    }

    public static String md5Hex(String text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(text.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (int i = 0; i < d.length; i++) {
            int v = d[i] & 0xFF;
            if (v < 16) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    /** 去掉 Cookie 串里的值，用于日志展示。 */
    public static String maskCookie(String c) {
        if (c == null || c.length() == 0) {
            return "(空)";
        }
        int at = c.indexOf("SESSDATA=");
        if (at < 0) {
            return "(无 SESSDATA)";
        }
        int end = c.indexOf(';', at);
        String v = end < 0 ? c.substring(at + 10) : c.substring(at + 10, end);
        String head = v.length() > 6 ? v.substring(0, 6) : v;
        return "SESSDATA=" + head + "…(len " + v.length() + ")";
    }

    // ------------------------------------------------------------ TLS

    /** Android 4.4 默认不启用 TLS 1.2，这里强制打开。 */
    static synchronized void ensureTls() {
        if (tlsReady) {
            return;
        }
        try {
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, null, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(
                    new Tls12SocketFactory(sc.getSocketFactory()));
            tlsReady = true;
        } catch (Throwable t) {
            tlsReady = true;
        }
    }

    private static class Tls12SocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;

        Tls12SocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        private Socket patch(Socket s) {
            if (s instanceof SSLSocket) {
                try {
                    ((SSLSocket) s).setEnabledProtocols(
                            new String[]{"TLSv1.2", "TLSv1.1", "TLSv1"});
                } catch (Throwable ignored) {
                }
            }
            return s;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose)
                throws java.io.IOException {
            return patch(delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws java.io.IOException {
            return patch(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, java.net.InetAddress localHost,
                                   int localPort) throws java.io.IOException {
            return patch(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(java.net.InetAddress host, int port)
                throws java.io.IOException {
            return patch(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(java.net.InetAddress address, int port,
                                   java.net.InetAddress localAddress, int localPort)
                throws java.io.IOException {
            return patch(delegate.createSocket(address, port, localAddress, localPort));
        }
    }

    /** 下载进度回调。 */
    public interface ProgressListener {
        void onProgress(long done, long total);
    }

    /** 读取响应头辅助：某些接口只在特定 header 里给信息。 */
    public static String headerOf(Map<String, List<String>> headers, String name) {
        if (headers == null) {
            return "";
        }
        List<String> v = headers.get(name);
        if (v == null || v.isEmpty()) {
            return "";
        }
        return v.get(0);
    }
}
