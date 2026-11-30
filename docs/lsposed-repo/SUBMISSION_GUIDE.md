# LSPosed 官方模块仓库（Xposed-Modules-Repo）提交与发布指南

本目录已为你准备好提交到 **LSPosed 官方模块仓库** 所需的全部静态元数据文件。按照以下步骤操作即可完成上架（所有步骤均需在你确认准备就绪后手动执行）。

---

## 第一步：准备好个人源码仓库并生成正式签名 APK

1. 在 GitHub 上创建公开仓库：`https://github.com/dopoil/AntiPeepPro`，并将 `AntiPeepPro` 工程推送上去（请确保先确认 `git status` 不包含 `local.properties`、`keystore.properties` 或 `*.jks`）。
2. 生成一把**长期妥善保管的正式 Release 签名密钥**（切勿使用 debug 签名对外发布，否则后续换电脑或 CI 更新会出现签名冲突）：
   ```bash
   keytool -genkeypair -v -keystore release.jks -alias antipeeppro -keyalg RSA -keysize 2048 -validity 10000
   ```
3. 参考 `keystore.properties.example` 创建本地 `keystore.properties` 后执行：
   ```bash
   ./gradlew assembleRelease
   ```
   得到正式签名的 `app/build/outputs/apk/release/app-release.apk`。

---

## 第二步：向 `Xposed-Modules-Repo/submission` 提交审核 Issue

1. 打开 <https://github.com/Xposed-Modules-Repo/submission/issues/new/choose> 选择模块提交模板。
2. **Issue 标题**严格填写为：
   ```text
   [submission] io.github.dopoil.antipeeppro
   ```
   > 因为包名以 `io.github.dopoil.` 开头，与你的 GitHub 用户名 `dopoil` 完全一致，官方机器人可自动通过包名归属校验，无需额外配置域名 TXT 记录。
3. 按模板填写源码仓库地址 `https://github.com/dopoil/AntiPeepPro` 与模块简介后提交。
4. 等待机器人审核通过后，它会自动在 `Xposed-Modules-Repo` 组织下为你创建专属镜像仓库：
   `https://github.com/Xposed-Modules-Repo/io.github.dopoil.antipeeppro`
   并发送协作者邀请（记得点击邮件或 GitHub 通知接受邀请）。

---

## 第三步：配置 `Xposed-Modules-Repo/io.github.dopoil.antipeeppro`

> **重要提醒**：`Xposed-Modules-Repo` 下的仓库**不要推送源码**，它只存放模块介绍文件和 Release APK！

1. 在 `Xposed-Modules-Repo/io.github.dopoil.antipeeppro` 仓库右上角 **About（齿轮图标）** 中设置：
   - **Description**：`防偷窥隐私保护 Pro`（必须非空，将作为 LSPosed 仓库列表显示名称）
   - **Website / Homepage**：`https://github.com/dopoil/AntiPeepPro`
2. 将本目录下的两个文件上传/提交到该仓库根目录：
   - `docs/lsposed-repo/README.md` → 仓库根目录 `README.md`
   - `docs/lsposed-repo/SUMMARY` → 仓库根目录 `SUMMARY`
3. 在该仓库创建首个 **GitHub Release**：
   - **Tag 格式**：严格为 `[versionCode]-[versionName]`，例如首版填：
     ```text
     1-1.0.0
     ```
   - **Release Title**：`v1.0.0`
   - **附件（Assets）**：上传第一步生成的**正式签名 APK**（如 `AntiPeepPro-v1.0.0-1-release.apk`）。
   - **注意**：后续若只替换同一个 Release 里的 APK 附件而不修改 Release 标题或正文，官方同步机器人不会触发更新；每次更换 APK 时务必顺手微调一下 Release 描述并保存。

发布后通常数小时至 3 个工作日内，即可在 LSPosed 管理器内置仓库中搜索并一键下载 **防偷窥隐私保护 Pro**。
