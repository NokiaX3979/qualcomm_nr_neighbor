import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 直连 celld 的抽象 socket @qnrnb，把快照原样打出来。
 * 用来核对 daemon 侧的解码结果，不经过框架、不经过模块。
 *
 * 编译：
 *   javac --release 11 -cp android.jar -d out probe/NbDump.java
 *   d8 --min-api 30 --output out out/NbDump.class
 * 运行：
 *   CLASSPATH=/data/local/tmp/nbdump.dex app_process /system/bin NbDump
 */
public class NbDump {
    public static void main(String[] a) throws Exception {
        LocalSocket s = new LocalSocket();
        s.connect(new LocalSocketAddress("qnrnb", LocalSocketAddress.Namespace.ABSTRACT));
        s.setSoTimeout(1500);
        s.getOutputStream().write('q');
        s.getOutputStream().flush();

        ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        InputStream is = s.getInputStream();
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        s.close();

        String text = new String(bos.toByteArray(), "UTF-8");
        String[] lines = text.split("\n");
        System.out.println("=== 快照 " + lines.length + " 行 ===");
        for (String line : lines) {
            if (!line.trim().isEmpty()) System.out.println(line);
        }
    }
}
