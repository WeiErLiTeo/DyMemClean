package com.douplus.lite.save;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import com.douplus.lite.util.Th;
import com.douplus.lite.util.XLog;
import com.dyclean.searchmid.hook.HostRuntime;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Future;

/**
 * 评论区媒体保存链路（无水印原图 / 实况照片合成 / 实况视频轨）。
 */
public final class MediaSaver {

    private MediaSaver() {
    }

    public static void saveImage(Context ctx, String imageUrl) {
        if (empty(imageUrl)) {
            Th.toast(ctx, "图片地址为空");
            return;
        }
        Th.toast(ctx, "开始下载...");
        final Context app = safeApp(ctx);
        final String url = imageUrl;
        Th.IO.execute(() -> {
            try {
                File tmp = new File(app.getCacheDir(), "_dy_temp_file.img");
                if (!Net.download(url, tmp)) {
                    Th.toast(app, "下载失败");
                    return;
                }
                String fmt = ImgFmt.sniff(tmp);
                if (fmt == null) {
                    fmt = Net.imageExt(url);
                    if ("jpg".equals(fmt)) {
                        fmt = "jpeg";
                    }
                }
                String ext = "jpeg".equals(fmt) ? "jpg" : fmt;
                String mime = "image/" + ("jpg".equals(ext) ? "jpeg" : ext);
                String name = "IMG_DY_" + stamp() + "." + ext;
                boolean ok = insertMediaStore(app, tmp, name, mime,
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_PICTURES);
                tmp.delete();
                if (ok) {
                    HostRuntime.recordMediaSave("已保存评论无水印原图: " + name);
                }
                Th.toast(app, ok ? "保存成功" : "保存失败");
            } catch (Throwable t) {
                XLog.e("saveImage error", t);
                Th.toast(app, "保存失败: " + t.getMessage());
            }
        });
    }

    public static void saveLivePhoto(Context ctx, String imageUrl, String videoUrl) {
        if (empty(imageUrl) || empty(videoUrl)) {
            Th.toast(ctx, "实况数据不完整");
            return;
        }
        Th.toast(ctx, "开始下载...");
        final Context app = safeApp(ctx);
        final String iu = imageUrl;
        final String vu = videoUrl;
        Th.IO.execute(() -> {
            try {
                File img = new File(app.getCacheDir(), "_dy_temp_file.jpg");
                File vid = new File(app.getCacheDir(), "_dy_temp_file.mp4");
                Future<Boolean> f1 = Th.DOWN.submit(() -> Net.download(iu, img));
                Future<Boolean> f2 = Th.DOWN.submit(() -> Net.download(vu, vid));
                boolean okImg = f1.get();
                boolean okVid = f2.get();
                XLog.i("Image download success: " + okImg
                        + ", Video download success: " + okVid);
                if (!okImg || !okVid) {
                    clean(img, vid);
                    Th.toast(app, "下载失败");
                    return;
                }

                String imgFmt = ImgFmt.sniff(img);
                boolean vidMp4 = ImgFmt.isMp4(vid);
                XLog.i("live src sniff: img=" + imgFmt + "(" + img.length() + "B)"
                        + ", vid=" + (vidMp4 ? "mp4" : "not-mp4") + "(" + vid.length() + "B)");
                if (imgFmt == null) {
                    XLog.e("sniff failed, img magic=" + ImgFmt.magicStr(img), null);
                    clean(img, vid);
                    Th.toast(app, "合成失败：图片无法识别");
                    return;
                }
                if (!vidMp4) {
                    XLog.e("video not mp4, magic=" + ImgFmt.magicStr(vid), null);
                    clean(img, vid);
                    Th.toast(app, "合成失败：视频不是MP4");
                    return;
                }

                Th.toast(app, "开始合成实况照片...");
                File conv = new File(app.getCacheDir(), "_dy_temp_conv.jpg");
                File jpegSrc;
                try {
                    jpegSrc = ImgFmt.ensureJpeg(img, conv);
                } catch (Throwable t) {
                    XLog.e("ensureJpeg failed", t);
                    clean(img, vid, conv);
                    Th.toast(app, "合成失败：" + t.getMessage());
                    return;
                }

                File merged = new File(app.getCacheDir(),
                        "DY_LP_" + stamp() + ".jpg");
                boolean mergeOk;
                String mergeErr = null;
                try {
                    MotionPhotoMerger.merge(jpegSrc, vid, merged);
                    mergeOk = merged.isFile() && merged.length() > 0;
                } catch (Throwable t) {
                    XLog.e("motion photo merge failed", t);
                    mergeOk = false;
                    mergeErr = t.getMessage();
                }
                if (!mergeOk) {
                    clean(img, vid, conv, merged);
                    Th.toast(app, mergeErr != null ? "合成失败：" + mergeErr : "合成失败");
                    return;
                }

                String name = "IMG_DY_LP_" + stamp() + ".jpg";
                boolean ok = insertMediaStore(app, merged, name, "image/jpeg",
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_PICTURES);
                clean(img, vid, conv, merged);
                if (ok) {
                    HostRuntime.recordMediaSave("已合成并保存实况照片: " + name);
                }
                Th.toast(app, ok ? "保存成功" : "保存失败");
            } catch (Throwable t) {
                XLog.e("saveLivePhoto error", t);
                Th.toast(app, "保存失败: " + t.getMessage());
            }
        });
    }

