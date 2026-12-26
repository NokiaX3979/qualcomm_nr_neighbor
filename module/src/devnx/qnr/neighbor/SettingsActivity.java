package devnx.qnr.neighbor;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 模块设置界面。
 *
 * 结构：
 *   状态区   注入端是否在 com.android.phone 里活着（红/绿两行）
 *   开关区   注入总开关 + 两个子开关（受总开关约束）+ 详细日志（独立）
 *   操作     重启 com.android.phone
 *   日志窗口 注入端环形缓冲的最近日志 + 最近一次快照
 *   页脚     版本号与署名
 *
 * 状态靠有序广播问注入端要：它在 resultExtras 里回，收不到就是没激活。
 * 为什么这样判 —— 模块被禁用、或作用域没勾 com.android.phone，
 * 从应用侧看到的现象完全一样：没有任何人应答。
 */
public class SettingsActivity extends Activity {

    private static final String PREFS = "qnr";
    private static final long POLL_MS = 1500;

    private static final int RED = 0xFFE5484D;
    private static final int GREEN = 0xFF2FA36B;
    private static final int ACCENT = 0xFF4C8DF6;

    private SharedPreferences mPrefs;

    private TextView mRootState;
    private TextView mModuleState;
    private TextView mScopeState;
    private TextView mCelldState;
    private TextView mHint;

    private Switch mSwCelld;
    private Switch mSwInject;
    private Switch mSwPlmn;
    private Switch mSwDerive;
    private Switch mSwVerbose;

    private TextView mChannel;
    private TextView mLog;

    /** 程序化改开关时置位，避免反过来又发一次广播 */
    private boolean mSyncing;
    /** 注入端是否应答过（= 已劫持 com.android.phone） */
    private boolean mAlive;

    /** 模块是否被加载进本应用进程（= LSPosed 里确实勾了启用） */
    private boolean mSelfLoaded;

    private static final int ROOT_UNKNOWN = 0;
    private static final int ROOT_YES = 1;
    private static final int ROOT_NO = 2;
    /** root 权限探测结果 */
    private int mRoot = ROOT_UNKNOWN;

    private static final int CELLD_UNKNOWN = 0;
    private static final int CELLD_RUNNING = 1;
    private static final int CELLD_STOPPED = 2;
    private static final int CELLD_BUSY = 3;
    /** 守护进程状态 */
    private int mCelld = CELLD_UNKNOWN;
    /** 自动部署只尝试一次，避免每次轮询都跑一遍 su */
    private boolean mAutoDeployTried;


    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Poll mPoll = new Poll(this);

    /** 定时问状态。命名静态类，d8 对匿名内部类会内部 NPE */
    private static final class Poll implements Runnable {
        private final SettingsActivity mAct;

        Poll(SettingsActivity act) {
            mAct = act;
        }

        @Override
        public void run() {
            mAct.askStatus();
            mAct.mHandler.postDelayed(this, POLL_MS);
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        mPrefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        /* 底部多留一截：不然页脚会被系统导航栏压住 */
        root.setPadding(pad, pad, pad, dp(56));
        sv.setClipToPadding(false);
        sv.addView(root);
        setContentView(sv);

        buildStatus(root);
        buildSwitches(root);
        buildActions(root);
        buildLog(root);
        buildFooter(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mHandler.post(mPoll);
        if (mRoot == ROOT_UNKNOWN) probeRoot();
    }

    /**
     * 探一次 root：跑 `su -c id` 看输出里有没有 uid=0。
     * 首次会弹授权框，所以放后台线程，结果回主线程再更新那一行。
     */
    private void probeRoot() {
        new Thread(new RootProbe(this)).start();
    }

    private static final class RootProbe implements Runnable {
        private final SettingsActivity mAct;

        RootProbe(SettingsActivity act) {
            mAct = act;
        }

        @Override
        public void run() {
            boolean ok = false;
            Process p = null;
            try {
                p = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()));
                String line = br.readLine();
                ok = line != null && line.contains("uid=0");
                p.waitFor();
            } catch (Throwable ignore) {
            } finally {
                if (p != null) try { p.destroy(); } catch (Throwable ignore) { }
            }
            mAct.mHandler.post(new RootResult(mAct, ok));
        }
    }

