# 防偷窥隐私保护 Pro (AntiPeepPro)

面向 **vivo / iQOO OriginOS 6 & OriginOS 7** 的防偷窥隐私保护增强模块，支持原生硬件 AON 与无 AON 硬件直板机 2D 人脸自适应桥接，并内置远近多人脸防偷窥双检与 Material 3 控制面板。

## 主要功能

- **完整支持三项防偷窥场景**：悬浮通知隐藏详情、悬浮来电隐藏联系人与号码、vivo 浏览器（书签 / 历史 / 搜索建议 / 我的视频）隐私防护。
- **原生 AON / 2D 人脸自适应**：自动识别机型是否具备原生 AON 硬件（如部分 V 系折叠屏）——有则直通原生低功耗硬件，无（大多数直板机）则无缝启用统一 2D 人脸桥接引擎。
- **多人脸防偷窥（2D 桥接双检）**：针对直板机提供全视野 4:3 前摄 ISP + 双帧高分视觉复核（含暗部提亮与错位融合），有效捕捉近处机主与远处旁人同框偷窥；相机被前台占用时自动安全回退。
- **悬浮通知分应用黑白名单**：按需仅保护微信、QQ、银行等敏感通知，大幅减少无效唤醒、更省电。
- **高刷 Material 3 控制面板**：基于 `libxposed` API 101 / 102 与 `RemotePreferences`，参数实时生效、零全局设置残留。

## 使用要求

- **系统**：vivo / iQOO OriginOS 6 或 OriginOS 7（已先在系统设置录入面部数据）
- **框架**：支持 `libxposed` API 101 / 102 的 LSPosed（建议 LSPosed 1.9.3+ / 2.x）

## 启用步骤

1. 在 LSPosed 管理器中启用 **防偷窥隐私保护 Pro**，勾选推荐的全部 **7 个作用域**：
   - `system`（系统框架）
   - `com.android.systemui`（系统界面）
   - `com.android.incallui`（电话 / 来电界面）
   - `com.android.settings`（设置）
   - `com.vivo.safecenter`（安全中心）
   - `com.iqoo.secure`（i 管家）
   - `com.vivo.browser`（vivo 浏览器）
2. **软重启一次**设备。
3. 前往系统 **设置 → 隐私 → 智能隐私保护 → 防偷窥隐私保护** 开启所需系统开关。
4. 打开模块应用按需配置黑白名单、多人脸防偷窥与省电调优参数。

## 源码与反馈

- 开源仓库与问题反馈：<https://github.com/dopoil/AntiPeepPro>
- 开源协议：GNU GPL v3.0
- 鸣谢：原模块创意来自 **酷安@小芳数码**（已获原作者授权），由 **酷安@Aharon（GitHub @dopoil）** 重构与维护。
