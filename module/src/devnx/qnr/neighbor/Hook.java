package devnx.qnr.neighbor;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 第三阶段：把 celld 采集到的真实 5G 邻区注入框架的小区列表。
 *
 * 数据来源：celld 的抽象 socket @qnrnb（文件只是调试兜底）
 *   #srv <arfcn> <pci> <valid>
 *   <arfcn> <pci> <ssb> <rsrp> <rsrq> <serving> <band>
 *
 * 三个 hook 点，对应 App 拿小区信息的三种方式：
 *   1. ServiceStateTracker.handleMessage(EVENT_GET_CELL_INFO_LIST)
 *        —— 源头。RIL 的应答在这里落进 mLastCellInfoList，
 *           并且被转发给 requestCellInfoUpdate 的调用者。
 *           在这一层注入，下游三个接口自动都有邻区。
 *   2. Phone.getAllCellInfo()      —— 同步查询（TelephonyManager.getAllCellInfo）
 *   3. Phone.notifyCellInfo(List)  —— 推送（onCellInfoChanged）
 *
 * 2/3 保留为兜底：万一 OEM 改了 handleMessage 的 43 号分支，
 * 这两条仍然有效。augment() 是幂等的（先按 ARFCN+PCI 摘掉旧的再补新的），
 * 重复调用不会让列表膨胀。
 *
 * 所有路径都只改「副本」，绝不就地 add：
 * ServiceStateTracker.mLastCellInfoList 与返回给调用者的就是同一个 List，
 * 就地 add 会让框架缓存每查一次涨一条。
 */
public class Hook implements IXposedHookLoadPackage {

    private static final String TAG = "QNRNeighbor";

    /** celld 的抽象 socket 名 */
    private static final String SOCK_NAME = "qnrnb";

    /** 调试兜底用的快照文件（celld 传了路径才存在） */
    private static final String SNAP =
            "/data/user_de/0/com.android.phone/files/qnrnb.txt";

    /** 快照缓存时长：celld 每秒刷新，这里比它略短即可 */
    private static final long CACHE_MS = 700;

    /** CellInfo.CONNECTION_UNKNOWN */
    private static final int CONNECTION_UNKNOWN = 0;

    /** ServiceStateTracker.EVENT_GET_CELL_INFO_LIST */
    private static final int EVENT_GET_CELL_INFO_LIST = 43;

    private static boolean sFailed;
    /** 最近一次给本 phone 选的订阅号，只用于日志 */
    private static volatile int sLastSub = -1;

    /** 环形缓冲：最近若干条日志，设置界面通过状态广播取走 */
    private static final java.util.ArrayDeque<String> sLogBuf =
            new java.util.ArrayDeque<String>();
    private static final int LOG_CAP = 80;

    private static void log(String s) {
        XposedBridge.log(TAG + ": " + s);
        try {
            synchronized (sLogBuf) {
                sLogBuf.addLast(stamp() + "  " + s);
                while (sLogBuf.size() > LOG_CAP) sLogBuf.removeFirst();
            }
        } catch (Throwable ignore) { }
    }

    private static String stamp() {
        try {
            return new java.text.SimpleDateFormat("HH:mm:ss",
                    java.util.Locale.US).format(new java.util.Date());
        } catch (Throwable t) {
            return "--:--:--";
        }
    }