    private static final class RootResult implements Runnable {
        private final SettingsActivity mAct;
        private final boolean mOk;

        RootResult(SettingsActivity act, boolean ok) {
            mAct = act;
            mOk = ok;
        }

        @Override
        public void run() {
            mAct.mRoot = mOk ? ROOT_YES : ROOT_NO;
            mAct.setState();
            /* 有 root 就顺手把 celld 拉起来，只在本次进程里试一次 */
            if (mOk && !mAct.mAutoDeployTried) {
                mAct.mAutoDeployTried = true;
                mAct.deployCelld();
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        mHandler.removeCallbacks(mPoll);
    }

    // ───────────────────────── 状态区 ─────────────────────────

    private void buildStatus(LinearLayout root) {
        mRootState = addStatusRow(root, "root 权限");
        mModuleState = addStatusRow(root, "模块已启用");
        mScopeState = addStatusRow(root, "已劫持 com.android.phone");
        mCelldState = addStatusRow(root, "celld 守护进程");
        mHint = addBody(root, "");
        setState();
    }

    private TextView addStatusRow(LinearLayout root, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        row.addView(t, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView v = new TextView(this);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(v);

        root.addView(row);
        return v;
    }

    /**
     * 三行分别判，互不代替：
     *   root 权限   —— 能执行 su，模块没劫持时靠它兜底重启
     *   模块已启用  —— 模块被 LSPosed 加载进了某个我们看得见的进程
     *   已劫持      —— 只有 com.android.phone 应答才能证明
     *
     * LSPosed 勾选"启用"不等于"已加载"：目标进程不重启就不会注入。
     * 所以"模块已启用"绿而"已劫持"红，就说明只差一次重启。
     */
    private void setState() {
        if (mRoot == ROOT_YES) {
            mRootState.setText("已授予");
            mRootState.setTextColor(GREEN);
        } else if (mRoot == ROOT_NO) {
            mRootState.setText("未授予");
            mRootState.setTextColor(RED);
        } else {
            mRootState.setText("检测中…");
            mRootState.setTextColor(0xFF9AA0A6);
        }

        boolean mod = mSelfLoaded || mAlive;
        mModuleState.setText(mod ? "已启用" : "未启用");
        mModuleState.setTextColor(mod ? GREEN : RED);

        mScopeState.setText(mAlive ? "已劫持" : "未劫持");
        mScopeState.setTextColor(mAlive ? GREEN : RED);

        if (mCelld == CELLD_RUNNING) {
            mCelldState.setText("运行中");
            mCelldState.setTextColor(GREEN);
        } else if (mCelld == CELLD_STOPPED) {
            mCelldState.setText("未运行");
            mCelldState.setTextColor(RED);
        } else if (mCelld == CELLD_BUSY) {
            mCelldState.setText("部署中…");
            mCelldState.setTextColor(0xFF9AA0A6);
        } else {
            mCelldState.setText("检测中…");
            mCelldState.setTextColor(0xFF9AA0A6);
        }

        if (mAlive) {
            mHint.setText("注入端在线，改动即时生效。");
            mHint.setTextColor(GREEN);
        } else if (mod) {
            mHint.setText("模块已启用，但 com.android.phone 里还没加载。"
                    + "点下面的「重启 com.android.phone」即可，不用重启手机。");
            mHint.setTextColor(RED);
        } else {
            mHint.setText("未检测到模块。请到 LSPosed 里确认：\n"
                    + "① 本模块已勾选启用；② 作用域里勾了 com.android.phone。"
                    + "\n（把本应用也加进作用域，这里就能直接看到启用状态）");
            mHint.setTextColor(RED);
        }
    }

    // ───────────────────────── 开关区 ─────────────────────────

    private void buildSwitches(LinearLayout root) {
        addGap(root, 16);
        addDivider(root);
        addGap(root, 8);

        mSwCelld = addSwitch(root, Conf.K_CELDD, "启用 celld 数据通道",
                "关掉后 celld 退订 DCI，基带不再上传测量日志（省电，但拿不到邻区）", true);
        mSwInject = addSwitch(root, Conf.K_INJECT, "启用邻区注入",
                "关掉后恢复系统原样，只有服务小区", true);
        mSwPlmn = addSwitch(root, Conf.K_PLMN, "继承主小区的 PLMN",
                "邻区填入服务小区的 MCC/MNC，多数应用按它归档", true);
        mSwDerive = addSwitch(root, Conf.K_DERIVE, "推导邻区 NCI",
                "按“同 gNB”假设编造 NCI。CellMapper 靠 NCI 判 SA/NSA，"
                        + "关着会把邻区标成 NSA；开着会显示 SA，但 CellMapper 会把这个假小区 ID"
                        + "上传到公开数据库。", false);

        addGap(root, 8);
        addDivider(root);
        addGap(root, 8);

        mSwVerbose = addSwitch(root, Conf.K_VERBOSE, "详细日志",
                "记录每一次注入调用，不受上面的开关影响", false);
    }

    private Switch addSwitch(LinearLayout root, final String key, String title,
                             String desc, boolean def) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, dp(12));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        texts.addView(t);
        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        d.setAlpha(0.6f);
        d.setLineSpacing(dp(3), 1f);
        texts.addView(d);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(mPrefs.getBoolean(key, def));
        styleSwitch(sw);
        sw.setOnCheckedChangeListener(new Toggle(this, key));
        row.addView(sw);
        sw.setTag(row);          /* 变灰时整行一起暗，光暗开关不够明显 */

        root.addView(row);
        return sw;
    }

