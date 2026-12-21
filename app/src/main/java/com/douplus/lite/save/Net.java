package com.douplus.lite.save;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;

/**
 * 轻量下载器（零依赖 HttpURLConnection）。
 */
public final class Net {

    private static final int TIMEOUT = 15_000;
    private static final int MAX_REDIRECT = 5;

    private Net() {
    }

    /** 下载到文件（覆盖写），返回是否成功 */
    public static boolean download(String urlStr, File dest) {
        try {
            if (urlStr == null || urlStr.isEmpty()) {
                return false;
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) "
                            + "Chrome/124.0.0.0 Mobile Safari/537.36");
            headers.put("Accept", "image/jpeg,image/png,image/*;q=0.8,*/*;q=0.5");
            return downloadInner(urlStr, dest, headers, 0);
        } catch (Throwable t) {
            com.douplus.lite.util.XLog.e("download failed: " + urlStr, t);
            return false;
        }
    }

    private static boolean downloadInner(String urlStr, File dest,
                                         Map<String, String> headers, int redirect) throws Exception {
        if (redirect > MAX_REDIRECT) {
            return false;
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(TIMEOUT);
        conn.setReadTimeout(TIMEOUT);
        conn.setInstanceFollowRedirects(true);
        for (Map.Entry<String, String> e : headers.entrySet()) {
            conn.setRequestProperty(e.getKey(), e.getValue());
        }
        int code = conn.getResponseCode();
        if (code >= 300 && code < 400) {
            String loc = conn.getHeaderField("Location");
            conn.disconnect();
            if (loc != null) {
                return downloadInner(new URL(new URL(urlStr), loc).toString(),
                        dest, headers, redirect + 1);
            }
            return false;
        }
        if (code != 200) {
            conn.disconnect();
            return false;
        }
        try (InputStream in = conn.getInputStream();
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } finally {
            conn.disconnect();
        }
        return dest.length() > 0;
    }

    /** 从 URL 推断图片扩展名，兜底 jpg */
    public static String imageExt(String url) {
        String ext = extOf(url);
        if (ext == null) {
            return "jpg";
        }
        switch (ext.toLowerCase()) {
            case "png":
            case "gif":
            case "webp":
            case "bmp":
            case "heic":
            case "heif":
            case "jpeg":
                return ext.toLowerCase();
            default:
                return "jpg";
        }
    }

    private static String extOf(String url) {
        if (url == null) {
            return null;
        }
        int cut = Math.max(url.indexOf('?'), url.indexOf('#'));
        String path = cut > 0 ? url.substring(0, cut) : url;
        int dot = path.lastIndexOf('.');
        return (dot >= 0 && dot < path.length() - 1) ? path.substring(dot + 1) : null;
    }
}
