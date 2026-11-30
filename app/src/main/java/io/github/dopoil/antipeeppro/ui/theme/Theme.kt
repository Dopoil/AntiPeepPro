package io.github.dopoil.antipeeppro.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private val LightFallbackColors = lightColorScheme(
    primary = Color(0xFF1A56DB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDBE6FE),
    onPrimaryContainer = Color(0xFF0A225A),
    secondary = Color(0xFF4B5E78),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE6F4),
    onSecondaryContainer = Color(0xFF15253B),
    tertiary = Color(0xFF0F766E),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFCCFBF1),
    onTertiaryContainer = Color(0xFF053F3A),
    background = Color(0xFFF6F8FC),
    surface = Color(0xFFF6F8FC),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF0F4FA),
    surfaceContainerHigh = Color(0xFFE7EDF6),
    surfaceVariant = Color(0xFFE1E8F2),
)

private val DarkFallbackColors = darkColorScheme(
    primary = Color(0xFFA8C7FA),
    onPrimary = Color(0xFF07255E),
    primaryContainer = Color(0xFF1B3F8A),
    onPrimaryContainer = Color(0xFFD8E5FF),
    secondary = Color(0xFFBCCAE0),
    onSecondary = Color(0xFF1E2D42),
    secondaryContainer = Color(0xFF31425A),
    onSecondaryContainer = Color(0xFFE5EEFA),
    tertiary = Color(0xFF5EEAD4),
    onTertiary = Color(0xFF043430),
    tertiaryContainer = Color(0xFF0F514C),
    onTertiaryContainer = Color(0xFFCCFBF1),
    background = Color(0xFF0E131D),
    surface = Color(0xFF0E131D),
    surfaceContainerLow = Color(0xFF151C29),
    surfaceContainer = Color(0xFF1A2232),
    surfaceContainerHigh = Color(0xFF222C3F),
    surfaceVariant = Color(0xFF273247),
)

private val ExpressiveShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun AntiPeepProTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkFallbackColors
        else -> LightFallbackColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = ExpressiveShapes,
        content = content,
    )
}
