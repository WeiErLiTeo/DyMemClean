package com.douplus.lite.save;

import com.douplus.lite.util.XLog;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 实况照片合成器（OPPO ColorOS + Google Motion Photo v2 双暗号版，零宿主依赖，纯 Java）。
 */
public final class MotionPhotoMerger {

    private static final byte[] XMP_NS = "http://ns.adobe.com/xap/1.0/\0"
            .getBytes(StandardCharsets.US_ASCII);

    private static final byte[] OPLUS_TAG =
            "{\"oplustag\":8388608}\0".getBytes(StandardCharsets.US_ASCII);

    private MotionPhotoMerger() {
    }

    public static File merge(File jpeg, File mp4, File out) throws IOException {
        byte[] jpg = readAll(jpeg);
        if (jpg.length < 4 || (jpg[0] & 0xFF) != 0xFF || (jpg[1] & 0xFF) != 0xD8) {
            throw new IOException("原图不是 JPEG（开头=" + hex8(jpg) + "，应为 FFD8）");
        }
        long mp4Len = mp4.length();
        if (mp4Len <= 0) {
            throw new IOException("视频轨为空");
        }
        if (!isMp4Head(mp4)) {
            throw new IOException("视频轨不是 MP4（开头=" + headHex(mp4, 12) + "）");
        }

        byte[] body = stripMetadata(jpg);

        byte[] exifSeg = buildExifApp1();
        byte[] xmpSeg = buildXmpApp1(mp4Len);
        long jpegPartSize = (long) body.length + exifSeg.length + xmpSeg.length + 74;
        byte[] mpfSeg = buildMpfApp2(jpegPartSize);

        try (OutputStream os = new FileOutputStream(out)) {
            os.write(body, 0, 2);
            os.write(exifSeg);
            os.write(xmpSeg);
            os.write(mpfSeg);
            os.write(body, 2, body.length - 2);
            try (InputStream in = new FileInputStream(mp4)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                }
            }
        }
        XLog.i("motion photo merged: jpeg=" + jpegPartSize + "B (exif=" + exifSeg.length
                + ", xmp=" + xmpSeg.length + ", mpf=" + mpfSeg.length
                + "), mp4=" + mp4Len + "B, total=" + out.length()
                + "B, videoOffset=" + (out.length() - mp4Len) + " -> " + out.getName());
        return out;
    }

    private static byte[] buildExifApp1() {
        int ifd0 = 8;
        int exifIfd = ifd0 + 2 + 12 + 4;
        int dataAt = exifIfd + 2 + 12 + 4;
        int tiffLen = dataAt + OPLUS_TAG.length;

        ByteArrayOutputStream tiff = new ByteArrayOutputStream(tiffLen);
        writeBe16(tiff, 0x4D4D);
        writeBe16(tiff, 0x002A);
        writeBe32(tiff, ifd0);
        writeBe16(tiff, 1);
        writeBe16(tiff, 0x8769);
        writeBe16(tiff, 4);
        writeBe32(tiff, 1);
        writeBe32(tiff, exifIfd);
        writeBe32(tiff, 0);
        writeBe16(tiff, 1);
        writeBe16(tiff, 0x9286);
        writeBe16(tiff, 2);
        writeBe32(tiff, OPLUS_TAG.length);
        writeBe32(tiff, dataAt);
        writeBe32(tiff, 0);
        tiff.write(OPLUS_TAG, 0, OPLUS_TAG.length);

        return wrapSegment(0xE1, concat("Exif\0\0".getBytes(StandardCharsets.US_ASCII),
                tiff.toByteArray()));
    }

    private static byte[] buildXmp(long mp4Len) {
        String s = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Adobe XMP Core 5.1.0-jc003\">\n"
                + "  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
                + "    <rdf:Description rdf:about=\"\"\n"
                + "        xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n"
                + "        xmlns:OpCamera=\"http://ns.oplus.com/photos/1.0/camera/\"\n"
                + "        xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n"
                + "        xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n"
                + "      GCamera:MotionPhoto=\"1\"\n"
                + "      GCamera:MotionPhotoVersion=\"1\"\n"
                + "      GCamera:MotionPhotoPresentationTimestampUs=\"0\"\n"
                + "      OpCamera:MotionPhotoPrimaryPresentationTimestampUs=\"0\"\n"
                + "      OpCamera:MotionPhotoOwner=\"VESDK\"\n"
                + "      OpCamera:OLivePhotoVersion=\"2\"\n"
                + "      OpCamera:VideoLength=\"" + mp4Len + "\">\n"
                + "      <Container:Directory>\n"
                + "        <rdf:Seq>\n"
                + "          <rdf:li rdf:parseType=\"Resource\">\n"
                + "            <Container:Item\n"
                + "              Item:Mime=\"image/jpeg\"\n"
                + "              Item:Semantic=\"Primary\"/>\n"
                + "          </rdf:li>\n"
                + "          <rdf:li rdf:parseType=\"Resource\">\n"
                + "            <Container:Item\n"
                + "              Item:Mime=\"video/mp4\"\n"
                + "              Item:Semantic=\"MotionPhoto\"\n"
                + "              Item:Length=\"" + mp4Len + "\"/>\n"
                + "          </rdf:li>\n"
                + "        </rdf:Seq>\n"
                + "      </Container:Directory>\n"
                + "    </rdf:Description>\n"
                + "  </rdf:RDF>\n"
                + "</x:xmpmeta>";
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] buildXmpApp1(long mp4Len) {
        return wrapSegment(0xE1, concat(XMP_NS, buildXmp(mp4Len)));
    }

    private static byte[] buildMpfApp2(long jpegPartSize) {
        int mpEntryAt = 8 + 2 + 3 * 12 + 4;
        ByteArrayOutputStream tiff = new ByteArrayOutputStream(66);
        writeBe16(tiff, 0x4D4D);
        writeBe16(tiff, 0x002A);
        writeBe32(tiff, 8);
        writeBe16(tiff, 3);
        writeBe16(tiff, 0xB000);
        writeBe16(tiff, 7);
        writeBe32(tiff, 4);
        tiff.write("0100".getBytes(StandardCharsets.US_ASCII), 0, 4);
        writeBe16(tiff, 0xB001);
        writeBe16(tiff, 4);
        writeBe32(tiff, 1);
        writeBe32(tiff, 1);
        writeBe16(tiff, 0xB002);
        writeBe16(tiff, 7);
        writeBe32(tiff, 16);
        writeBe32(tiff, mpEntryAt);
        writeBe32(tiff, 0);
        writeBe32(tiff, 0x00030000);
        writeBe32(tiff, jpegPartSize);
        writeBe32(tiff, 0);
        writeBe32(tiff, 0);

        return wrapSegment(0xE2, concat("MPF\0".getBytes(StandardCharsets.US_ASCII),
                tiff.toByteArray()));
    }

    private static byte[] stripMetadata(byte[] jpeg) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
        out.write(0xFF);
        out.write(0xD8);
        int i = 2;
        int n = jpeg.length;
        while (i < n - 1) {
            while (i < n && (jpeg[i] & 0xFF) == 0xFF
                    && i + 1 < n && (jpeg[i + 1] & 0xFF) == 0xFF) {
                i++;
            }
            if (i >= n - 1 || (jpeg[i] & 0xFF) != 0xFF) {
                break;
            }
            int marker = jpeg[i + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) {
                out.write(jpeg, i, n - i);
                return out.toByteArray();
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                out.write(0xFF);
                out.write(marker);
                i += 2;
                continue;
            }
            if (i + 4 > n) {
                break;
            }
            int segLen = ((jpeg[i + 2] & 0xFF) << 8) | (jpeg[i + 3] & 0xFF);
            if (segLen < 2 || i + 2 + segLen > n) {
                break;
            }
            if (marker != 0xE1 && marker != 0xE2) {
                out.write(jpeg, i, 2 + segLen);
            }
            i += 2 + segLen;
        }
        return jpeg;
    }

    private static byte[] wrapSegment(int marker, byte[] payload) {
        int len = payload.length + 2;
        ByteArrayOutputStream s = new ByteArrayOutputStream(len + 2);
        s.write(0xFF);
        s.write(marker);
        writeBe16(s, len);
        s.write(payload, 0, payload.length);
        return s.toByteArray();
    }

    private static void writeBe16(ByteArrayOutputStream os, int v) {
        os.write((v >>> 8) & 0xFF);
        os.write(v & 0xFF);
    }

    private static void writeBe32(ByteArrayOutputStream os, long v) {
        os.write((int) ((v >>> 24) & 0xFF));
        os.write((int) ((v >>> 16) & 0xFF));
        os.write((int) ((v >>> 8) & 0xFF));
        os.write((int) (v & 0xFF));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream((int) f.length())) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private static boolean isMp4Head(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] h = new byte[8];
            int n = in.read(h);
            return n >= 8 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p';
        } catch (Throwable t) {
            return false;
        }
    }

    private static String headHex(File f, int max) {
        byte[] h = new byte[max];
        int n = 0;
        try (FileInputStream in = new FileInputStream(f)) {
            n = in.read(h);
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(String.format("%02X", h[i] & 0xFF));
        }
        return sb.length() > 0 ? sb.toString() : "(空)";
    }

    private static String hex8(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(8, b.length); i++) {
            sb.append(String.format("%02X", b[i] & 0xFF));
        }
        return sb.toString();
    }
}
