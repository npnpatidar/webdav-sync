package com.webdavsync.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// Design tokens (spacing / radii / extended semantic colours).
object AppSpacing {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
}

object AppRadii {
    val small = 8.dp
    val card = 12.dp
    val large = 16.dp
    val pill = 100.dp
}

@Immutable
data class AppExtraColors(
    val success: Color,
    val warning: Color,
    val card: Color,
    val cardBorder: Color,
)

private val LightExtra = AppExtraColors(
    success = Color(0xFF2E7D32),
    warning = Color(0xFF8A5300),
    card = Color(0xFFEFF4F3),
    cardBorder = Color(0xFFBFC9C7),
)

private val DarkExtra = AppExtraColors(
    success = Color(0xFF7BD88F),
    warning = Color(0xFFFFB77C),
    card = Color(0xFF161E1D),
    cardBorder = Color(0xFF3F4948),
)

private val LocalExtraColors = staticCompositionLocalOf { LightExtra }

object AppTheme {
    val extra: AppExtraColors
        @Composable
        @ReadOnlyComposable
        get() = LocalExtraColors.current
}

// "Tidal teal" scheme: teal reads as secure + in-motion for a self-hosted
// sync tool and replaces the default M3 purple baseline.
private val LightColors = lightColorScheme(
    primary = Color(0xFF006A6A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF6FF7E6),
    onPrimaryContainer = Color(0xFF00201E),
    secondary = Color(0xFF4A6360),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCDE8E4),
    onSecondaryContainer = Color(0xFF071F1C),
    tertiary = Color(0xFF505B8A),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDCE1FF),
    onTertiaryContainer = Color(0xFF131A3F),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF93000A),
    background = Color(0xFFF6FAF9),
    onBackground = Color(0xFF191D1D),
    surface = Color(0xFFF6FAF9),
    onSurface = Color(0xFF191D1D),
    surfaceDim = Color(0xFFD5DCDA),
    surfaceBright = Color(0xFFF6FAF9),
    inverseSurface = Color(0xFF2B3231),
    inverseOnSurface = Color(0xFFEFF4F3),
    inversePrimary = Color(0xFF4CDAD4),
    scrim = Color(0xFF000000),
    surfaceVariant = Color(0xFFDCE4E2),
    onSurfaceVariant = Color(0xFF3F4948),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFEFF4F3),
    surfaceContainer = Color(0xFFE8EFED),
    surfaceContainerHigh = Color(0xFFE2E9E7),
    surfaceContainerHighest = Color(0xFFDCE4E2),
    outline = Color(0xFF6F7978),
    outlineVariant = Color(0xFFBFC9C7),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF4CDAD4),
    onPrimary = Color(0xFF003737),
    primaryContainer = Color(0xFF00504E),
    onPrimaryContainer = Color(0xFF6FF7E8),
    secondary = Color(0xFFB0CCC8),
    onSecondary = Color(0xFF1D3532),
    secondaryContainer = Color(0xFF334B48),
    onSecondaryContainer = Color(0xFFCDE8E4),
    tertiary = Color(0xFFBCC6FF),
    onTertiary = Color(0xFF232C59),
    tertiaryContainer = Color(0xFF39406B),
    onTertiaryContainer = Color(0xFFDCE1FF),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0E1514),
    onBackground = Color(0xFFDDE4E2),
    surface = Color(0xFF0E1514),
    onSurface = Color(0xFFDDE4E2),
    surfaceDim = Color(0xFF0E1514),
    surfaceBright = Color(0xFF343C3B),
    inverseSurface = Color(0xFFDDE4E2),
    inverseOnSurface = Color(0xFF1A2322),
    inversePrimary = Color(0xFF006969),
    scrim = Color(0xFF000000),
    surfaceVariant = Color(0xFF303938),
    onSurfaceVariant = Color(0xFFBFC9C7),
    surfaceContainerLowest = Color(0xFF090F0F),
    surfaceContainerLow = Color(0xFF161E1D),
    surfaceContainer = Color(0xFF1A2322),
    surfaceContainerHigh = Color(0xFF252E2D),
    surfaceContainerHighest = Color(0xFF303938),
    outline = Color(0xFF899391),
    outlineVariant = Color(0xFF3F4948),
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private fun appTypography(): Typography {
    val base = Typography()
    return base.copy(
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    )
}

@Composable
fun WebDavSyncTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val extra = if (darkTheme) DarkExtra else LightExtra
    CompositionLocalProvider(LocalExtraColors provides extra) {
        MaterialTheme(
            colorScheme = if (darkTheme) DarkColors else LightColors,
            typography = appTypography(),
            shapes = AppShapes,
            content = content,
        )
    }
}
