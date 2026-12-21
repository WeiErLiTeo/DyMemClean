package com.douplus.lite.util;

import java.lang.reflect.Field;
import java.util.List;

import de.robv.android.xposed.XposedHelpers;

/** 反射工具：字段读取（含父类）、安静调用 */
public final class Reflect {

    private Reflect() {
    }

    /** 逐层读取字段（getDeclaredField 优先，公共字段兜底），失败返回 null */
    public static Object field(Object obj, String name) {
        if (obj == null || name == null) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) {
            }
        }
        try {
            return obj.getClass().getField(name).get(obj);
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 读 List 字段，类型不符返回 null */
    public static List<?> listField(Object obj, String name) {
        Object v = field(obj, name);
        return v instanceof List ? (List<?>) v : null;
    }

    /** 列表第一个非空字符串 */
    public static String firstString(List<?> list) {
        if (list == null) {
            return null;
        }
        for (Object o : list) {
            if (o instanceof String && !((String) o).isEmpty()) {
                return (String) o;
            }
        }
        return null;
    }

    /** 安静调用方法，任何异常返回 null */
    public static Object callQuiet(Object obj, String method, Object... args) {
        if (obj == null) {
            return null;
        }
        try {
            return XposedHelpers.callMethod(obj, method, args);
        } catch (Throwable t) {
            return null;
        }
    }
}
