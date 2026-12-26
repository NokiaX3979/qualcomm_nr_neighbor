package de.robv.android.xposed;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Set;

/* 编译期桩：运行时由 LSPosed 提供真实实现 */
public final class XposedBridge {
    public static void log(String text) {}
    public static void log(Throwable t) {}
    public static Set<XC_MethodHook.Unhook> hookAllMethods(Class<?> clazz, String methodName, XC_MethodHook callback) { return null; }
    public static XC_MethodHook.Unhook hookAllConstructors(Class<?> clazz, XC_MethodHook callback) { return null; }
}
