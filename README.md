# 车机蓝牙接管（CarBtTakeover）

在已 root 的安卓车机上，把蓝牙从厂家蓝牙栈切换到 Android 原生蓝牙（或切回去），并分别控制两边的开关。

车型适配全部写在 JSON 配置里，按**分类（品牌）→ 车型**两级组织。内置吉利 GKUI19，其他车机写一个 JSON 就能加进来，不用改代码。

> 参考了“蓝牙管理 v2.0”（com.binyue.btfix）的实现原理，代码是重新写的，并修掉了原版几个问题（见下文）。

## 功能

- 自动识别车型，或在分类列表里手动选择
- 一键切到原生蓝牙 / 切回厂家蓝牙（带分步确认、重试、失败中止）
- 厂家蓝牙开关、原生蓝牙开关分开控制，状态分开显示（不用一个值代替全部）
- 状态详情：服务、进程、设备节点、framework 状态、厂家接口状态
- 分阶段日志，可导出到 `/sdcard/CarBtTakeover/logs/`
- 开机自动切换（可设目标模式、延迟）
- 车型导入：粘贴 JSON / 选文件 / 扫描 `/sdcard/CarBtTakeover/profiles/`；可导出、删除
- **通用探测**（适配没有现成配置的车）：只读扫描车机蓝牙结构 → 自动判断能不能接管 → 能的话生成草稿配置；一键导出诊断包
- **切换失败自动回滚**：切到原生失败时自动恢复厂家蓝牙，不用重启车机
- **一键抓日志**（主界面“日志”卡片 → “开始抓日志”）：操作前点开始、操作后点结束，自动用 root 录制 logcat 并附加 dmesg，存到 /sdcard/CarBtTakeover/diag/，用于排查切换或开蓝牙失败。无需手敲命令。
- **App 内蓝牙配对**（主界面“蓝牙设备”）：搜索、配对、连接音乐/通话、取消配对、设为可被发现。专为系统设置被删、无法配对的车机准备。搜索和配对只用标准 API；连接、可被发现、配对确认用隐藏接口，失败不影响搜索配对。配对确认弹窗若被删，会尝试自动确认（部分 ROM 需系统权限，可能失败，需上车实测）

## 通用探测：没有现成配置的车怎么办

主界面点“通用探测”→“开始探测”。探测只读取信息，不停服务、不改文件。会给出下面几种结论之一：

| 结论 | 含义 | 软件会做什么 |
|---|---|---|
| 共用 MTK 蓝牙芯片 | 和 GKUI 同类，厂家和原生用同一块芯片 | 生成可切换的草稿配置 |
| 独立模块 + SoC 蓝牙可能空闲 | 厂家蓝牙走串口模块，SoC 自带蓝牙没人用 | 生成“仅原生开关”草稿（不做切换，直接试开原生蓝牙） |
| 厂家蓝牙走串口 | 可能是独立模块（软件接管不了，需 USB 蓝牙），也可能是串口蓝牙芯片 | 不生成草稿，建议导出诊断包人工分析 |
| 没有原生蓝牙栈 | 固件里没有原生蓝牙 | 无法接管 |
| 原生蓝牙未被占用 | 没发现厂家占用硬件 | 生成“仅原生开关”草稿 |
| 无法判断 | 特征不明显 | 导出诊断包 |

判断的主要依据是**“哪个进程打开了哪个设备节点”**（读 `/proc/<pid>/fd`），再结合 init 服务、`/proc/devices` 主设备号、蓝牙 HAL、厂家应用包名。

目前只对 MTK 这一类生成可切换草稿，因为这条路在 GKUI 上已经验证过。其他芯片平台（高通、博通、瑞昱等）的切换方式差别很大，用猜出来的参数去停系统服务风险太高，所以先收集诊断包，有了真实数据再加对应的模板。

草稿一律标记为“未验证”，并默认开启失败自动回滚。导入前请核对 `vendor.packages`（会被禁用的应用）和 `vendor.service`（会被停止的服务）。

诊断包在 `/sdcard/CarBtTakeover/diag/`，里面有设备信息、自动分析结论、草稿配置、完整探测输出和最近日志，发给别人就能帮你写准确的配置。

## 系统与 root

- 支持 Android 4.3 ~ 5.x（minSdk 18，targetSdk 22）。同一个包即可，主题/控件已按版本自动适配。
- Root 方式在「设置 → 提权方式」里选：
  - su（默认）：常规永久 root（Magisk/SuperSU 等）。
  - mtk-su：临时 root（CVE-2020-0069），不用永久 root。把对应机型的 mtk-su 二进制放到 `/sdcard/CarBtTakeover/mtk-su`（文件名就叫 mtk-su），App 会自动拷到可执行目录并调用。重启后失效、每次操作自动重新提权；只支持 mtk-su 覆盖的那批 MTK 机型。
  两种方式对切换/探测/配对/抓日志都通用，脚本不变。

## 下载

已签名的 debug 包：[`CarBtTakeover-0.4.0-debug-signed.apk`](CarBtTakeover-0.4.0-debug-signed.apk)，支持 Android 4.3 及以上，需要 root。也可以按下面步骤自己编译。

## 编译

需要 Android Studio（自带 JDK 17）。

1. Android Studio → Open → 选择本目录
2. 等 Gradle 同步完成（已配置阿里云 Maven 镜像和腾讯 Gradle 镜像，国内可直接下载）
3. Build → Build Bundle(s) / APK(s) → Build APK(s)
4. 生成的 APK：`app/build/outputs/apk/debug/app-debug.apk`

