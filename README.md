# 防偷窥隐私保护 Pro (AntiPeepPro)

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![LSPosed API](https://img.shields.io/badge/libxposed-API%20101%20%2F%20102-brightgreen.svg)](https://github.com/libxposed/api)
[![OriginOS](https://img.shields.io/badge/OriginOS-6%20%2F%207-orange.svg)](#兼容性说明)
[![Package](https://img.shields.io/badge/Package-io.github.dopoil.antipeeppro-informational.svg)](#)

面向 **vivo / iQOO OriginOS 6 & OriginOS 7** 的防偷窥隐私保护增强 LSPosed 模块。

本模块在获得原作者 **酷安@小芳数码** 授权后，由 **酷安@Aharon（[@dopoil](https://github.com/dopoil)）** 基于公开规范从零重构：完整补齐 OriginOS 6 适配、修复 AON 回调与生命周期缺陷、实现原生硬件 AON 与直板机 2D 人脸自适应桥接，并新增 **锁屏人脸展开通知（无需解锁 · 原生弹簧动效）**、**近远双人脸防偷窥双检**、**分应用黑白名单** 与 **120Hz 丝滑 Material 3 控制面板**。

---

## 核心特性

- **锁屏人脸展开通知详情（无需解锁 · 原生弹簧动效）**
  - **看一眼就展开，绝不意外解锁桌面**：在未开启系统人脸解锁的前提下，锁屏受保护通知默认隐藏详情；机主注视屏幕通过校验后原地展开通知正文。
  - **双模式可选（策略页）**：
    - **亮屏后单次展开（省电推荐）**：机主验明正身后立刻释放前摄与 AON 会话，熄屏/重新亮屏前持续保持展开。
    - **持续守护**：展开后继续低占用巡检，视线移开或旁人凑近时自动迅速收起重新隐藏（无人脸 `250ms` 快检 / 失踪复检 `680ms`），机主单独回来后再次丝滑展开。
  - **原生级丝滑弹簧动画**：接入 OriginOS 原生 `NotificationStackScrollLayout` 高度展开（弹簧插值器）与 `360ms` 错峰淡入淡出管线，并在锁屏期稳态保活隐私占位布局，彻底消除切换重绑闪烁与卡顿；熄屏 / AOD / 重新进入锁屏时强制 `0ms` 瞬时重藏，绝不残留明文帧。
  - **严密安全与省电护栏**：自动探测并让位系统原生「锁屏人脸解锁」；严格尊重 i 管家「应用锁」隐藏策略；空锁屏 / AOD 息屏显示 / 息屏状态下 **0% 前摄唤醒**；共享分应用白/黑名单（同时豁免 `android`、`com.android.systemui` 及常驻通知），不干扰未勾选应用按系统规则正常展示。
- **三项系统级防偷窥完整解锁与实时开关**
  - **悬浮通知防偷窥**：非机主注视屏幕时隐藏通知正文详情，机主正视后平滑解锁。
  - **悬浮来电防偷窥**：隐藏悬浮来电横幅中的联系人姓名与号码。
  - **vivo 浏览器防偷窥**：接入浏览器原厂防偷窥机制，保护书签、历史记录、搜索建议与「我的视频」（零全局 View Hook）。
- **原生 AON 硬件与 2D 人脸自适应桥接**
  - **自动识别（默认）**：探测到真实原生 AON 硬件 HAL（`vendor.vivo.hardware.aon.IAonSensor`，如部分 V 系折叠屏）时自动直通原生低功耗硬件；无 AON 硬件的大多数直板机自动启用统一 2D 人脸桥接引擎。
  - 支持在「策略」页按需切换 **自动识别 / 强制 2D / 仅原生** 三种模式。
- **多人脸防偷窥（端侧 YuNet AI + ISP 硬件双检）**
  - 专为无原生 AON 硬件的直板机设计：2D 人脸确认机主后，分时以全视野 4:3 流（`640×480`）结合硬件 ISP 人脸计数 + 纯 Kotlin 多线程 **OpenCV YuNet FP16 端侧 AI 检测器**（`192×256`、`~100KB` 权重、MIT 协议，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)）双检融合，大幅提升侧脸、远脸、暗光与眼镜遮挡场景的检出率。
  - 提供两种多人脸策略：**严格双检（默认）** 与 **极速放行（先放行后补检，显著降低弹窗延迟）**，并内置单人快速重试节奏（`200ms → 400ms`）。
  - 相机正被视频通话、拍照等前台应用占用时自动单次短退避重试并安全回退单人模式，绝不抢占相机。
  - 原生硬件 AON 机型在自动/原生模式下由硬件直接完成低功耗多人脸防护，无需重复开启本项。
- **通知与锁屏分应用过滤（白名单 / 黑名单 · 四层跨代防护）**
  - 支持同时控制「悬浮通知」与「锁屏人脸展开」，按需只对微信、QQ、短信、银行等敏感应用启用防偷窥，大幅降低无效前摄唤醒与功耗。
  - 引入「配置自愈重绑 + 全重载入口自适应 + `IAonService` AIDL 客户端兜底 + `EntryAdapter` / `KeyguardManager` / `AonManager` 兼容与插件包补挂」跨代防护架构，已同时兼容 OriginOS 6 与 OriginOS 7（Android 17）。
- **现代架构与高帧率 Material 3 控制面板**
  - 基于 `libxposed` API 101 / 102 与 `RemotePreferences`，所有开关与参数即时同步、零系统全局设置污染。
  - 多客户端会话复用单路前摄、息屏/锁屏自动收口、失败阶梯退避、人脸锁定安全退出、支持 vivo 应用分身（User 999）。
  - Keep-Alive GPU 分层切换 + 全异步 IO + R8 精简发布，包体约 2.6 MB，高刷屏切换零掉帧。

---

## 兼容性说明

| 系统 / 设备形态 | 支持状态 | 说明 |
| :--- | :---: | :--- |
| **OriginOS 6 · 无 AON 硬件直板机** | 已实机验证 | 锁屏人脸展开通知（含原生弹簧动效）、悬浮通知、悬浮来电、vivo 浏览器、系统隐私入口均实测正常 |
| **OriginOS 6 / 7 · 具备原生 AON 硬件机型**（如部分 V 系折叠屏） | 架构直通适配 | 默认「自动识别」下自动探测并直通原生 `IAonSensor` 硬件（待更多机型实测反馈） |
| **OriginOS 7 · 无 AON 硬件直板机** | 前瞻兼容加固 | 悬浮通知及四层白名单已获用户实测验证；锁屏展开与刷新层已完成 `EntryAdapter` / `KeyguardManager` / 插件包兼容加固 |
| **LSPosed 框架** | 必需 API 101+ | 需使用支持 `libxposed` API 101 / 102 与 `RemotePreferences` 的现代 LSPosed（如 LSPosed 1.9.3+ / 2.x） |

> **前置条件**：请先在系统设置中录入至少一张系统 **2D 面部数据**。

---

## 安装与使用

1. 下载并安装最新 Release APK（包名 `io.github.dopoil.antipeeppro`）。
2. 打开 **LSPosed 管理器 → 模块 → 防偷窥隐私保护 Pro**，启用模块并确认勾选以下 **7 个作用域**：
   - `系统框架 (system)`
   - `系统界面 (com.android.systemui)`
   - `电话 / 来电界面 (com.android.incallui)`
   - `设置 (com.android.settings)`
   - `安全中心 (com.vivo.safecenter)`
   - `i 管家 (com.iqoo.secure)`
   - `vivo 浏览器 (com.vivo.browser)`
3. **软重启一次**设备，使 `system_server` 注册 `vivo_aon_service` 并加载统一桥接引擎。
4. 进入系统 **设置 → 隐私 → 智能隐私保护 → 防偷窥隐私保护**，开启你需要的系统开关（悬浮通知、悬浮来电、浏览器记录）。
5. 打开 **防偷窥隐私保护 Pro** 应用，在「概览」和「策略」页按需调整开关、分应用白名单、多人脸防偷窥与调优预设即可实时生效。

---

## 功耗说明与省电建议

本模块**不会**在后台持续常开前置摄像头：待机、日常刷应用、息屏、AOD 息屏显示以及**无受保护通知的空锁屏**期间前摄完全关闭（0% 占空比），仅在**锁屏出现受保护通知且屏幕点亮时**（开启锁屏展开时）、**悬浮通知/来电横幅显示期间**或**停留于 vivo 浏览器受保护页面**时按需唤醒。

- **强烈推荐开启分应用「白名单」**：仅勾选微信、QQ、短信、银行等真正敏感的应用，同时作用于悬浮通知与锁屏人脸展开，可减少 70% 以上无效唤醒。
- **锁屏模式按需选择**：日常注重续航推荐使用默认的 **「亮屏后单次展开」**，看一眼展开后前摄即刻关闭，直到下次熄屏前不再复检；有极高防旁窥需求再切至「持续守护」。
- **合理选择桥接预设**：在「策略」页切换至 **省电舒缓**（复检间隔 `1000 ms`），或将「在场复检间隔」拉高至 `1500~2000 ms`，长时间浏览 vivo 浏览器隐私页也能显著降低前摄占空比与发热。
- **按需开关多人脸防偷窥**：独处时关闭即可走轻量单人 2D 校验；在地铁、办公室等易被偷窥场合开启即可获得远近双人脸防护。

---

## 自行构建与签名发布

### 本地编译

```bash
# 克隆仓库
git clone https://github.com/dopoil/AntiPeepPro.git
cd AntiPeepPro

# 运行单元测试
./gradlew testDebugUnitTest

# 构建 Release APK（未配置 keystore.properties 时自动回退 debug 签名便于测试）
./gradlew assembleRelease
```

### 配置正式发布签名

1. 复制 `keystore.properties.example` 为 `keystore.properties`（已在 `.gitignore` 中排除，切勿提交到 Git）。
2. 使用 `keytool` 生成正式密钥库并填入 `keystore.properties`：
   ```bash
   keytool -genkeypair -v -keystore release.jks -alias antipeeppro -keyalg RSA -keysize 2048 -validity 10000
   ```
3. 如使用 GitHub Actions 自动发布，请在仓库 **Settings → Secrets and variables → Actions** 配置：
   - `KEYSTORE_BASE64`（`base64 -w 0 release.jks` 的输出）
   - `KEYSTORE_PASSWORD`
   - `KEY_ALIAS`
   - `KEY_PASSWORD`
   推送 `v1.0.0` 格式 Tag 即可自动测试、构建签名 APK 并发布 GitHub Release。

---

## 模块结构概览

```text
AntiPeepPro/
├── app/
│   └── src/main/
│       ├── java/io/github/dopoil/antipeeppro/
│       │   ├── config/          # 配置模型、RemotePreferences 解析、7 作用域注册表
│       │   ├── ui/              # Material 3 120Hz Keep-Alive 控制面板（概览/策略/诊断）
│       │   └── xposed/
│       │       ├── aon/         # 统一 AON 桥接状态机、2D FaceManager 封装、Phase 4 v2 多人脸双检
│       │       └── hooks/       # 7 个作用域的精准 Hook 实现与原生 AON HAL 探测
│       └── resources/META-INF/xposed/   # libxposed 现代元数据（API 101/102）
├── hidden-api-stub/             # compileOnly 隐藏 API 存根（零字节打入 APK）
└── docs/                        # LSPosed 官方仓库提交套件与发布文案
```

---

## 致谢与授权声明

- **原模块作者**：**酷安@小芳数码** —— 诚挚感谢原作者分享的原始模块创意与实现思路，**本项目已获得原作者授权**。
- **重构与维护**：**酷安@Aharon**（GitHub [@dopoil](https://github.com/dopoil)）。
- **开源协议**：本项目基于 **GNU General Public License v3.0 (GPL-3.0)** 协议开源，完整条款请参见 [LICENSE](LICENSE)。
