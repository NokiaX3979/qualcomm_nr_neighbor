package de.robv.android.xposed;

import java.lang.reflect.Method;

/* 编译期桩：运行时由 LSPosed 提供真实实现 */
public final class XposedHelpers {
    public static Class<?> findClass(String name, ClassLoader cl) { return null; }
    public static void findAndHookMethod(Class<?> clazz, String name, Object... args) {}
    public static Object callMethod(Object obj, String name, Object... args) { return null; }
    public static Object callStaticMethod(Class<?> clazz, String name, Object... args) { return null; }
    public static Object getObjectField(Object obj, String name) { return null; }
    public static void setObjectField(Object obj, String name, Object v) {}
}
