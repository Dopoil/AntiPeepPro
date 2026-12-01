# 更新日志 (Changelog)

本文件记录 **防偷窥隐私保护 Pro (`io.github.dopoil.antipeeppro`)** 各正式版本的变更内容。

---

## [1.0.1] - 2026-12-01

### 修复 (Fixed)
- **修复悬浮通知白名单 / 黑名单失效问题**：
  - 弃用 `RemotePreferences` 中存在跨进程序列化隐患的 `putStringSet`，改用纯字符串换行键 `filtered_packages_csv` 存储过滤名单（保留对 `v1.0.0` 旧配置的单向兼容迁移读取），并对每个配置项做独立容错隔离，彻底杜绝单个键异常导致过滤模式静默回退为「全部应用」。
  - `RemoteConfigClient` 新增实时内存读取（`currentFresh()`）与低开销节流刷新，避免部分 LSPosed 构建下只读远程代理未派发监听回调导致 `SystemUI` / `system_server` 配置滞后。
  - 修复 OriginOS `HeadsUpManagerImpl` 中连续来通知时的跨通知 AON 串扰：当不受保护的新通知覆盖 `mEntry` 时，主动清理残留 `mCancelSignal` 并复位 `hidePrivacy`。
- **修复远程配置写入结果静默忽略问题**：将后台 IO 写入切换为 `commit()`，若框架写入失败将即时在界面提示。

### 优化 (Changed & UI)
- **白/黑名单应用气泡显示真实中文名称**：异步解析并缓存已选应用的实际显示名称（如「微信」「QQ」「抖音」「飞书」「企业微信」等），替代原包名末段缩写。
- **重排「关于」卡片与诊断信息行布局**：重构 `DiagnosticRow` 为左标签 + 右侧等宽右对齐单行展示，拆分「重构维护 / GitHub」行、消除副标题孤字与按钮折行，增加柔和细分隔线提升视觉秩序。

### 测试 (Tests)
- 扩充配置序列化与脏数据隔离单元测试至 **20 项** 全部通过。

---

## [1.0.0] - 2026-12-01

### 首发特性 (Added)
- 完整适配 **vivo / iQOO OriginOS 6 & OriginOS 7** 三项系统原生防偷窥场景：悬浮通知、悬浮来电、vivo 浏览器（书签 / 历史 / 搜索建议 / 我的视频）。
- 动态探测原生 AON 硬件 HAL（`vendor.vivo.hardware.aon.IAonSensor`），自动在原生 AON 硬件直通与无 AON 直板机统一 2D 人脸桥接引擎之间自适应切换。
- 新增 2D 桥接**多人脸防偷窥双检**（4:3 全视野前摄 ISP 硬件人脸计数 + 高分辨率双帧视觉复核含暗部提亮 Gamma LUT 与跨区域错位融合）。
- 新增悬浮通知分应用白名单 / 黑名单过滤与 120Hz Keep-Alive Material 3 三分页控制面板。
- 基于 `libxposed` API 101 / 102 与 `RemotePreferences` 架构重构，遵循 GNU GPL v3.0 开源（已获原作者 **酷安@小芳数码** 授权）。