    private static String logDump() {
        StringBuilder sb = new StringBuilder();
        synchronized (sLogBuf) {
            for (String s : sLogBuf) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    private static String sLastDiag;

    private static void diagOnce(String s) {
        if (s.equals(sLastDiag)) return;
        sLastDiag = s;
        log("[诊断] " + s);
    }

    // ───────────────────────── 快照读取 ─────────────────────────

    static final class Nb {
        int arfcn, pci, ssb, band, rsrp, rsrq;
        /** 订阅号：这条邻区是哪张卡测到的 */
        int sub;
        /** SS-SINR；快照里没有这个字段就是 Integer.MAX_VALUE（未知） */
        int sinr = Integer.MAX_VALUE;
    }

    /** 快照里每个订阅的服务小区 */
    static final class Srv {
        int arfcn, pci;
        boolean valid;
    }

    private static long sLastRead;
    private static List<Nb> sNb = new ArrayList<Nb>();
    private static String sChannel;
    /** 最近一次读到的原始快照，设置界面要显示 */
    private static volatile String sLastText;

    /** 快照里声明的服务小区，按订阅分开：sub -> Srv */
    private static final java.util.Map<Integer, Srv> sSrv =
            new java.util.HashMap<Integer, Srv>();

    /**
     * 优先走抽象 socket（零磁盘 I/O），失败才退回文件。
     * 文件路径只在 celld 显式指定时才存在，属于调试兜底。
     */
    private static synchronized List<Nb> neighbors() {
        long now = System.currentTimeMillis();
        if (sLastRead != 0 && now - sLastRead < CACHE_MS) return sNb;
        sLastRead = now;

        String text = readSocket();
        if (text != null) {
            noteChannel("socket @qnrnb");
        } else {
            text = readFile();
            if (text != null) noteChannel("文件 " + SNAP);
        }
        if (text == null) return sNb;      /* 都失败就沿用上一次结果 */
        sLastText = text;
        sNb = parse(text);
        return sNb;
    }

    private static void noteChannel(String ch) {
        if (ch.equals(sChannel)) return;
        sChannel = ch;
        log("数据通道: " + ch);
    }

    /** 抽象 socket 读快照 */
    private static String readSocket() {
        android.net.LocalSocket s = null;
        try {
            s = new android.net.LocalSocket();
            s.connect(new android.net.LocalSocketAddress(
                    SOCK_NAME, android.net.LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(400);
            s.getOutputStream().write('q');
            s.getOutputStream().flush();

            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(1024);
            byte[] buf = new byte[4096];
            int n;
            java.io.InputStream is = s.getInputStream();
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 64 * 1024) break;
            }
            return bos.size() == 0 ? null : new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            diagOnce("socket 不可用: " + t);
            return null;
        } finally {
            if (s != null) try { s.close(); } catch (Throwable ignore) { }
        }
    }

    /** 文件兜底 */
    private static String readFile() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(SNAP), "UTF-8"), 4096);
            StringBuilder sb = new StringBuilder(1024);
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Throwable t) {
            diagOnce("读快照失败: " + t);
            return null;
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignore) { }
        }
    }

    /** 解析快照文本。顺带把每张卡的 #srv 读出来 —— 用来剔服务小区、认订阅号 */
    private static List<Nb> parse(String text) {
        List<Nb> out = new ArrayList<Nb>();
        Set<Long> seen = new HashSet<Long>();
        sSrv.clear();

        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;

            if (line.charAt(0) == '#') {
                /* #srv <sub> <arfcn> <pci> <valid> */
                String[] h = line.substring(1).trim().split("\\s+");
                if (h.length >= 5 && "srv".equals(h[0])) {
                    try {
                        Srv v = new Srv();
                        v.arfcn = Integer.parseInt(h[2]);
                        v.pci = Integer.parseInt(h[3]);
                        v.valid = Integer.parseInt(h[4]) != 0;
                        sSrv.put(Integer.parseInt(h[1]), v);
                    } catch (Throwable ignore) { }
                }
                continue;
            }

            String[] f = line.split("\\s+");
            if (f.length < 6) continue;
            try {
                Nb nb = new Nb();
                nb.arfcn = Integer.parseInt(f[0]);
                nb.pci = Integer.parseInt(f[1]);
                nb.ssb = Integer.parseInt(f[2]);
                nb.rsrp = Math.round(Float.parseFloat(f[3]));
                nb.rsrq = Math.round(Float.parseFloat(f[4]));
                if (f.length >= 7) nb.band = Integer.parseInt(f[6]);
                /* 第 8 个字段是订阅号，第 9 个才是 SS-SINR（有才给） */
                if (f.length >= 8) nb.sub = Integer.parseInt(f[7]);
                if (f.length >= 9) nb.sinr = Math.round(Float.parseFloat(f[8]));

                /* 服务小区系统自己会给，注入一份反而会把它顶掉 */
                if (Integer.parseInt(f[5]) != 0) continue;
                Srv sv = sSrv.get(nb.sub);
                if (sv != null && sv.valid && nb.arfcn == sv.arfcn && nb.pci == sv.pci) continue;

                /* 同一个小区可能有多个波束，按 (订阅, arfcn, pci) 去重，留信号最好的 */
                long k = key(nb.arfcn, nb.pci) * 8 + (nb.sub & 7);
                if (!seen.add(k)) {
                    for (int i = 0; i < out.size(); i++) {
                        Nb old = out.get(i);
                        if (old.sub == nb.sub && old.arfcn == nb.arfcn && old.pci == nb.pci) {
                            if (nb.rsrp > old.rsrp) out.set(i, nb);
                            break;
                        }
                    }
                    continue;
                }
                out.add(nb);
            } catch (Throwable ignore) {
            }
        }
        return out;
    }

    // ───────────────────────── hook ─────────────────────────

    static class Injector extends XC_MethodHook {
        private final String name;

        Injector(String name) {
            this.name = name;
        }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            Object r = param.getResult();
            if (!(r instanceof List)) return;
            int before = size(r);
            List<Object> out = augment((List<?>) r, phoneIdOf(param.thisObject));
            if (out != null) param.setResult(out);
            logOnce(name + who(param), before, size(out), callerUid());
        }
    }

    /** 回调路径：Phone.notifyCellInfo(List) —— 持续刷新走这里 */
    static class NotifyInjector extends XC_MethodHook {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            if (param.args == null || param.args.length < 1) return;
            Object a = param.args[0];
            if (!(a instanceof List)) return;
            int before = size(a);
            List<Object> out = augment((List<?>) a, phoneIdOf(param.thisObject));
            if (out != null) param.args[0] = out;
            logOnce("notify", before, size(out), -1);
        }
    }

    /** 只记日志，确认 App 是否真的用 requestCellInfoUpdate */
    static class UpdateProbe extends XC_MethodHook {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            logOnce("update", -1, -1, callerUid());
        }
    }

    /**
     * 源头注入：ServiceStateTracker.handleMessage 里的 EVENT_GET_CELL_INFO_LIST。
     *
     * RIL 的应答是 msg.obj 里的 AsyncResult，其 result 就是原始小区列表。
     * handleMessage 会把它存进 mLastCellInfoList（getAllCellInfo 返回的就是它）、
     * 调 phone.notifyCellInfo(...)，并转发给 requestCellInfoUpdate 的等待者。
     * 所以在这里把 result 换成加了邻区的副本，三个下游接口就都带邻区了。
     *
     * 注意：AsyncResult 在 telephony-common.jar 里，不在 boot classpath，
     * Class.forName(name, false, null) 找不到 —— 只能从对象本身拿 Class。
     */
    static class SourceInjector extends XC_MethodHook {
        private static java.lang.reflect.Field sRes;
        private static java.lang.reflect.Field sEx;
        private static java.lang.reflect.Constructor<?> sCtor;

        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            try {
                if (param.args == null || param.args.length != 1) return;
                Object o = param.args[0];
                if (!(o instanceof android.os.Message)) return;
                android.os.Message msg = (android.os.Message) o;
                if (msg.what != EVENT_GET_CELL_INFO_LIST) return;   /* 其余事件直接放过 */
                Object ar = msg.obj;
                if (ar == null) return;                             /* 2 秒超时哨兵 */

                Class<?> arc = ar.getClass();
                if (sRes == null) {
                    sRes = arc.getField("result");
                    sEx = arc.getField("exception");
                    sCtor = arc.getConstructor(Object.class, Object.class, Throwable.class);
                }
                Object res = sRes.get(ar);
                if (!(res instanceof List)) return;

                /* 43 号事件理论上都是小区列表；万一 OEM 挪用了这个 what，
                 * 用首个元素兜底确认一次，避免把邻区塞进别人的 List */
                List<?> lst = (List<?>) res;
                if (!lst.isEmpty() && !(lst.get(0) instanceof android.telephony.CellInfo)) return;

                int before = lst.size();
                List<Object> out = augment(lst, phoneIdOf(param.thisObject));
                if (out == null) {
                    logOnce("ril", before, -1, -1);
                    return;
                }
                Object nar = sCtor.newInstance(msg, out, sEx.get(ar));
                msg.obj = nar;      /* AsyncResult 的字段是 final，只能整个换掉 */
                logOnce("ril", before, out.size(), -1);
            } catch (Throwable t) {
                diagOnce("源头注入失败: " + t);
            }
        }
    }

    /**
     * 取这个对象所属的 phoneId。
     * Phone 自己就有 getPhoneId()；ServiceStateTracker 要绕一层 mPhone。
     * 双卡分配订阅号时用它做兜底。
     */
    private static int phoneIdOf(Object o) {
        if (o == null) return -1;
        try {
            Class<?> phone = Class.forName("com.android.internal.telephony.Phone", false, null);
            java.lang.reflect.Method m = phone.getMethod("getPhoneId");
            if (phone.isInstance(o)) return ((Integer) m.invoke(o)).intValue();

            /* ServiceStateTracker：字段可能声明在父类，逐层往上找 */
            for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField("mPhone");
                    f.setAccessible(true);
                    Object p = f.get(o);
                    if (p != null && phone.isInstance(p)) {
                        return ((Integer) m.invoke(p)).intValue();
                    }
                    return -1;
                } catch (NoSuchFieldException ignore) {
                    /* 继续往上 */
                }
            }
        } catch (Throwable ignore) { }
        return -1;
    }

    /** 打出 Phone 实例的 phoneId + 身份哈希，用于识别多 Phone 循环 */
    private static String who(XC_MethodHook.MethodHookParam param) {
        if (param.thisObject == null) return "";
        try {
            Class<?> phone = Class.forName("com.android.internal.telephony.Phone", false, null);
            Object id = phone.getMethod("getPhoneId").invoke(param.thisObject);
            return "(phone=" + id + "@"
                    + Integer.toHexString(System.identityHashCode(param.thisObject)) + ")";
        } catch (Throwable t) {
            return "(?)";
        }
    }

    /**
     * 复制一份并追加邻区。两条路径都不碰传入的 List，
     * 因此无论 notify/query 如何互相触发，框架缓存都不会被改写。
     */
    private static List<Object> augment(List<?> src, int phoneId) {
        try {
            if (!Conf.celld) return null;       /* celld 关掉就没有数据源 */
            if (!Conf.inject) return null;      /* 总开关关掉就完全不动 */

            /* 空列表直接跳过。框架会遍历所有 Phone 实例（本机 phoneId 0/1 两个）
             * 并把各自结果拼起来。 */
            if (src.isEmpty()) return null;

            /* 只往"已经有 NR 小区"的列表里注入。
             * 我们加的是 NR 邻区，属于持有 NR 服务小区的那张卡；
             * 纯 LTE 的卡要是也注入，框架拼接后会重复一遍。 */
            if (!hasNr(src)) return null;

            List<Nb> nb = neighbors();
            if (nb.isEmpty()) return null;

            /* 认出这张卡对应 celld 的哪个订阅号，只挑属于它的邻区。
             * 认不出就不注入 —— 双 5G 时乱猜会把 A 卡的邻区塞给 B 卡。 */
            int mySub = pickSub(src, phoneId);
            sLastSub = mySub;
            if (mySub < 0) {
                diagOnce("认不出本卡的订阅号，暂不注入");
                return null;
            }

            /* 只继承 PLMN。很多 App 按 MCC/MNC 归档小区，字段为 null 会被直接丢弃。
             * TAC 不继承 —— 邻区可能属于别的跟踪区，编造一个比留空更糟。
             * （真实 TAC 要靠解邻区 SIB1 才能拿到，属于后续工作） */
            String mcc = null, mnc = null;
            long srvNci = Long.MAX_VALUE;
            int srvTac = Integer.MAX_VALUE;
            long srvKey = -1;          /* 框架认定的服务小区 (arfcn,pci) */
            for (Object o : src) {
                if (!(o instanceof android.telephony.CellInfo)) continue;
                android.telephony.CellInfo ci = (android.telephony.CellInfo) o;
                if (!ci.isRegistered()) continue;
                Object id = ci.getCellIdentity();
                if (!(id instanceof android.telephony.CellIdentityNr)) continue;
                android.telephony.CellIdentityNr n = (android.telephony.CellIdentityNr) id;
                if (Conf.plmn) {
                    mcc = n.getMccString();
                    mnc = n.getMncString();
                }
                srvNci = n.getNci();
                srvTac = n.getTac();
                srvKey = key(n.getNrarfcn(), n.getPci());
                break;
            }

            /* 有些 App（实测 CellMapper）判定 SA/NSA 的唯一依据就是 NCI 是否有效：
             *   nci > 100000 且不等于 MAX_VALUE / 0x0fffffff → SA，否则 NSA。
             * 邻区物理上拿不到 NCI（UE 只测 SSB，不读邻区 SIB1），所以默认留空，
             * 代价是 CellMapper 会把这些邻区标成 NSA。
             *
             * 打开"推导 NCI"后按「同 gNB」假设编一个（高位取服务小区，低 8 位取 PCI），
             * CellMapper 就会显示 SA —— 但这是假数据，CellMapper 会把它当成真实
             * 小区 ID 上传，往公开数据库里灌错误小区。默认关闭。
             * TAC 不推导：邻区可能属于别的跟踪区。 */
            boolean derive = Conf.derive && srvNci != Long.MAX_VALUE;

            List<Object> out = new ArrayList<Object>(src);
            Set<Long> keys = new HashSet<Long>();
            for (Nb n : nb) if (n.sub == mySub) keys.add(key(n.arfcn, n.pci));
            removeOurs(out, keys);

            for (Nb n : nb) {
                if (n.sub != mySub) continue;          /* 别把另一张卡的邻区塞进来 */
                /* 框架认为这是服务小区就绝不能再注入一份 —— 重选瞬间
                 * celld 的 #srv 可能还是旧值，靠这一条兜住。 */
                if (srvKey >= 0 && key(n.arfcn, n.pci) == srvKey) continue;
                long nci = derive ? ((srvNci & ~0xFFL) | (n.pci & 0xFFL)) : Long.MAX_VALUE;
                Object id = buildIdentity(n.pci, n.arfcn, n.band, mcc, mnc,
                        Integer.MAX_VALUE, nci);
                Object ci = buildNeighbor(id, n.rsrp, n.rsrq, n.sinr);
                if (ci != null) out.add(ci);
            }
            return out;
        } catch (Throwable t) {
            if (!sFailed) {
                sFailed = true;
                log("注入失败: " + t);
            }
            return null;
        }
    }

    /**
     * 认出"这张卡"是 celld 的哪个订阅号。
     *
     * 不去猜 phoneId 和订阅号的对应关系 —— 那个顺序没有保证。
     * 用服务小区当锚点：本卡列表里的 NR 服务小区 (arfcn,pci)，
     * 去快照的 #srv 行里找哪一行是它，那一行的订阅号就是本卡的。
     *
     * 兜底：快照里只有一个订阅有服务小区（单 5G 场景），直接用它。
     * 还认不出就返回 -1，调用方放弃注入。
     */
    private static int pickSub(List<?> src, int phoneId) {
        long myKey = -1;

        /* 优先 registered 的 NR，其次是任意 NR（NSA 下 NR 是辅载波） */
        for (Object o : src) {
            if (!(o instanceof android.telephony.CellInfo)) continue;
            android.telephony.CellInfo ci = (android.telephony.CellInfo) o;
            if (!ci.isRegistered()) continue;
            Object id = ci.getCellIdentity();
            if (!(id instanceof android.telephony.CellIdentityNr)) continue;
            android.telephony.CellIdentityNr n = (android.telephony.CellIdentityNr) id;
            myKey = key(n.getNrarfcn(), n.getPci());
            break;
        }
        if (myKey < 0) {
            for (Object o : src) {
                if (!(o instanceof android.telephony.CellInfo)) continue;
                Object id = ((android.telephony.CellInfo) o).getCellIdentity();
                if (!(id instanceof android.telephony.CellIdentityNr)) continue;
                android.telephony.CellIdentityNr n = (android.telephony.CellIdentityNr) id;
                myKey = key(n.getNrarfcn(), n.getPci());
                break;
            }
        }
        if (myKey < 0) return -1;

        int hit = -1, hits = 0;
        for (java.util.Map.Entry<Integer, Srv> e : sSrv.entrySet()) {
            Srv v = e.getValue();
            if (v != null && v.valid && key(v.arfcn, v.pci) == myKey) {
                hit = e.getKey();
                hits++;
            }
        }
        if (hits == 1) return hit;

        /* 两个订阅撞同一个服务小区（两张卡驻留同一小区），锚点失效。
         * 退到「订阅号 = phoneId + 1」：调制解调器的卡槽编号是 1-based。 */
        if (phoneId >= 0 && sSrv.containsKey(phoneId + 1)) return phoneId + 1;

        /* 再退：只有一个订阅报了服务小区就直接用它 */
        int only = -1, cnt = 0;
        for (java.util.Map.Entry<Integer, Srv> e : sSrv.entrySet()) {
            if (e.getValue() != null && e.getValue().valid) {
                only = e.getKey();
                cnt++;
            }
        }
        return cnt == 1 ? only : -1;
    }

    /**
     * 列表里有没有 NR 小区。
     *
     * 双卡场景：本机卡1 是 LTE、卡2 是 NR。框架会把两个 Phone 实例的结果拼起来，
     * 同一份邻区如果两边都注入，最终列表里就会出现两份（实测过：PCI 365/113 各两条）。
     *
     * 我们注入的是 NR 邻区，只属于"正在用 NR 的那张卡"。
     * 纯 LTE 的列表里没有任何 CellIdentityNr，据此直接跳过即可，SA / NSA 都成立。
     *
     * 已知边界：两张卡都是 5G 时这里区分不了，会各自拿到并集。
     * 要彻底解决得让 celld 按 DCI 扩展头的订阅号分桶、快照里带订阅列，
     * 模块再按 Phone 的 subId 过滤 —— 留到处理双 5G 时再做。
     */
    private static boolean hasNr(List<?> src) {
        for (Object o : src) {
            if (!(o instanceof android.telephony.CellInfo)) continue;
            Object id = ((android.telephony.CellInfo) o).getCellIdentity();
            if (id instanceof android.telephony.CellIdentityNr) return true;
        }
        return false;
    }

    private static long key(int arfcn, int pci) {
        return ((long) arfcn << 32) | (pci & 0xffffffffL);
    }

    /**
     * 剔除列表里「和快照重叠」的 NR 条目，再补上快照里的。
     *
     * 两种要摘掉的：
     *   - nci == Long.MAX_VALUE：我们自己之前注入的（哨兵值）
     *   - (arfcn, pci) 命中快照且 registered == false：极少数机型 RIL 真会返回邻区，
     *     留着会和我们的重复，直接换成我们这份（RSRP 更新）
     *
     * 服务小区（registered == true）永远不碰 —— 之前就是在这里把它误删了，
     * 结果整个列表没有一条注册小区，App 把我们的副本当成了主小区。
     */
    private static void removeOurs(List<Object> list, Set<Long> keys) {
        java.util.Iterator<Object> it = list.iterator();
        while (it.hasNext()) {
            Object o = it.next();
            if (!(o instanceof android.telephony.CellInfo)) continue;
            try {
                android.telephony.CellInfo ci = (android.telephony.CellInfo) o;
                if (ci.isRegistered()) continue;
                Object id = ci.getCellIdentity();
                if (!(id instanceof android.telephony.CellIdentityNr)) continue;
                android.telephony.CellIdentityNr n = (android.telephony.CellIdentityNr) id;
                if (n.getNci() == Long.MAX_VALUE
                        || keys.contains(key(n.getNrarfcn(), n.getPci()))) {
                    it.remove();
                }
            } catch (Throwable ignore) {
            }
        }
    }

    private static int size(Object o) {
        return (o instanceof List) ? ((List<?>) o).size() : -1;
    }

    private static int callerUid() {
        try {
            return android.os.Binder.getCallingUid();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 同一路径 + 同一调用方 10 秒内只打一条，避免刷屏 */
    private static long sLastLog;
    private static String sLastKey = "";

    private static void logOnce(String path, int before, int after, int uid) {
        if (Conf.verbose) {
            log("[" + path + "] sub=" + sLastSub + " uid=" + uid + "  " + before + " -> "
                    + (after < 0 ? "跳过" : String.valueOf(after)) + " 条");
            return;
        }
        String key = path + "/" + uid + "/" + before + "/" + after;
        long now = System.currentTimeMillis();
        if (key.equals(sLastKey) && now - sLastLog < 10000) return;
        sLastKey = key;
        sLastLog = now;
        log("[" + path + "] sub=" + sLastSub + " uid=" + uid + "  " + before + " -> "
                + (after < 0 ? "跳过" : String.valueOf(after)) + " 条");
    }

    // ───────────────────────── 构造 CellInfoNr ─────────────────────────

    /** 按系统邻区的字段约定构造 CellIdentityNr */
    private static Object buildIdentity(int pci, int arfcn, int band,
                                        String mcc, String mnc,
                                        int tac, long nci) throws Exception {
        Class<?> ciNr = Class.forName("android.telephony.CellIdentityNr", false, null);

        /* CellIdentityNr(int pci, int tac, int nrArfcn, int[] bands,
         *                String mcc, String mnc, long nci,
         *                String alphaLong, String alphaShort, Collection additionalPlmns) */
        java.lang.reflect.Constructor<?> cId = ciNr.getDeclaredConstructor(
                int.class, int.class, int.class, int[].class,
                String.class, String.class, long.class,
                String.class, String.class, Collection.class);
        cId.setAccessible(true);
        return cId.newInstance(
                pci,
                tac,                        /* 默认 Integer.MAX_VALUE：邻区可能属于别的跟踪区 */
                arfcn,
                band > 0 ? new int[]{band} : new int[0],
                mcc, mnc,
                nci,                        /* 默认 Long.MAX_VALUE（同时作为"这是我们注入的"标记） */
                "", "",
                new ArrayList<Object>());
    }

    /** 把 CellIdentityNr + 信号强度组装成 CellInfoNr */
    private static Object buildNeighbor(Object id, int rsrp, int rsrq, int sinr)
            throws Exception {
        Class<?> ciNr = Class.forName("android.telephony.CellIdentityNr", false, null);
        Class<?> ssNr = Class.forName("android.telephony.CellSignalStrengthNr", false, null);
        Class<?> infoNr = Class.forName("android.telephony.CellInfoNr", false, null);

        /* CellSignalStrengthNr(int csiRsrp, int csiRsrq, int csiSinr,
         *                      int ssRsrp, int ssRsrq, int ssSinr) */
        java.lang.reflect.Constructor<?> cSs = ssNr.getDeclaredConstructor(
                int.class, int.class, int.class, int.class, int.class, int.class);
        cSs.setAccessible(true);
        Object ss = cSs.newInstance(
                Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
                rsrp, rsrq, sinr);

        /* CellInfoNr(int cellConnectionStatus, boolean registered, long timeStamp,
         *            CellIdentityNr, CellSignalStrengthNr)
         * 第一个参数是连接状态而非 type —— 实测传 5 会让 mCellConnectionStatus 变成 5。 */
        java.lang.reflect.Constructor<?> cInfo = infoNr.getDeclaredConstructor(
                int.class, boolean.class, long.class, ciNr, ssNr);
        cInfo.setAccessible(true);
        long ts = android.os.SystemClock.elapsedRealtimeNanos();
        return cInfo.newInstance(CONNECTION_UNKNOWN, Boolean.FALSE, ts, id, ss);
    }

    // ───────────────────────── 入口 ─────────────────────────

    /** 一次性打印关键类的公开方法名，方便后续扩展（带宽、SINR 等） */
    private static void dumpApi() {
        for (String cn : new String[]{"android.telephony.CellIdentityNr",
                "android.telephony.CellInfoNr",
                "android.telephony.CellSignalStrengthNr"}) {
            try {
                Class<?> c = Class.forName(cn, false, null);
                StringBuilder sb = new StringBuilder();
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (!java.lang.reflect.Modifier.isPublic(m.getModifiers())) continue;
                    if (m.getName().startsWith("access$")) continue;
                    sb.append(m.getName()).append('/').append(m.getParameterCount()).append(' ');
                }
                log("API " + c.getSimpleName() + ": " + sb);
            } catch (Throwable t) {
                log("API " + cn + " 读取失败: " + t);
            }
        }
    }

    /**
     * 绑定设置界面：载入上次的开关，并注册广播接收后续改动。
     *
     * 用动态广播而不是 XSharedPreferences —— 后者要 phone 进程去读另一个 app 的私有目录，
     * SELinux 上不稳；广播走 binder，只在本进程落盘，没有跨域读文件。
     *
     * 时序坑：handleLoadPackage 跑在 Application 创建之前，
     * ActivityThread.currentApplication() 这时还是 null，所以要等主线程跑起来再重试。
     */
    private static void bindConf() {
        if (tryBindConf()) return;
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(new BindRetry(0), 500);
    }

    /** 拿不到 Application 就隔 500ms 再试，最多 10 次 */
    static class BindRetry implements Runnable {
        private final int mTries;

        BindRetry(int tries) {
            mTries = tries;
        }

        @Override
        public void run() {
            if (tryBindConf()) return;
            if (mTries >= 10) {
                log("配置：始终拿不到 Application，用默认值");
                return;
            }
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(new BindRetry(mTries + 1), 500);
        }
    }

    private static boolean tryBindConf() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread", false, null);
            android.app.Application app =
                    (android.app.Application) at.getMethod("currentApplication").invoke(null);
            if (app == null) return false;

            Conf.bind(app.getFilesDir());

            android.content.IntentFilter f = new android.content.IntentFilter();
            f.addAction(Conf.ACTION);
            f.addAction(Conf.ACTION_STATUS);
            f.addAction(Conf.ACTION_RESTART);
            /* 广播来自设置界面（另一个 uid），必须 EXPORTED 才收得到 */
            try {
                app.registerReceiver(new PhoneReceiver(), f,
                        android.content.Context.RECEIVER_EXPORTED);
            } catch (Throwable t) {
                app.registerReceiver(new PhoneReceiver(), f);
            }
            log("配置：已载入 " + Conf.encode().replace('\n', ' '));
            syncCelld();
            return true;
        } catch (Throwable t) {
            log("配置绑定失败: " + t);
            return false;
        }
    }

    /**
     * 通知 celld 暂停/恢复 DCI 订阅。
     *
     * 关掉注入之后模块就不再读 socket 了，但 celld 会一直收包解包；
     * 让它退订 DCI，基带侧也就不再往上传日志。'r' 恢复。
     */
    private static void syncCelld() {
        android.net.LocalSocket s = null;
        try {
            s = new android.net.LocalSocket();
            s.connect(new android.net.LocalSocketAddress(
                    SOCK_NAME, android.net.LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(500);
            s.getOutputStream().write(Conf.celld ? 'r' : 'p');
            s.getOutputStream().flush();
            log("celld 数据通道: " + (Conf.celld ? "恢复" : "暂停"));
        } catch (Throwable t) {
            diagOnce("通知 celld 失败: " + t);
        } finally {
            if (s != null) try { s.close(); } catch (Throwable ignore) { }
        }
    }

    /** 收到设置界面的请求：改配置 / 问状态 / 重启自己 */
    static class PhoneReceiver extends android.content.BroadcastReceiver {
        @Override
        public void onReceive(android.content.Context ctx, android.content.Intent in) {
            if (in == null) return;
            String a = in.getAction();

            if (Conf.ACTION.equals(a)) {
                boolean before = Conf.celld;
                Conf.apply(in);
                log("配置已更新 " + Conf.encode().replace('\n', ' '));
                if (before != Conf.celld) syncCelld();
                return;
            }

            if (Conf.ACTION_STATUS.equals(a)) {
                reply();
                return;
            }

            if (Conf.ACTION_RESTART.equals(a)) {
                /* 设置页发的是有序广播，这里先把结果码置 1 ——
                 * 表示"模块确实收到了"，它据此判断要不要退到 root 方案。 */
                setResultCode(1);
                log("收到重启请求，1 秒后退出");
                new Thread(new Killer()).start();
            }
        }

        /** 有序广播的应答：证明模块确实活在这个进程里，并带上运行状态 */
        private void reply() {
            try {
                android.os.Bundle b = new android.os.Bundle();
                b.putBoolean(Conf.K_ALIVE, true);
                b.putBoolean(Conf.K_CELDD, Conf.celld);
                b.putBoolean(Conf.K_INJECT, Conf.inject);
                b.putBoolean(Conf.K_PLMN, Conf.plmn);
                b.putBoolean(Conf.K_DERIVE, Conf.derive);
                b.putBoolean(Conf.K_VERBOSE, Conf.verbose);
                b.putString(Conf.K_CHANNEL, sChannel == null ? "未连接" : sChannel);
                b.putString(Conf.K_SNAPSHOT,
                        sLastText == null ? "（还没读到快照）" : sLastText);
                b.putString(Conf.K_LOG, logDump());
                setResultExtras(b);
                setResultCode(1);
            } catch (Throwable t) {
                log("状态应答失败: " + t);
            }
        }
    }

    /**
     * 让 phone 进程自己退出。com.android.phone 是 persistent 应用，
     * 被 kill 后系统会立刻重新拉起，比重启手机快得多。
     */
    static class Killer implements Runnable {
        @Override
        public void run() {
            try {
                Thread.sleep(1000);
            } catch (Throwable ignore) { }
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    /** 本模块自己的包名：把自己也加进作用域，用来确认"LSPosed 里已启用" */
    private static final String SELF_PKG = "devnx.qnr.neighbor";

    /** 设置页用它判断模块是否真的被 LSPosed 加载过（跨 ClassLoader 用系统属性传） */
    public static final String PROP_LOADED = "qnr.module.loaded";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        /* 被注入到设置页自己的进程：只留一个标记，别做任何 hook。
         * 用 System 属性而不是静态字段 —— LSPosed 和宿主用的是两个 ClassLoader，
         * 静态字段互相看不见，System 属性是整个进程共享的。 */
        if (SELF_PKG.equals(lp.packageName)) {
            System.setProperty(PROP_LOADED, "1");
            log("模块已加载到设置页进程（状态自检用）");
            return;
        }
        if (!"com.android.phone".equals(lp.packageName)) return;

        log("==== 模块已加载 process=" + lp.processName);

        bindConf();

        try {
            Class<?> phone = Class.forName("com.android.internal.telephony.Phone", false, null);
            XposedBridge.hookAllMethods(phone, "getAllCellInfo", new Injector("query"));
            log("已挂钩 Phone.getAllCellInfo（同步查询路径）");

            XposedBridge.hookAllMethods(phone, "notifyCellInfo", new NotifyInjector());
            log("已挂钩 Phone.notifyCellInfo（onCellInfoChanged 推送路径）");

            /* 只观测不注入 —— 应答会在 handleMessage 那一层被换成带邻区的列表 */
            XposedBridge.hookAllMethods(phone, "requestCellInfoUpdate", new UpdateProbe());
            log("已挂钩 Phone.requestCellInfoUpdate（仅观测）");

            Class<?> sst = Class.forName(
                    "com.android.internal.telephony.ServiceStateTracker", false, null);
            XposedBridge.hookAllMethods(sst, "handleMessage", new SourceInjector());
            log("已挂钩 ServiceStateTracker.handleMessage（源头注入）");

            dumpApi();
        } catch (Throwable t) {
            log("挂钩失败: " + t);
        }
    }
}
