package io.github.dopoil.antipeeppro.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val isSystemApp: Boolean,
    val icon: ImageBitmap?,
)

object AppListRepository {
    @Volatile
    private var cachedApps: List<InstalledAppItem>? = null

    private val labelCache = ConcurrentHashMap<String, String>()

    fun getCachedLabel(packageName: String): String? = labelCache[packageName]

    suspend fun resolveAppLabels(
        context: Context,
        packages: Set<String>,
    ): Map<String, String> {
        if (packages.isEmpty()) return emptyMap()
        val missing = packages.filter { !labelCache.containsKey(it) }
        if (missing.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                val pm = context.packageManager
                for (pkg in missing) {
                    val label = runCatching {
                        val ai = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(ai)?.toString()?.takeIf { it.isNotBlank() }
                    }.getOrNull() ?: pkg
                    labelCache[pkg] = label
                }
            }
        }
        return packages.associateWith { labelCache[it] ?: it }
    }

    suspend fun getLaunchableApps(
        context: Context,
        forceRefresh: Boolean = false,
    ): List<InstalledAppItem> {
        if (!forceRefresh) {
            cachedApps?.let { return it }
        }
        return withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolved = runCatching {
                pm.queryIntentActivities(launcherIntent, 0)
            }.getOrDefault(emptyList())

            val seen = HashSet<String>(resolved.size)
            val items = ArrayList<InstalledAppItem>(resolved.size)
            for (ri in resolved) {
                val appInfo = ri.activityInfo?.applicationInfo ?: continue
                val pkg = appInfo.packageName ?: continue
                if (!seen.add(pkg)) continue
                val label = runCatching { ri.loadLabel(pm)?.toString() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: pkg
                labelCache[pkg] = label
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val icon = runCatching {
                    drawableToImageBitmap(ri.loadIcon(pm), sizePx = 84)
                }.getOrNull()
                items += InstalledAppItem(
                    packageName = pkg,
                    label = label,
                    isSystemApp = isSystem,
                    icon = icon,
                )
            }
            items.sortWith(compareBy<InstalledAppItem> { it.isSystemApp }.thenBy { it.label.lowercase() })
            cachedApps = items
            items
        }
    }

    private fun drawableToImageBitmap(drawable: Drawable?, sizePx: Int): ImageBitmap? {
        if (drawable == null) return null
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val bmp = drawable.bitmap
            if (bmp.width <= sizePx * 2 && bmp.height <= sizePx * 2) {
                return bmp.asImageBitmap()
            }
            return Bitmap.createScaledBitmap(bmp, sizePx, sizePx, true).asImageBitmap()
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap.asImageBitmap()
    }
}
