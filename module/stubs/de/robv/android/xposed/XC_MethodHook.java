package de.robv.android.xposed;

import java.lang.reflect.Member;

/* 编译期桩：方法描述符必须与 LSPosed 真实实现一致，否则运行期 NoSuchMethodError */
public abstract class XC_MethodHook {
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {}
    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}

    public static class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        private Object result;
        private Throwable throwable;
        public Object getResult() { return result; }
        public void setResult(Object r) { result = r; }
        public Throwable getThrowable() { return throwable; }
        public void setThrowable(Throwable t) { throwable = t; }
    }

    public class Unhook {
        public void unhook() {}
    }
}
