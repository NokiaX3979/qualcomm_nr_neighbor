import java.lang.reflect.Method;

/* 在设备上以 app_process 运行，反射枚举 telephony 相关类里所有 cellInfo 方法。
 * 编译见 build-probe.sh */
public class Probe {
    public static void main(String[] args) {
        String[] cands = {
            "com.android.internal.telephony.PhoneInterfaceManager",
            "com.android.internal.telephony.Phone",
            "com.android.internal.telephony.GsmCdmaPhone",
            "com.android.internal.telephony.PhoneFactory",
            "com.android.internal.telephony.PhoneProxy",
            "com.android.internal.telephony.RIL",
        };
        for (String c : cands) {
            try {
                Class<?> k = Class.forName(c);
                System.out.println("== " + c);
                for (Method m : k.getDeclaredMethods()) {
                    String n = m.getName().toLowerCase();
                    if (n.contains("cellinfo") || n.contains("neighbor")) {
                        StringBuilder sb = new StringBuilder("   ");
                        sb.append(m.getReturnType().getSimpleName()).append(' ');
                        sb.append(m.getName()).append('(');
                        Class<?>[] ps = m.getParameterTypes();
                        for (int i = 0; i < ps.length; i++) {
                            if (i > 0) sb.append(", ");
                            sb.append(ps[i].getSimpleName());
                        }
                        sb.append(')');
                        System.out.println(sb.toString());
                    }
                }
            } catch (Throwable t) {
                System.out.println("== " + c + " -> " + t.getClass().getSimpleName());
            }
        }
    }
}
