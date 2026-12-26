package devnx.qnr.neighbor;

import android.content.Intent;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;

/**
 * 模块开关。两边各存一份：
 *
 *   设置界面（本 APK 进程）—— 写自己的 SharedPreferences，改一次发一次广播
 *   注入端（com.android.phone）—— 收到广播后改静态字段，并落盘到自己的 files 目录，
 *                                  进程重启后从这里恢复
 *
 * 为什么不用 XSharedPreferences：那需要 phone 进程去读另一个 app 的私有目录，
 * SELinux 上不稳。广播走 binder，phone 进程只写自己的目录，没有任何跨域读文件。
 */
public final class Conf {

    /** 广播 action，改开关时由设置界面发出 */
    public static final String ACTION = "devnx.qnr.neighbor.CONF";

    /** 有序广播：设置界面问状态，注入端在 resultExtras 里回 */
    public static final String ACTION_STATUS = "devnx.qnr.neighbor.STATUS";

    /** 请求重启 com.android.phone（注入端自己 kill 自己，persistent 应用会被系统拉起来） */
    public static final String ACTION_RESTART = "devnx.qnr.neighbor.RESTART";

    public static final String K_ALIVE = "alive";
    public static final String K_CHANNEL = "channel";
    public static final String K_SNAPSHOT = "snapshot";
    public static final String K_LOG = "log";

    public static final String K_CELDD = "celld";
    public static final String K_INJECT = "inject";
    public static final String K_PLMN = "plmn";
    public static final String K_DERIVE = "derive";
    public static final String K_VERBOSE = "verbose";

    /** 注入端使用的当前值（volatile：随时可能被广播线程改） */
    public static volatile boolean celld = true;
    public static volatile boolean inject = true;
    public static volatile boolean plmn = true;
    public static volatile boolean derive = false;
    public static volatile boolean verbose = false;

    private static final String FILE_NAME = "qnr.conf";
    private static File sFile;

    private Conf() { }

    /** 注入端：绑定持久化文件并载入上次的值 */
    public static synchronized void bind(File dir) {
        if (dir == null) return;
        sFile = new File(dir, FILE_NAME);
        String text = readAll(sFile);
        if (text != null) decode(text);
    }

    /** 注入端：收到广播后更新并落盘 */
    public static synchronized void apply(Intent in) {
        if (in == null) return;
        if (in.hasExtra(K_CELDD)) celld = in.getBooleanExtra(K_CELDD, celld);
        if (in.hasExtra(K_INJECT)) inject = in.getBooleanExtra(K_INJECT, inject);
        if (in.hasExtra(K_PLMN)) plmn = in.getBooleanExtra(K_PLMN, plmn);
        if (in.hasExtra(K_DERIVE)) derive = in.getBooleanExtra(K_DERIVE, derive);
        if (in.hasExtra(K_VERBOSE)) verbose = in.getBooleanExtra(K_VERBOSE, verbose);
        if (sFile != null) writeAll(sFile, encode());
    }

    static String encode() {
        return "celld=" + (celld ? 1 : 0) + "\n"
                + "inject=" + (inject ? 1 : 0) + "\n"
                + "plmn=" + (plmn ? 1 : 0) + "\n"
                + "derive=" + (derive ? 1 : 0) + "\n"
                + "verbose=" + (verbose ? 1 : 0) + "\n";
    }

    static void decode(String text) {
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq).trim();
            boolean v = "1".equals(line.substring(eq + 1).trim());
            if (K_CELDD.equals(k)) celld = v;
            else if (K_INJECT.equals(k)) inject = v;
            else if (K_PLMN.equals(k)) plmn = v;
            else if (K_DERIVE.equals(k)) derive = v;
            else if (K_VERBOSE.equals(k)) verbose = v;
        }
    }

    private static String readAll(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
            byte[] buf = new byte[256];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
        }
    }

    private static void writeAll(File f, String text) {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            out.write(text.getBytes("UTF-8"));
        } catch (Throwable ignore) {
        } finally {
            if (out != null) try { out.close(); } catch (Throwable ignore) { }
        }
    }
}
