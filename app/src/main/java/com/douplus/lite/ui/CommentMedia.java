package com.douplus.lite.ui;

import com.douplus.lite.util.Reflect;

import java.util.List;

/**
 * 评论图片数据模型辅助类（字段路径按抖音 400301 反汇编实锤 + 旧版名双兼容）。
 */
public final class CommentMedia {

    private CommentMedia() {
    }

    public static List<?> images(Object comment) {
        return Reflect.listField(comment, "imageList");
    }

    public static Object image(Object comment, int pos) {
        List<?> list = images(comment);
        if (list == null || pos < 0 || pos >= list.size()) {
            return null;
        }
        return list.get(pos);
    }

    public static String imageUrl(Object image) {
        if (image == null) {
            return null;
        }
        Object originUrl = Reflect.callQuiet(image, "LJFF");
        if (originUrl == null) {
            originUrl = Reflect.field(image, "a");
        }
        if (originUrl == null) {
            originUrl = Reflect.field(image, "originUrl");
        }
        String url = urlFromModel(originUrl);
        if (url != null) {
            return url;
        }
        Object dl = Reflect.callQuiet(image, "LIZJ");
        if (dl == null) {
            dl = Reflect.field(image, "f");
        }
        if (dl == null) {
            dl = Reflect.field(image, "downloadUrl");
        }
        return urlFromModel(dl);
    }

    public static String videoUrl(Object image) {
        if (image == null) {
            return null;
        }
        Object liveVideo = Reflect.callQuiet(image, "LIZLLL");
        if (liveVideo == null) {
            liveVideo = Reflect.field(image, "g");
        }
        if (liveVideo == null) {
            liveVideo = Reflect.field(image, "liveVideo");
        }
        return videoUrlFromStruct(liveVideo);
    }

    private static String urlFromModel(Object urlModel) {
        if (urlModel == null) {
            return null;
        }
        if (urlModel instanceof String) {
            String s = (String) urlModel;
            return s.isEmpty() ? null : s;
        }
        String s = Reflect.firstString(Reflect.listField(urlModel, "urlList"));
        if (s != null) {
            return s;
        }
        Object l = Reflect.callQuiet(urlModel, "urlList");
        if (l == null) {
            l = Reflect.callQuiet(urlModel, "getUrlList");
        }
        if (l instanceof List) {
            return firstUrlDeep((List<?>) l);
        }
        return null;
    }

    private static String videoUrlFromStruct(Object liveVideo) {
        if (liveVideo == null) {
            return null;
        }
        List<?> list = Reflect.listField(liveVideo, "b");
        if (list == null) {
            Object l = Reflect.callQuiet(liveVideo, "LIZJ");
            if (l instanceof List) {
                list = (List<?>) l;
            }
        }
        if (list == null) {
            list = Reflect.listField(liveVideo, "urlList");
        }
        if (list != null) {
            String s = firstUrlDeep(list);
            if (s != null) {
                return s;
            }
        }
        Object model = Reflect.callQuiet(liveVideo, "LIZ");
        if (model == null) {
            model = Reflect.field(liveVideo, "url");
        }
        return urlFromModel(model);
    }

    private static String firstUrlDeep(List<?> list) {
        if (list == null) {
            return null;
        }
        for (Object o : list) {
            if (o instanceof String) {
                String s = (String) o;
                if (!s.isEmpty()) {
                    return s;
                }
            } else if (o != null) {
                String s = urlFromModel(o);
                if (s != null) {
                    return s;
                }
            }
        }
        return null;
    }
}
