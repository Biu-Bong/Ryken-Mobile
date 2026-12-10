<div align="center">

# RK Metter

**瑞垦 RK-X3 / X3 SE USB 功率表 · 手机端上位机**

把官方 PC 版软件的能力搬到手机上：USB-OTG 直连功率表，实时曲线、协议解码、固件刷写全都有。

[![License](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%207.0%2B-3DDC84.svg)](#兼容设备)
[![Version](https://img.shields.io/badge/version-1.1.2-22d38a.svg)](CHANGELOG.md)
[![No Dependencies](https://img.shields.io/badge/dependencies-none-brightgreen.svg)](#技术栈)

**作者 [Biu-Bong](https://github.com/Biu-Bong)** · 以 MIT 协议开源

</div>

> [!WARNING]
> **非官方项目。** 本项目由第三方开发者独立实现，与瑞垦（RYKEN）官方**没有任何关联**，
> 未获其授权、认可或支持。`RYKEN` 及相关商标归其各自所有者所有。
> 本项目仅通过设备公开的 USB HID 接口与其通信，**不包含、不分发任何官方固件**。

---

## 目录

- [这是什么](#这是什么)
- [功能](#功能)
- [截图](#截图)
- [兼容设备](#兼容设备)
- [快速开始](#快速开始)
- [技术栈](#技术栈)
- [通信协议](#通信协议)
- [项目结构](#项目结构)
- [已知限制](#已知限制)
- [逆向分析报告](#逆向分析报告)
- [参与贡献](#参与贡献)
- [致谢](#致谢)
- [赞赏](#赞赏)
- [免责声明](#免责声明)
- [开源协议](#开源协议)

---

## 这是什么

[瑞垦 RK-X3](http://ryken.ysepan.com/) 是一款 2×24pin 直通的 USB 功率表，支持 QC / PD / UFCS /
SCP / FCP / AFC / SVOOC 等协议检测，配 16bit ADC 与 4MB Flash 离线存储。

官方只提供 PC 端上位机。**本项目是它的手机端替代实现**：手机通过 OTG 线直连功率表，
无需电脑即可实时看电压 / 电流 / 功率曲线、解码 PD 报文、写固件。

前端是一套纯 HTML/CSS/JS 的网页，被装进一个极简的 Android WebView 壳里。
**协议解析全部跑在 JS 侧**，因此修改协议或调整界面都不需要重新编译 APK。

## 功能

**实时测量**
- 主卡显示 VBUS / IBUS / PWR，副行显示 CC1 / CC2 / D+ / D− / 温度 / 手机电量 / 容量(Ah) / 能量(Wh)
- 容量与能量由上位机对采样值积分得出（设备本身不提供）
- 采样速率 1 / 10 / 50 / 100 SPS 可选，或「原生」全收（约 167 Hz）
- 数据缓存 100–1000 MB 可调（默认 100 MB ≈ 50 SPS 下约 6 小时）
- 支持触发条件自动停止记录

**曲线**
- 三种模式：**曲线**（浏览）、**测量**（T1/T2 两条可拖测量线，逐系列显示起止值与 Δt）、
  **统计**（全部 / 窗口 × 总时长 / 容量 / 能量 / 点数）
- 视图：跟随 / 缩放看全部 / 自由查看
- 测量窗与统计窗为悬浮在图表上的半透明浮层，可拖动、位置记忆、双击标题栏复位
- **导出图片跟随屏幕方向**：竖屏出 1080×1920（9:16）、横屏出 1920×1080（16:9），
  表头按方向压缩（横屏两行）、图例按实测文字宽度排布，曲线区吃满剩余高度

**协议**
- PD 报文实时列表（GOODCRC 可过滤）、报文详情、UFCS 互斥提示

**固件**
- U 盘模式刷写（SAF 授权一次即可，无需 root）
- 检查更新支持**官方源 / 永硕云盘源 / 自定义**三档，永硕源原生直连并锁定根证书

**其它**
- 离线数据读取、开机图替换
- 主题（暗 / 亮 / 跟随系统，含 A 屏纯黑）、屏幕方向
- CSV / PNG 导出、运行日志与诊断

## 截图

> 除蓝牙链路面板那三张是实机运行画面外，其余截图取自前端资源（**亮色主题** + 演示模式数据）。
> 演示数据的标识是界面上的「演示模式 · 无真设备」。
> 所有图为等比缩放，同一组高度严格一致；导出图为应用真实出图（1080×1920 / 1920×1080）。

### 竖屏 · 390 × 844

<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/screenshots/01-live.png" width="218" height="457" alt="实时"><br>
      <sub><b>实时</b><br>主卡 VBUS / IBUS / PWR<br>副行 CC1 CC2 D± 温度 容量 能量</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/02-measure.png" width="218" height="457" alt="测量"><br>
      <sub><b>测量</b><br>T1 / T2 两条可拖测量线<br>逐系列起止值与 Δt</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/screenshots/03-stats.png" width="218" height="457" alt="统计"><br>
      <sub><b>统计</b><br>总时长 / 容量 / 能量 / 点数<br>「全部」与「窗口」两组口径</sub>
    </td>
  </tr>
</table>

### 曲线特写 · T1 / T2 拖线测量

<img src="docs/screenshots/04-t1t2.png" width="880" height="316" alt="T1/T2 拖线测量">

两条竖线之间铺半透明色带，读数据线在带内逐系列标出交点值，顶部的差值标签可左右拖动避让。

### 横屏 · 844 × 390

横屏是三栏布局：左侧三张主卡、中间副参数、右侧曲线铺满剩余宽度，看曲线时更舒服。

<table>
  <tr>
    <td align="center">
      <img src="docs/screenshots/05-live-landscape.png" width="880" height="417" alt="实时（横屏）"><br>
      <sub><b>实时</b> · 主卡 / 副参数 / 实时曲线并排</sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="docs/screenshots/06-measure-landscape.png" width="880" height="417" alt="测量（横屏）"><br>
      <sub><b>测量</b> · 右栏曲线 + T1/T2 测量线与差值浮层</sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="docs/screenshots/07-stats-landscape.png" width="880" height="417" alt="统计（横屏）"><br>
      <sub><b>统计</b> · 悬浮统计窗浮在图上，「全部 / 窗口」两组口径</sub>
    </td>
  </tr>
</table>

### 蓝牙链路面板

设置 → 高级 → 调试 里的「链路」卡。这一版把它从「状态灯 + 四格 KPI + 键值 + 三等分按钮」
重做成三层信息结构：**一级读数**（记录速率大字 + 链路帧率 / MTU 并排）、
**二级诊断**（帧数 / 队列 / 丢帧率）、**三级参数**（MAC / 固件 / SN / 协议 + 功耗档位）。

底部那行「承载 N 帧/s · 唤醒 M 次/s」是这一版的核心：**降档会掉吞吐，不只是加延迟**。
实测同一台模块（MTU 243）：

| 档位 | 连接间隔 | 射频唤醒 | 实测承载 | 相对满速 |
| --- | --- | --- | --- | --- |
| 高性能 | 11.25~15 ms | 67~89 次/s | 167 帧/s | 满速 |
| 均衡 | 30~50 ms | 20~33 次/s | 140 帧/s | −16% |
| 省电 | 100~125 ms | 8~10 次/s | 50 帧/s | −70% |

「自动」档按当前记录速率反推：在**承载 ≥ 需求 × 1.05** 的前提下选最省电的一档，
所以自动档永远不丢数据；手动选低档才会看到丢帧率变红。

<table>
  <tr>
    <td align="center" valign="top" width="50%">
      <img src="docs/screenshots/12-ble-panel-dark.png" width="218" height="457" alt="蓝牙链路面板（深色）"><br>
      <sub><b>深色</b> · 自动档 + 50 点/s 记录<br>链路帧率 142 fps / MTU 243 B</sub>
    </td>
    <td align="center" valign="top" width="50%">
      <img src="docs/screenshots/13-ble-panel-light.png" width="218" height="457" alt="蓝牙链路面板（亮色）"><br>
      <sub><b>亮色</b> · 同一屏的另一套配色<br>告警色在两种主题下都过 WCAG AA</sub>
    </td>
  </tr>
</table>

<img src="docs/screenshots/14-ble-card-dark.png" width="501" height="779" alt="链路卡特写（正常）">

上图是「自动档 + 50 点/s 记录」：丢帧率 `0.000%` 中性色，档位提示不带告警。
下图是「手动锁省电档 + 原生速率」：承载只有 50 帧/s，需求 167，**丢帧率 69.8% 变红，
档位提示同时变黄** —— 这两处告警是同一条判据驱动的，不会出现「数字很吓人但界面没反应」。

<img src="docs/screenshots/15-ble-card-power-save.png" width="501" height="779" alt="链路卡特写（省电档丢数据）">

趋势条（30 根柱子 × 2 秒 = 最近 60 秒）的纵轴按 95 分位定标而不是最大值，
切档瞬间的单次毛刺不会把整条趋势压扁。停流时整块（标题 + 分隔 + 柱子）一起收起，
峰值标签回落成「最近 60 秒」，不会留一个空标题挂在那里。

### 导出图片

「导出图片」按**当前屏幕方向**出图，横屏拿到的就是横图（同一段数据，横向铺得更开）。
测量 / 统计模式下导出的图里**带着浮层内容**（T1−T2 逐系列差值、统计表），不是光秃秃一条曲线。

<table>
  <tr>
    <td align="center" valign="top" width="30%">
      <img src="docs/screenshots/08-export-portrait.png" width="195" height="340" alt="导出（竖屏 1080×1920）"><br>
      <sub><b>竖屏</b> 1080 × 1920（9:16）<br>四行表头 · 两列图例</sub>
    </td>
    <td align="center" valign="top" width="70%">
      <img src="docs/screenshots/09-export-landscape.png" width="585" height="340" alt="导出（横屏 1920×1080）"><br>
      <sub><b>横屏</b> 1920 × 1080（16:9）<br>两行表头 · 一行图例 · 曲线区吃满剩余高度</sub>
    </td>
  </tr>
  <tr>
    <td align="center" valign="top" width="30%">
      <img src="docs/screenshots/11-export-11series-portrait.png" width="195" height="340" alt="导出（竖屏，十一条曲线全开）"><br>
      <sub><b>竖屏 · 11 条全开</b><br>三列图例四行，不溢出</sub>
    </td>
    <td align="center" valign="top" width="70%">
      <img src="docs/screenshots/10-export-11series-landscape.png" width="590" height="340" alt="导出（横屏，十一条曲线全开）"><br>
      <sub><b>横屏 · 11 条全开</b><br>图例按实测文字宽度分行，曲线仍占 65% 高度</sub>
    </td>
  </tr>
</table>


## 兼容设备

| 机型 | 支持 |
| --- | --- |
| RK-X3 | ✅ 已验证 |
| X3 SE | ✅ 已验证 |
| RK-X3 Pro | ✅ 已验证 |

**手机要求**：Android 7.0 (API 24) 及以上，支持 USB-OTG。
部分机型的 USB 控制器在热插拔后有概率卡死（见 [已知限制](#已知限制)）。

## 快速开始

### 方式一：直接安装 APK

到 [Releases](../../releases) 页面下载最新的 `RK-Metter-1.1.2-210-debug.APK`（约 1.34 MB），
安装后插上功率表即可。首次插入会弹出 USB 权限请求，勾选「默认用于此设备」可免去每次确认。

> 1.1.1 起包名改为 `cn.rkmetter.mobile`（旧版是 `cn.ryken.mobile`）。两者是**两个独立 App**，
> 可以并存：装了新版不会覆盖旧版，旧版的配置与导出文件也不受影响。
> 需要注意新版是全新安装，不继承旧版的设置，第一次打开按默认值起。

### 方式二：从源码构建

需要 **JDK 17** 与 **Android SDK (API 34 + build-tools 34.0.0)**。工程不依赖 AndroidX，
所以构建时几乎不需要联网下载额外依赖。

```bash
# 指向你自己的工具链（不设的话脚本里有作者机器的兜底路径）
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk

# Linux / macOS / Git Bash
bash android/build.sh

# Windows CMD
android\build.bat
```

产物路径：

```
android/app/build/outputs/apk/debug/RK-Metter-1.1.2-<构建号>-debug.APK
```

> 版本号分两段：`1.1.2` 是发行版本（`build.gradle.kts` 顶部的 `RELEASE_NAME`，人工维护），
> `<构建号>` 是构建号（每构建一次 +1，存在 `android/build-number.txt`）。
> 仓库里 `build-number.txt` 当前是 `210`（1.1.2 发布的那次），所以本地再构建会得到 `211`。
> 构建号从 110 起算 —— 110 是接手的旧 `versionCode`，**不等于历史构建次数**（那时候没有记过账）。
> 构建前 `build.sh` / `build.bat` / Gradle 任务会自动把根目录的 `index.html` 与 `assets/`
> 同步进 `android/app/src/main/assets/www/`。**不要直接改 `www/` 里的文件**，改根目录的源文件。

> 发到 Releases 的正式包由构建脚本改名为 `RK-Metter-1.1.2-210-release.APK`，
> APK 扩展名一律大写，包名 `cn.rkmetter.mobile`，签名密钥固定在项目私有目录、不随源码分发。

### 方式三：免编译试用（PC 桥接）

不想装 App 可以先在电脑上跑起来，用手机浏览器访问：

```bash
python bridge.py                 # 默认监听 0.0.0.0:8765
# 手机浏览器打开 http://<电脑局域网IP>:8765
```

`bridge.py` 只用 Python 标准库，无需 `pip install`。它把手插在电脑上的功率表数据
通过 WebSocket 转发给手机浏览器，功能与 App 版一致（除固件刷写外）。

## 技术栈

- **浏览器端**：原生 ES Module + Canvas 自绘曲线，**零第三方库**
- **Android 壳**：Kotlin，**不引 AndroidX**，WebView 通过自定义 https 源加载本地资源
- **通信**：Android `UsbDeviceConnection` + `UsbRequest`（异步 URB）；PC 端 `bridge.py` 用
  `ctypes` 直接调 hidapi 风格的文件接口
- **协议解析**：全部在 `assets/js/ryken-protocol.js`，改协议不用重编 APK

## 通信协议

设备作为标准 HID 设备免驱接入（`VID 0x2E3C / PID 0xAF03`，UsagePage `0xFF00`），
输入 / 输出报告均为 65 字节（1 字节报告 ID + 64 字节负载）。

设备**完全被动**：必须由主机先发命令开启数据流。帧格式为：

```
AA | LEN | DATA | CRC16(BE)
```

- `LEN` = 整帧字节数（含 CRC 的 2 字节）
- CRC16：多项式 `0x2507`、初值 `0x11`、结果 `+1`、不反转位序
- 主要命令：`START`（开流，约 4.5 s 窗口）、`KEEPALIVE`（1 Hz 续期，断约 4.8 s 停流）、
  `INFO`（取设备信息帧）
- 测量帧以 `0x55` 为同步头，VBUS / IBUS 为大端 float32，D± / CC1 / CC2 为大端 uint16（单位 mV）
- 设备→主机的帧同样带 CRC16

更完整的帧结构、命令安全性逐条审计、以及固件内部实现分析，见
[逆向分析报告](#逆向分析报告)。

## 项目结构

```
.
├── index.html                 前端入口（WebView 加载）
├── assets/
│   ├── css/app.css            全部样式
│   └── js/
│       ├── app.js             主逻辑：页面、记录、导出、固件、设置
│       ├── chart.js           自绘曲线引擎（曲线 / 测量 / 统计）
│       ├── export-image.js    导出图片版式（竖 / 横两种版式，纯函数，可离线预览）
│       ├── ryken-protocol.js  帧解析与 CRC（改协议只动这里）
│       ├── transport.js       USB ↔ JS 数据泵
│       └── demo.js            演示 / 离线模拟数据源
├── android/                   Android 壳
│   └── app/src/main/
│       ├── java/cn/rkmetter/mobile/
│       │   ├── MainActivity.kt     WebView 壳 + 自定义 https 源
│       │   ├── RykenUsb.kt         USB HID 收发（UsbRequest 异步 URB）
│       │   ├── RykenBridge.kt      JS ↔ 原生桥（window.Ryken）
│       │   ├── RykenBle.kt         蓝牙链路（BLE notify 收流 / 功耗档位 / 自动重连）
│       │   └── KeepAliveService.kt 记录态前台服务（按需启动，无通知权限）
│       └── assets/                 构建时自动同步的网页副本（勿手改）
├── bridge.py                  PC 端 WiFi 桥接服务（免依赖）
├── enum_hid.py                枚举 VID/PID
├── probe_caps.py              探测设备命令支持情况
├── probe_info.py              读取设备信息帧
├── probe_protocol.py          协议上报抓取
├── list_udisk.py              列出设备 U 盘内容
├── docs/                      逆向分析报告与截图
└── CHANGELOG.md               完整更新日志
```

## 已知限制

- **长时记录依赖屏幕常亮**：记录跑在 WebView 的 JS 泵上，息屏后系统会节流它。
  开启「记录中保持屏幕常亮」可连续记录；关闭则息屏约 8 分钟后会丢数据（App 会明确告警）。
- **X3 SE 的 USB 描述符没有产品名字符串**，机型靠固件版本段识别。
- **部分机型 USB 控制器偶发卡死**（如 ColorOS / Android 16 上的个别机型）：
  插表无反应时重启手机即可，不是 App 的问题。
- 离线记录与开机图**无法通过 HID 读取**（固件层面无此命令），只能走 U 盘模式。

## 逆向分析报告

`docs/` 下保存了本项目的逆向工作记录，也是协议实现的第一手依据：

| 文档 | 内容 |
| --- | --- |
| [`HID接口能力-取证报告.md`](docs/HID接口能力-取证报告.md) | 固件反汇编还原出的命令表、每一条命令的实际行为与安全性审计 |
| [`固件V2.00-解析报告.md`](docs/固件V2.00-解析报告.md) | U 盘资源结构、离线记录格式、开机图格式 |
| [`PD协议帧-解码笔记.md`](docs/PD协议帧-解码笔记.md) | PD 事件帧的字段布局与解码方法 |
| [`手机端自动刷机-可行性分析.md`](docs/手机端自动刷机-可行性分析.md) | IAP 模式进入条件与刷写通路分析 |

> 这些报告包含厂商固件的反汇编分析结果，仅供技术研究与互操作性参考。
> 其中记录了一条**会破坏设备固件的命令**并标注为危险 —— 请勿出于好奇尝试。

## 参与贡献

欢迎提 Issue 与 PR。提交前请注意：

- 前端改动只需改根目录的 `index.html` / `assets/`，**不要动 `android/app/src/main/assets/www/`**（自动生成）
- 涉及新的设备命令，请先在 `docs/HID接口能力-取证报告.md` 中核对它的安全性
- 提交日志请说明改动目的与验证方式（最好附实测截图）

## 致谢

- 感谢**瑞垦官方团队与官方交流群**：开发期间在协议细节、固件格式等方面得到了不少答疑帮助，
  让实现少走了很多弯路。
- 感谢**群友**的赞助支持 —— 这份心意是项目继续维护下去的动力。

> 上述帮助与支持均为开发者与社区之间的正常交流，**不构成本项目的官方授权、认可或背书**，
> 详见下方[免责声明](#免责声明)。

## 赞赏

这个工具帮到了你的话，可以请作者喝杯咖啡。**完全自愿，不影响任何功能。**

<p align="center">
  <img src="assets/img/reward_dark.jpg#gh-dark-mode-only" alt="赞赏码" width="260" />
  <img src="assets/img/reward_light.jpg#gh-light-mode-only" alt="赞赏码" width="260" />
</p>

## 免责声明

- 本软件按「原样」提供，不附带任何明示或暗示的担保。使用本软件（尤其是**固件刷写功能**）
  的风险由使用者自行承担，作者不对任何设备损坏、数据丢失或其它损失负责。
- 本项目**不包含、不分发**任何官方固件、官方 PC 软件或其提取资源。
- 「RYKEN」「瑞垦」等名称与商标归其各自权利人所有，本项目仅为第三方互操作性工具，
  与官方无关联、未获授权。
- 逆向分析仅出于**互操作性**目的，在合法持有设备的前提下进行。

## 开源协议

[MIT License](LICENSE) © 2026 [Biu-Bong](https://github.com/Biu-Bong)
