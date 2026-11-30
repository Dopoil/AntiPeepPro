package io.github.dopoil.antipeeppro.config

enum class TargetScope(
    val packageName: String,
    val displayName: String,
    val roleSummary: String,
    val required: Boolean = true,
) {
    SYSTEM(
        packageName = "system",
        displayName = "系统框架",
        roleSummary = "启动 AON 服务与 2D 人脸桥接引擎",
    ),
    SYSTEM_UI(
        packageName = "com.android.systemui",
        displayName = "系统界面",
        roleSummary = "悬浮通知防偷窥与分应用过滤",
    ),
    INCALL_UI(
        packageName = "com.android.incallui",
        displayName = "电话 / 来电界面",
        roleSummary = "悬浮来电详情防偷窥",
    ),
    SETTINGS(
        packageName = "com.android.settings",
        displayName = "设置",
        roleSummary = "系统设置内显示防偷窥搜索入口",
    ),
    SAFECENTER(
        packageName = "com.vivo.safecenter",
        displayName = "安全中心",
        roleSummary = "解锁系统防偷窥设置项与三功能开关",
    ),
    IQOO_SECURE(
        packageName = "com.iqoo.secure",
        displayName = "i 管家",
        roleSummary = "智能隐私保护中展示防偷窥入口",
    ),
    BROWSER(
        packageName = "com.vivo.browser",
        displayName = "vivo 浏览器",
        roleSummary = "保护书签、历史、搜索建议与我的视频",
    );

    companion object {
        val ALL_PACKAGE_NAMES: List<String> = entries.map { it.packageName }

        fun fromPackageName(packageName: String?): TargetScope? {
            if (packageName.isNullOrBlank()) return null
            return entries.firstOrNull { it.packageName == packageName }
        }
    }
}
