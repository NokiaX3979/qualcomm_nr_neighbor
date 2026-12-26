# QNR Neighbor

**把基带实测的 5G 邻区注入 Android 的 `CellInfo`，让普通应用也能看到邻区。**

Android 的 `getAllCellInfo()` 只返回服务小区和网络主动下发的邻区，而高通基带的测量数据库里其实有完整的邻区列表（PCI / ARFCN / RSRP / RSRQ / SSB）。这个模块通过 root 守护进程把那份数据读出来，再以 LSPosed 模块的形式注入回框架，于是 CellMapper、NetMonitor、Cellular-Pro 这类应用就能显示 5G 邻区了。
注：大部分工作由AI (DeepSeek)完成，非本人手写代码

---

## ⚠️ 兼容性（先看这个）

| 项目 | 要求 |
|---|---|
| root | **必须**。KernelSU / Magisk 均可 |
| LSPosed | **必须**。作用域需勾选 `com.android.phone` |
| 平台 | **仅高通**。DCI / `0xB97F` 是高通专有日志，MTK / 三星等不适用 |
| 架构 | **仅 arm64**（`aarch64`） |
| Android | 11 及以上（minSdk 30） |
| 包名 | 依赖 `com.android.phone` 这个包名，深度定制 ROM 可能不同 |
| 已验证机型 | MEIZU 21 Pro - 骁龙 X75（布局版本 `0x2000a`） |

> **其它机型/固件很可能装上没反应**：`0xB97F` 的位布局随固件版本变化，本仓库只实现了 `0x2000a` 一种。遇到新版本需要在 `daemon/celld.c` 的 `LAYOUTS[]` 里补表。

---

## 工作原理

```
┌──────────────────────────────────────────────┐
│ 基带（骁龙 X75）                              │
│   DCI 只读订阅，不切模式、不碰射频              │
└───────────────────┬──────────────────────────┘
                    │ libdiag.so / /dev/mhi_*_pipe_4
                    ▼
┌──────────────────────────────────────────────┐
│ celld（root 守护进程）                        │
│   订阅 9 个日志码，解 0xB97F 测量库            │
│   按 (订阅, ARFCN, PCI) 聚合，取最强波束       │
└───────────────────┬──────────────────────────┘
                    │ 抽象 socket @qnrnb（文本快照，零磁盘 I/O）
                    ▼
┌──────────────────────────────────────────────┐
│ LSPosed 模块（注入在 com.android.phone 里）    │
│   3 个 hook 点 + 全部开关                      │
└───────────────────┬──────────────────────────┘
                    │
                    ▼
┌──────────────────────────────────────────────┐
│ 系统框架 CellInfo 列表 → 普通 App             │
│   CellMapper · NetMonitor · Cellular-Pro     │
└──────────────────────────────────────────────┘
```

**三个 hook 点共用同一份数据源**，所以开关加在模块层就覆盖全部出口：

| Hook | 作用 |
|---|---|
| `ServiceStateTracker.handleMessage` | 源头注入，框架更新测量结果时就带上邻区 |
| `Phone.getAllCellInfo` | 同步查询路径 |
| `Phone.notifyCellInfo` | 推送路径（`onCellInfoChanged`） |

### 订阅的日志码

| 码 | 内容 | 用途 |
|---|---|---|
| `0xB97F` | NR 测量数据库 | **邻区来源**（PCI / ARFCN / SSB / RSRP / RSRQ） |
| `0xB96A` | NR ML1 波束测量 | 邻区 SS-SINR（仅部分机型有） |
| `0xB8D8` / `0xB8DD` | 服务小区 SNR | 诊断 |
| `0xB8A7` | MAC CSF 报告 | RI / CQI |
| `0xB883` / `0xB887` | RRC / 状态 | 诊断 |
| `0xB821` | NR RRC OTA | 服务小区 PCI / ARFCN |
| `0xB823` | NR 服务小区 | 诊断 |

### 快照格式（`@qnrnb`）

```
#srv <sub> <arfcn> <pci> <valid>      每个有 NR 测量的订阅一行
#dbg ...  #subs ...  #codes ...       诊断行
<arfcn> <pci> <ssb> <rsrp> <rsrq> <serving> <band> <sub> [sinr]
```

`sub` 是 DCI 扩展头里的订阅号（**1-based**），模块据此只把邻区给对应的那张卡。

---

## 安装

1. **安装 APK**（从 Releases 下载，或自己构建，见下文）
2. **LSPosed** 里启用本模块，作用域勾选：
   - `com.android.phone`（**必须**）
   - `devnx.qnr.neighbor`（可选；勾了之后设置页能直接显示"已启用"）
3. **打开桌面图标**进入设置页，授予 root
   - 应用会自动把内置的 `celld` 释放到 `/data/local/tmp/celld` 并启动