    public static void saveVideo(Context ctx, String videoUrl) {
        if (empty(videoUrl)) {
            Th.toast(ctx, "视频地址为空");
            return;
        }
        Th.toast(ctx, "开始下载...");
        final Context app = safeApp(ctx);
        final String url = videoUrl;
        Th.IO.execute(() -> {
            try {
                File tmp = new File(app.getCacheDir(), "_dy_temp_file.mp4");
                if (!Net.download(url, tmp)) {
                    Th.toast(app, "下载失败");
                    return;
                }
                String name = "VID_DY_" + stamp() + ".mp4";
                boolean ok = insertMediaStore(app, tmp, name, "video/mp4",
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        Environment.DIRECTORY_MOVIES);
                tmp.delete();
                if (ok) {
                    HostRuntime.recordMediaSave("已保存评论实况视频轨: " + name);
                }
                Th.toast(app, ok ? "保存成功" : "保存失败");
            } catch (Throwable t) {
                XLog.e("saveVideo error", t);
                Th.toast(app, "保存失败: " + t.getMessage());
            }
        });
    }

    private static boolean insertMediaStore(Context ctx, File src, String displayName,
                                            String mime, Uri collection, String relPath) {
        try {
            ContentValues cv = new ContentValues();
            cv.put("_display_name", displayName);
            cv.put("mime_type", mime);
            cv.put("relative_path", relPath);
            cv.put("is_pending", 1);
            android.content.ContentResolver cr = ctx.getContentResolver();
            Uri uri = cr.insert(collection, cv);
            if (uri == null) {
                return false;
            }
            try (OutputStream os = cr.openOutputStream(uri);
                 FileInputStream fis = new FileInputStream(src)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) > 0) {
                    os.write(buf, 0, n);
                }
            }
            cv.clear();
            cv.put("is_pending", 0);
            cr.update(uri, cv, null, null);
            return true;
        } catch (Throwable t) {
            XLog.e("insertMediaStore failed", t);
            return false;
        }
    }

    private static void clean(File... files) {
        for (File f : files) {
            try {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMddHHmmss", Locale.CHINA).format(new Date());
    }

    private static boolean empty(String s) {
        return s == null || s.isEmpty();
    }

    private static Context safeApp(Context ctx) {
        Context app = ctx.getApplicationContext();
        return app != null ? app : ctx;
    }
}