    /**
     * 显式指定配色。默认的 Switch 轨道在深色主题下几乎是背景色，
     * 看起来只剩一个灰点，分不清开还是关。
     */
    private void styleSwitch(Switch sw) {
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{},
        };
        sw.setThumbTintList(new ColorStateList(states, new int[]{ACCENT, 0xFF8A8A8E}));
        sw.setTrackTintList(new ColorStateList(states, new int[]{0x804C8DF6, 0x33808080}));
    }

    /** 命名静态类，避免匿名内部类（d8 处理匿名类时踩过坑） */
    private static final class Toggle implements CompoundButton.OnCheckedChangeListener {
        private final SettingsActivity mAct;
        private final String mKey;

        Toggle(SettingsActivity act, String key) {
            mAct = act;
            mKey = key;
        }

        @Override
        public void onCheckedChanged(CompoundButton button, boolean checked) {
            if (mAct.mSyncing) return;
            mAct.mPrefs.edit().putBoolean(mKey, checked).apply();
            mAct.sendConf();
            mAct.applyEnabled();
        }
    }

    /**
     * 总开关没激活就不能动；总开关关着，子开关也不能动。
     * 详细日志独立，始终可改。
     */
    private void applyEnabled() {
        mSyncing = true;
        try {
            /* 一级：模块没活，celld 开关也不能动 */
            if (!mAlive) mSwCelld.setChecked(false);
            dim(mSwCelld, mAlive);

            /* 二级：celld 关掉就没有数据源，注入开关强制关闭且不可选 */
            boolean celldOn = mAlive && mSwCelld.isChecked();
            if (!celldOn) mSwInject.setChecked(false);
            dim(mSwInject, celldOn);

            /* 三级：注入关掉，两个子开关不可动 */
            boolean on = celldOn && mSwInject.isChecked();
            dim(mSwPlmn, on);
            dim(mSwDerive, on);

            dim(mSwVerbose, true);
        } finally {
            mSyncing = false;
        }
    }

    /** 禁用时把整行（标题 + 说明 + 开关）一起调暗，只暗开关在深色主题下看不出来 */
    private void dim(Switch sw, boolean on) {
        sw.setEnabled(on);
        Object tag = sw.getTag();
        if (tag instanceof View) ((View) tag).setAlpha(on ? 1f : 0.38f);
    }

