import android.os.IBinder;
import android.telephony.CellInfo;
import android.telephony.CellInfoNr;
import android.telephony.CellIdentityNr;
import android.telephony.CellSignalStrengthNr;

import java.lang.reflect.Method;
import java.util.List;

/**
 * 通过 phone binder 服务调 getAllCellInfo。
 * 请求最终在 com.android.phone 进程里被 hook 处理，
 * 所以这里看到的内容 == 普通应用能看到的内容。
 */
public class CellQuery {

    public static void main(String[] args) {
        try {
            IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "phone");
            if (b == null) {
                System.out.println("拿不到 phone 服务");
                return;
            }
            System.out.println("phone binder = " + b);

            Class<?> stub = Class.forName("com.android.internal.telephony.ITelephony$Stub");
            Object telephony = stub.getMethod("asInterface", IBinder.class).invoke(null, b);

            Method target = null;
            for (Method m : telephony.getClass().getMethods()) {
                if (!m.getName().equals("getAllCellInfo")) continue;
                System.out.println("候选: " + m);
                target = m;
            }
            if (target == null) {
                System.out.println("ITelephony 没有 getAllCellInfo");
                return;
            }

            Object[] a = new Object[target.getParameterCount()];
            for (int i = 0; i < a.length; i++) {
                a[i] = target.getParameterTypes()[i] == String.class ? "com.android.shell" : null;
            }
            Object r = target.invoke(telephony, a);
            List<?> list = (List<?>) r;
            System.out.println("=== 返回 " + (list == null ? "null" : list.size()) + " 条 ===");
            if (list == null) return;
            int i = 0;
            for (Object o : list) {
                i++;
                CellInfo ci = (CellInfo) o;
                System.out.println("--- #" + i + " " + ci.getClass().getSimpleName()
                        + " registered=" + ci.isRegistered()
                        + " status=" + ci.getCellConnectionStatus());
                if (ci instanceof CellInfoNr) {
                    CellIdentityNr id = (CellIdentityNr) ((CellInfoNr) ci).getCellIdentity();
                    CellSignalStrengthNr ss =
                            (CellSignalStrengthNr) ((CellInfoNr) ci).getCellSignalStrength();
                    System.out.println("    pci=" + id.getPci()
                            + " nrarfcn=" + id.getNrarfcn()
                            + " tac=" + id.getTac()
                            + " nci=" + id.getNci());
                    int[] bands = id.getBands();
                    if (bands != null) {
                        StringBuilder sb = new StringBuilder();
                        for (int bb : bands) sb.append(bb).append(' ');
                        System.out.println("    bands=" + sb);
                    }
                    System.out.println("    ssRsrp=" + ss.getSsRsrp()
                            + " ssRsrq=" + ss.getSsRsrq()
                            + " ssSinr=" + ss.getSsSinr()
                            + " level=" + ss.getLevel());
                    System.out.println("    ta=" + ss.getTimingAdvanceMicros()
                            + " csiRsrp=" + ss.getCsiRsrp()
                            + " csiRsrq=" + ss.getCsiRsrq()
                            + " csiSinr=" + ss.getCsiSinr()
                            + " cqiTbl=" + ss.getCsiCqiTableIndex());
                    Object cqi = ss.getCsiCqiReport();
                    System.out.println("    cqiReport=" + cqi);
                }
            }
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }
}
