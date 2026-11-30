package io.github.hackwoodl.instafocus.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// 低饱和 Instagram 梅红 Material 3 配色方案（系统不支持动态取色时的回退与 Preview 基准）
private val InstaDarkColors = darkColorScheme(
    primary = Color(0xFFF4A1BE),
    onPrimary = Color(0xFF420820),
    primaryContainer = Color(0xFF5A1A36),
    onPrimaryContainer = Color(0xFFFFD9E6),
    secondary = Color(0xFFE0BEC9),
    onSecondary = Color(0xFF3E262F),
    secondaryContainer = Color(0xFF4E323D),
    onSecondaryContainer = Color(0xFFFFD9E6),
    tertiary = Color(0xFFCEB8F0),
    onTertiary = Color(0xFF2E1E4A),
    background = Color(0xFF0E1014),
    onBackground = Color(0xFFE6E8EC),
    surface = Color(0xFF0E1014),
    onSurface = Color(0xFFE6E8EC),
    surfaceContainerLowest = Color(0xFF090B0E),
    surfaceContainerLow = Color(0xFF15181E),
    surfaceContainer = Color(0xFF1A1E25),
    surfaceContainerHigh = Color(0xFF222730),
    surfaceContainerHighest = Color(0xFF2C323D),
    onSurfaceVariant = Color(0xFF9EA6B2),
    outline = Color(0xFF454D5A),
    outlineVariant = Color(0xFF2C333E),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF531E21),
    onErrorContainer = Color(0xFFFFDAD6)
)

private val InstaLightColors = lightColorScheme(
    primary = Color(0xFFC1356B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDCE8),
    onPrimaryContainer = Color(0xFF3E051C),
    secondary = Color(0xFF72555F),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFED9E6),
    onSecondaryContainer = Color(0xFF2A151D),
    tertiary = Color(0xFF614788),
    onTertiary = Color(0xFFFFFFFF),
    background = Color(0xFFFAFAFC),
    onBackground = Color(0xFF1A1C20),
    surface = Color(0xFFFAFAFC),
    onSurface = Color(0xFF1A1C20),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF3F4F7),
    surfaceContainer = Color(0xFFEDEEF2),
    surfaceContainerHigh = Color(0xFFE7E9EE),
    surfaceContainerHighest = Color(0xFFE0E2E8),
    onSurfaceVariant = Color(0xFF555C68),
    outline = Color(0xFF7D8490),
    outlineVariant = Color(0xFFD2D6DE)
)

@Composable
fun InstaFocusTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> InstaDarkColors
        else -> InstaLightColors
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
