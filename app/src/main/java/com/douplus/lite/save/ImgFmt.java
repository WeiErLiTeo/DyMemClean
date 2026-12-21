package com.douplus.lite.save;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import com.douplus.lite.util.XLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 图片格式嗅探与统一转 JPEG。
 */
public final class ImgFmt {

    /** 转码最长边上限（防 OOM） */
    private static final int MAX_EDGE = 4096;

    private ImgFmt() {
    }

    /** 按魔数嗅探图片真实格式：jpeg/png/webp/gif/bmp/heic；未知返回 null */
    public static String sniff(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] h = new byte[16];
            int n = in.read(h);
            if (n < 4) {
                return null;
            }
            return sniff(h, n);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String sniff(byte[] h, int n) {
        if ((h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8) {
            return "jpeg";
        }
        if ((h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') {
            return "png";
        }
        if (h[0] == 'G' && h[1] == 'I' && h[2] == 'F') {
            return "gif";
        }
        if (h[0] == 'B' && h[1] == 'M') {
            return "bmp";
        }
        if (h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                && n >= 12 && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') {
            return "webp";
        }
        if (n >= 12 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p'
                && ((h[8] == 'h' && h[9] == 'e' && h[10] == 'i' && h[11] == 'c')
                || (h[8] == 'm' && h[9] == 'i' && h[10] == 'f' && h[11] == '1'))) {
            return "heic";
        }
        return null;
    }

    /** 是否 MP4（第 4~8 字节为 "ftyp"，ISO BMFF 标准 box 头） */
    public static boolean isMp4(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] h = new byte[12];
            int n = in.read(h);
            return n >= 8 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p';
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 任意图片 → JPEG。已是 JPEG 原样返回（不重编码，零画质损失）。
     */
    public static File ensureJpeg(File src, File dstJpeg) throws IOException {
        String fmt = sniff(src);
        if ("jpeg".equals(fmt)) {
            return src;
        }
        if (fmt == null) {
            throw new IOException("图片无法识别，开头=" + magicStr(src));
        }

        BitmapFactory.Options probe = new BitmapFactory.Options();
        probe.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(src.getAbsolutePath(), probe);
        if (probe.outWidth <= 0 || probe.outHeight <= 0) {
            throw new IOException("解码失败：" + fmt);
        }
        int sample = 1;
        while (probe.outWidth / sample > MAX_EDGE || probe.outHeight / sample > MAX_EDGE) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap bmp = BitmapFactory.decodeFile(src.getAbsolutePath(), opts);
        if (bmp == null) {
            throw new IOException("解码失败：" + fmt);
        }
        try (OutputStream os = new FileOutputStream(dstJpeg)) {
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 92, os)) {
                throw new IOException("JPEG 编码失败");
            }
        } finally {
            bmp.recycle();
        }
        XLog.i("image " + fmt + " -> jpeg: " + src.length() + "B -> " + dstJpeg.length()
                + "B, " + probe.outWidth + "x" + probe.outHeight + ", sample=" + sample);
        return dstJpeg;
    }

    /** 文件头 8 字节十六进制（诊断用） */
    static String magicStr(File f) {
        byte[] h = new byte[8];
        int n = 0;
        try (InputStream in = new FileInputStream(f)) {
            n = in.read(h);
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02X", h[i] & 0xFF));
        }
        return sb.length() > 0 ? sb.toString() : "(空文件)";
    }
}
