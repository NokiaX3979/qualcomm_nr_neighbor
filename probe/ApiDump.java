import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * 反射打印 android.telephony 里与小区信息相关的类的公开方法（含返回值类型）。
 * 用来确认"系统 API 到底能给出哪些字段"，比翻文档可靠。
 *
 * 编译：javac --release 11 -cp android.jar -d out probe/ApiDump.java
 * 运行：CLASSPATH=/data/local/tmp/apidump.dex app_process /system/bin ApiDump
 */
public class ApiDump {

    private static final String[] CLASSES = {
            "android.telephony.CellInfo",
            "android.telephony.CellIdentity",
            "android.telephony.CellIdentityNr",
            "android.telephony.CellInfoNr",
            "android.telephony.CellSignalStrength",
            "android.telephony.CellSignalStrengthNr",
            "android.telephony.PhysicalChannelConfig",
    };

    public static void main(String[] a) {
        for (String cn : CLASSES) {
            Class<?> c;
            try {
                c = Class.forName(cn, false, null);
            } catch (Throwable t) {
                System.out.println("\n### " + cn + " —— 不存在: " + t);
                continue;
            }
            System.out.println("\n### " + c.getSimpleName() + "  (extends "
                    + (c.getSuperclass() == null ? "-" : c.getSuperclass().getSimpleName()) + ")");

            Method[] ms = c.getDeclaredMethods();
            for (Method m : ms) {
                int mod = m.getModifiers();
                if (!Modifier.isPublic(mod) || Modifier.isStatic(mod)) continue;
                if (m.getName().startsWith("access$")) continue;
                if (m.isSynthetic()) continue;
                StringBuilder p = new StringBuilder();
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    if (i > 0) p.append(", ");
                    p.append(ps[i].getSimpleName());
                }
                System.out.println("  " + shortName(m.getReturnType()) + " "
                        + m.getName() + "(" + p + ")");
            }
        }
    }

    private static String shortName(Class<?> c) {
        String n = c.getSimpleName();
        return n.isEmpty() ? c.getName() : n;
    }
}
