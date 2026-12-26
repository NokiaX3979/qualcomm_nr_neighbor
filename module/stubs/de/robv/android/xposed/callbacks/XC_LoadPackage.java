package de.robv.android.xposed.callbacks;

/* 编译期桩：运行时由 LSPosed 提供真实实现 */
public class XC_LoadPackage {
    public static class LoadPackageParam {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
        public boolean isFirstApplication;
        public Object appInfo;
    }
}