4. 如果状态显示"未劫持"，点页面上的 **「重启 com.android.phone」**

> 不需要重启手机。改完作用域重启目标应用即可。

---

## 设置页

### 运行状态

| 状态 | 判据 |
|---|---|
| root 权限 | `su -c id` 是否返回 `uid=0`(是否给予root权限) |
| 模块已启用 | 模块是否被 LSPosed 加载进可见进程 |
| 已劫持 com.android.phone | phone 进程是否应答状态广播 |
| celld 守护进程 | `pidof celld` 是否有结果 |

### 开关

```
启用 celld 数据通道        关 → 下面全部禁用
  └─ 启用邻区注入          关 → 下面两个禁用
       ├─ 继承主小区的 PLMN
       └─ 推导邻区 NCI
详细日志                  独立，始终可改
```

- **启用 celld 数据通道**：关掉时 celld 会退订 DCI，基带不再上传测量日志（省电）
- **继承主小区的 PLMN**：邻区填入服务小区的 MCC/MNC，多数应用按它归档
- **推导邻区 NCI**：⚠️ 见下方「已知限制」
- **详细日志**：记录每一次注入调用

### 按钮功能

- **重启 com.android.phone**：让com.android.phone来生效hook（有序广播，模块收到后 `killProcess`）；模块没加载时退到 root `killall`；都没有则提示失败
- **部署 / 启动 celld**：手动重新释放并启动守护进程

### 日志窗口

底部实时显示 celld 的快照与最近 80 条日志（注入端环形缓冲，经状态广播回传）。

---

## 已知限制

- **邻区的 NCI / TAC 拿不到**。UE 只测邻区 SSB，不读邻区 SIB1。我们填 `Long.MAX_VALUE` 留空，代价是 **CellMapper 会把邻区标成 NSA**（它的 SA/NSA 判定只看 NCI 是否有效）。
  - 打开「推导邻区 NCI」可让 CellMapper 显示 SA，但那是按"同 gNB"假设编出来的假数据，**CellMapper 会把它当真实小区 ID 上传**。默认关闭。
- **邻区 SS-SINR 在 X75 上拿不到**。`0xB96A` 在这台机器上一个包都不来；`0xB8D8` 只有服务小区。管线已就绪（解出就填，没有就留空）。
- **TA 对邻区没有意义**，且本机 RIL 连服务小区的 TA 都没上报。
- **同 PCI 多波束按最大值聚合**（取 SS-RSRP 最强的波束，RSRQ 跟着同一条波束）。这是 3GPP 定义的小区级口径，不是平均。
- **双卡**：按订阅号分别注入，互不串卡。但 DSDS 下非数据卡的邻区测量会被基带压制，可能时有时无。
- **重启手机后 celld 不会自动起来**，需要打开一次设置页（暂未实现开机自启）。

---

## 构建

### 1. 守护进程 celld

需要 Android NDK（r27 实测可用）：

```bash
cd daemon
"$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android30-clang" \
    -O2 -Wall -o celld celld.c -ldl
```

### 2. 模块 APK

需要 build-tools 34、`android.jar`（API 34）、JDK：

```bash
cd module
# 先按自己的路径改 build.sh 顶部的 BT / AJ / D8JAR / SIGNJAR
./build.sh
# 产物：build/qnr-neighbor.apk
```

`build.sh` 会自动把 `../daemon/celld` 拷进 `assets/` 再打包。**注意必须在 `aapt2 link` 之前拷**，否则打不进去。

首次构建会自动生成调试密钥 `build/qnr.keystore`（不随仓库分发）。

---

## 目录结构

```
module/            LSPosed 模块（Java，无 Gradle，手工 aapt2 + d8 构建）
  src/devnx/qnr/neighbor/
    Hook.java            注入逻辑（3 个 hook 点、快照解析、配置）
    Conf.java            配置项与广播协议
    SettingsActivity.java 设置页（程序化布局，无 layout.xml）
  res/                   图标、作用域声明
  assets/xposed_init     模块入口类
  build.sh

daemon/            root 守护进程（C，无依赖）
  celld.c               DCI 订阅、0xB97F 解码、快照输出

probe/             开发期探针（可选）
  CellQuery.java        以应用视角打印 getAllCellInfo 结果
  ApiDump.java          反射打印 telephony 类的方法表
```

---

## 致谢

- [`qcom-band-menu`](https://github.com/Fronsipswu/qcom-band-menu)（GPL-3.0）—— `0xB97F` 的位布局与 DCI 订阅方式参考自该项目，本项目的 GPL-3.0 许可也由此而来。
- LSPosed 框架与社区文档。

## 许可

GPL-3.0。详见 `LICENSE`。