命令行：`gradlew.bat assembleDebug`（Windows）或 `./gradlew assembleDebug`。

> 自用请直接用 debug 包。release 包需要自己配置签名才能安装。

## 使用

1. 安装后**先手动打开一次**（Android 要求应用被打开过才能收到开机广播）
2. 首次操作会弹出 su 授权，请允许（建议选“永久允许”）。如果用的是 mtk-su 临时 root，先在“设置 → 提权方式”里切换，并上传 mtk-su 二进制
3. 确认顶部车型正确（或点“选择车型”）
4. 点“切到原生蓝牙”，等待 10–30 秒
5. 用手机搜索车机蓝牙
6. 需要原车功能时点“切回厂家蓝牙”

切换**不是永久的**：重启车机后系统会恢复厂家蓝牙。需要每次启动都切换的，在“设置”里打开开机自动切换。

## 目录结构

```
app/src/main/
├─ assets/profiles/           内置车型 JSON（新车型测试通过后放这里）
│   └─ geely_gkui19.json
├─ java/com/carbt/takeover/
│   ├─ profile/               车型配置
│   │   ├─ VehicleProfile     配置模型（全部适配值）
│   │   ├─ ProfileJson        JSON 解析与安全校验
│   │   ├─ ProfileRepository  内置/导入/SD卡 车型加载、分类分组、导入导出
│   │   └─ ProfileMatcher     按规则自动识别车型
│   ├─ core/                  核心逻辑
│   │   ├─ ScriptBuilder      根据车型生成检测/切换/恢复 root 脚本
│   │   ├─ BtState            检测输出解析
│   │   ├─ ModeDetector       模式判定（与原 APK 逻辑等价，并支持无厂家包的车型）
│   │   ├─ ModeController     切换状态机（确认、重试、中止、失败时记录各层状态）
│   │   ├─ RootShell          root 执行：su 查找 / mtk-su 临时提权（超时、stdout/stderr 分开记录）
│   │   ├─ LogcatCapture      一键抓 logcat + dmesg
│   │   ├─ NativeBt           原生蓝牙开关与轮询
│   │   ├─ OpLog              日志
│   │   ├─ Prefs / ActiveProfile
│   ├─ vendor/                厂家蓝牙开关驱动（按 driver.type 选择）
│   │   ├─ NforetekAidlDriver nForeTek 私有 AIDL（GKUI 用）
│   │   ├─ ShellVendorDriver  用 root 命令控制
│   │   └─ VendorDriverFactory
│   ├─ probe/                 通用探测
│   │   ├─ ProbeScript        只读探测脚本
│   │   ├─ ProbeResult        探测输出解析（服务/进程/节点/fd/主设备号/包/HAL）
│   │   ├─ ProbeAnalyzer      分类判断 + 生成草稿 JSON
│   │   └─ Prober             执行探测、App 侧信息、导出诊断包
│   ├─ ui/                    主界面、车型列表、设置、通用探测
│   ├─ SwitchService          开机自动切换（流程结束才退出）
│   └─ BootReceiver
docs/
├─ 适配新车型.md              ← 加新车看这个
└─ _template.json             新车型模板
```

## 相对原版的改进

| 原版问题 | 这里的做法 |
|---|---|
| 开机静默模式固定 5 秒后杀进程，切换可能被打断 | 后台服务等流程真正结束才 `stopSelf()` |
| 不检查就 `rm -f /dev/stpbt` | 先判断类型：符号链接才删；已是字符设备就保留只修权限；其他类型直接中止并报错 |
| 厂家服务没停下来也继续动设备节点 | 服务没停就中止（`VSVC_ERR=not_stopped`） |
| 适配值写死在代码里 | 全部在车型 JSON，分类管理 |
| 原生有设备连接时也会切回 | 先检测 A2DP/免提连接，有连接需要手动确认强制切换，开机自启不会强制 |
| 包名用 `grep -c` 包含匹配，前缀相同的包会误判 | 整行精确匹配 |

## 注意事项

- **只在 root 的车机上用**。所有改动都可以通过重启恢复，唯一的例外是 `pm disable` 厂家包：如果切换中途断电，厂家蓝牙应用可能保持禁用状态，此时打开本软件点“切回厂家蓝牙”，或手动执行 `su -c pm enable 包名`。
- 厂家私有 AIDL 的事务码和服务名可能随固件升级变化。升级车机系统后如果开关失灵，先看日志里“厂家接口”那一行。
- 内置的 GKUI19 配置来自原版软件在实车上用的参数；本软件本身尚未在实车上跑过，第一次使用请按 [`docs/适配新车型.md`](docs/适配新车型.md) 第三节的顺序逐步测试。
- `targetSdk` 设为 22，是为了在 Android 5.x 车机上直接调用 `BluetoothAdapter.enable()` 且不弹运行时权限，不适合上架应用商店。
- 本项目与吉利、联发科、nForeTek 等厂商无关，仅用于已 root 设备的个人研究。

## 许可证

本项目以 **GNU General Public License v3.0（GPL-3.0）** 发布，详见 [`LICENSE`](LICENSE)。

- **允许商用**：你可以自由使用、修改、分发本项目，包括用于商业目的。
- 衍生作品必须同样以 GPL-3.0 开源，并向使用者提供完整源代码。
- 本程序不提供任何担保。车机操作有风险，请先阅读上面的“注意事项”。