    // ───────────────────────── 操作 ─────────────────────────

    private void buildActions(LinearLayout root) {
        addGap(root, 16);

        Button restart = new Button(this);
        restart.setText("重启 com.android.phone");
        restart.setAllCaps(false);
        restart.setOnClickListener(new Restarter(this));
        root.addView(restart, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        Button deploy = new Button(this);
        deploy.setText("部署 / 启动 celld");
        deploy.setAllCaps(false);
        deploy.setOnClickListener(new DeployClick(this));
        root.addView(deploy, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private static final class DeployClick implements View.OnClickListener {
        private final SettingsActivity mAct;

        DeployClick(SettingsActivity act) {
            mAct = act;
        }

        @Override
        public void onClick(View v) {
            if (mAct.mRoot != ROOT_YES) {
                Toast.makeText(mAct, "需要 root 权限才能部署 celld", Toast.LENGTH_SHORT).show();
                return;
            }
            mAct.deployCelld();
        }
    }

    // ───────────────────────── celld 部署 ─────────────────────────

    /**
     * 把 assets 里的 celld 释放出来并以 root 启动。
     *
     * 路径：assets → 应用私有 cache → root 拷到 /data/local/tmp → setsid 启动。
     * 不能直接写 /data/local/tmp（SELinux 不让 untrusted_app 写 shell_data_file），
     * 所以必须借 su 的手拷一次。
     */
    private void deployCelld() {
        mCelld = CELLD_BUSY;
        setState();
        new Thread(new Deployer(this)).start();
    }

    private static final class Deployer implements Runnable {
        private final SettingsActivity mAct;

        Deployer(SettingsActivity act) {
            mAct = act;
        }

        @Override
        public void run() {
            boolean ok = false;
            String why = "";
            try {
                /* 已经在跑就不动它，避免把数据通道打断 */
                if (Sh.run("pidof celld").trim().length() > 0) {
                    ok = true;
                } else {
                    java.io.File f = new java.io.File(mAct.getCacheDir(), "celld");
                    copyAsset(mAct, "celld", f);
                    f.setReadable(true, false);
                    f.setExecutable(true, false);

                    Sh.run("cp '" + f.getAbsolutePath()
                            + "' /data/local/tmp/celld && chmod 755 /data/local/tmp/celld");
                    Sh.run("setsid /data/local/tmp/celld > /dev/null 2>&1 &");
                    Thread.sleep(1500);
                    ok = Sh.run("pidof celld").trim().length() > 0;
                    if (!ok) why = "启动后没找到进程";
                }
            } catch (Throwable t) {
                why = String.valueOf(t);
            }
            mAct.mHandler.post(new DeployResult(mAct, ok, why));
        }

        private void copyAsset(android.content.Context ctx, String name, java.io.File dst)
                throws java.io.IOException {
            java.io.InputStream in = ctx.getAssets().open(name);
            java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                try { in.close(); } catch (Throwable ignore) { }
                try { out.close(); } catch (Throwable ignore) { }
            }
        }
    }

    private static final class DeployResult implements Runnable {
        private final SettingsActivity mAct;
        private final boolean mOk;
        private final String mWhy;

        DeployResult(SettingsActivity act, boolean ok, String why) {
            mAct = act;
            mOk = ok;
            mWhy = why;
        }

        @Override
        public void run() {
            mAct.mCelld = mOk ? CELLD_RUNNING : CELLD_STOPPED;
            mAct.setState();
            Toast.makeText(mAct, mOk ? "celld 已运行" : "celld 启动失败：" + mWhy,
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** 跑一条 su 命令，返回 stdout */
    static final class Sh {
        private Sh() { }

        static String run(String cmd) {
            Process p = null;
            try {
                p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
                p.waitFor();
                return sb.toString();
            } catch (Throwable t) {
                return "";
            } finally {
                if (p != null) try { p.destroy(); } catch (Throwable ignore) { }
            }
        }
    }

    /**
     * 重启 com.android.phone：先走原方案（模块自杀），失败再退到 root。
     *
     * 自杀走有序广播，模块收到会把结果码置 1；收不到说明模块没加载，
     * 这时只能靠 root。
     */
    private static final class Restarter implements View.OnClickListener {
        private final SettingsActivity mAct;

        Restarter(SettingsActivity act) {
            mAct = act;
        }

        @Override
        public void onClick(View v) {
            Intent i = new Intent(Conf.ACTION_RESTART);
            i.setPackage("com.android.phone");
            try {
                mAct.sendOrderedBroadcast(i, null, new KillReply(mAct),
                        mAct.mHandler, 0, null, null);
            } catch (Throwable t) {
                mAct.fallBackToRoot();
            }
        }
    }

    /** 有序广播回执：结果码 1 = 模块收到了，会自己退出 */
    private static final class KillReply extends BroadcastReceiver {
        private final SettingsActivity mAct;

        KillReply(SettingsActivity act) {
            mAct = act;
        }

        @Override
        public void onReceive(Context ctx, Intent in) {
            if (getResultCode() == 1) {
                Toast.makeText(mAct, "已通知模块重启", Toast.LENGTH_SHORT).show();
                mAct.scheduleRecheck(4000);
            } else {
                mAct.fallBackToRoot();
            }
        }
    }

    /** 模块没响应：用 root 杀掉 phone 进程 */
    private void fallBackToRoot() {
        if (mRoot != ROOT_YES) {
            Toast.makeText(this, "重启失败：模块未劫持，也没有 root 权限",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new Thread(new RootKill(this)).start();
    }

    private static final class RootKill implements Runnable {
        private final SettingsActivity mAct;

        RootKill(SettingsActivity act) {
            mAct = act;
        }

        @Override
        public void run() {
            boolean ok = false;
            Process p = null;
            try {
                p = Runtime.getRuntime().exec(
                        new String[]{"su", "-c", "killall com.android.phone"});
                ok = p.waitFor() == 0;
            } catch (Throwable ignore) {
            } finally {
                if (p != null) try { p.destroy(); } catch (Throwable ignore) { }
            }
            mAct.mHandler.post(new KillResult(mAct, ok));
        }
    }

    private static final class KillResult implements Runnable {
        private final SettingsActivity mAct;
        private final boolean mOk;

        KillResult(SettingsActivity act, boolean ok) {
            mAct = act;
            mOk = ok;
        }

        @Override
        public void run() {
            Toast.makeText(mAct, mOk ? "已通过 root 重启" : "重启失败：su 执行失败",
                    Toast.LENGTH_SHORT).show();
            if (mOk) mAct.scheduleRecheck(4000);
        }
    }

    private void scheduleRecheck(long delayMs) {
        mHandler.removeCallbacks(mPoll);
        mHandler.postDelayed(mPoll, delayMs);
    }

    // ───────────────────────── 日志窗口 ─────────────────────────

    private void buildLog(LinearLayout root) {
        addGap(root, 24);
        addDivider(root);
        addGap(root, 12);

        TextView h = new TextView(this);
        h.setText("运行状态");
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        root.addView(h);

        mChannel = addBody(root, "数据通道：—");

        mLog = new TextView(this);
        mLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mLog.setTypeface(Typeface.MONOSPACE);
        mLog.setText("（等待注入端应答…）");
        mLog.setAlpha(0.85f);
        mLog.setPadding(dp(12), dp(10), dp(12), dp(10));
        mLog.setLineSpacing(dp(3), 1f);
        mLog.setMovementMethod(new ScrollingMovementMethod());
        /* 只读日志窗口，别抢焦点 */
        mLog.setFocusable(false);
        mLog.setBackgroundColor(0x22808080);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(200));
        lp.topMargin = dp(8);
        root.addView(mLog, lp);
    }

    // ───────────────────────── 页脚 ─────────────────────────

    private void buildFooter(LinearLayout root) {
        addGap(root, 20);

        TextView t = new TextView(this);
        t.setText("QNR Neighbor " + version() + "  - 骁龙 5G 邻区显示\n"
                + "NokiaX @2026 made by Deepseek-V4.1-Flash");
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setAlpha(0.45f);
        t.setLineSpacing(dp(4), 1f);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(t, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private String version() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    // ───────────────────────── 收发 ─────────────────────────

    private void sendConf() {
        Intent i = new Intent(Conf.ACTION);
        i.setPackage("com.android.phone");
        i.putExtra(Conf.K_CELDD, mPrefs.getBoolean(Conf.K_CELDD, true));
        i.putExtra(Conf.K_INJECT, mPrefs.getBoolean(Conf.K_INJECT, true));
        i.putExtra(Conf.K_PLMN, mPrefs.getBoolean(Conf.K_PLMN, true));
        i.putExtra(Conf.K_DERIVE, mPrefs.getBoolean(Conf.K_DERIVE, false));
        i.putExtra(Conf.K_VERBOSE, mPrefs.getBoolean(Conf.K_VERBOSE, false));
        sendBroadcast(i);
    }

    /** 有序广播问状态，注入端在 resultExtras 里回；没人应答就说明没激活 */
    private void askStatus() {
        Intent i = new Intent(Conf.ACTION_STATUS);
        i.setPackage("com.android.phone");
        try {
            sendOrderedBroadcast(i, null, new Reply(this), mHandler, 0, null, null);
        } catch (Throwable t) {
            onReply(null);
        }
    }

    private static final class Reply extends BroadcastReceiver {
        private final SettingsActivity mAct;

        Reply(SettingsActivity act) {
            mAct = act;
        }

        @Override
        public void onReceive(Context ctx, Intent in) {
            mAct.onReply(getResultExtras(false));
        }
    }

    private void onReply(Bundle b) {
        mAlive = b != null && b.getBoolean(Conf.K_ALIVE, false);
        mSelfLoaded = "1".equals(System.getProperty("qnr.module.loaded"));
        setState();

        mSyncing = true;
        try {
            if (mAlive) {
                mSwCelld.setChecked(b.getBoolean(Conf.K_CELDD,
                        mPrefs.getBoolean(Conf.K_CELDD, true)));
                mSwInject.setChecked(b.getBoolean(Conf.K_INJECT,
                        mPrefs.getBoolean(Conf.K_INJECT, true)));
                mSwPlmn.setChecked(b.getBoolean(Conf.K_PLMN,
                        mPrefs.getBoolean(Conf.K_PLMN, true)));
                mSwDerive.setChecked(b.getBoolean(Conf.K_DERIVE,
                        mPrefs.getBoolean(Conf.K_DERIVE, false)));
                mSwVerbose.setChecked(b.getBoolean(Conf.K_VERBOSE,
                        mPrefs.getBoolean(Conf.K_VERBOSE, false)));
            }
        } finally {
            mSyncing = false;
        }
        applyEnabled();

        if (!mAlive) {
            mChannel.setText("数据通道：—");
            mLog.setText("（等待注入端应答…）");
            return;
        }

        mChannel.setText("数据通道：" + b.getString(Conf.K_CHANNEL, "—"));
        String snap = b.getString(Conf.K_SNAPSHOT, "");
        String lg = b.getString(Conf.K_LOG, "");
        mLog.setText("── 快照 ──\n" + snap + "\n── 日志 ──\n" + lg);
    }

    // ───────────────────────── 小工具 ─────────────────────────

    private TextView addBody(LinearLayout root, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setAlpha(0.7f);
        t.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        root.addView(t, lp);
        return t;
    }

    private void addGap(LinearLayout root, int d) {
        LinearLayout v = new LinearLayout(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(d)));
        root.addView(v);
    }

    private void addDivider(LinearLayout root) {
        LinearLayout v = new LinearLayout(this);
        v.setBackgroundColor(0x22808080);
        root.addView(v, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
