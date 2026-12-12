package com.andropc.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.andropc.desktop.data.Accents
import javax.swing.UIManager

val StatusGreen = Color(0xFF30D158)
val StatusOrange = Color(0xFFFF9F0A)
val StatusGrey = Color(0xFF8E8E93)
val StatusRed = Color(0xFFFF453A)

fun isThemeDark(themeMode: Int): Boolean = when (themeMode) {
    1, 2 -> true
    3 -> false
    else -> runCatching {
        val bg = UIManager.getColor("Panel.background")
        if (bg != null) (bg.red * 0.299 + bg.green * 0.587 + bg.blue * 0.114) < 128 else true
    }.getOrDefault(true)
}

@Composable
fun AndroPCDesktopTheme(themeMode: Int, accentIdx: Int, content: @Composable () -> Unit) {
    val dark = isThemeDark(themeMode)
    val amoled = themeMode == 2 || (themeMode == 0 && dark)
    val accent = Color(Accents.getOrElse(accentIdx) { Accents[0] }.second)

    val scheme = if (dark) {
        darkColorScheme(
            primary = accent,
            onPrimary = Color.White,
            background = if (amoled) Color(0xFF000000) else Color(0xFF0E0E12),
            surface = if (amoled) Color(0xFF111114) else Color(0xFF18181D),
            surfaceVariant = if (amoled) Color(0xFF1D1D24) else Color(0xFF23232C),
            onBackground = Color(0xFFF5F5F7),
            onSurface = Color(0xFFF5F5F7),
            outline = Color(0xFF2F2F38),
        )
    } else {
        lightColorScheme(
            primary = accent,
            onPrimary = Color.White,
            background = Color(0xFFF4F4F8),
            surface = Color.White,
            surfaceVariant = Color(0xFFE9E9F0),
            onBackground = Color(0xFF111114),
            onSurface = Color(0xFF111114),
            outline = Color(0xFFD0D0DA),
        )
    }
    MaterialTheme(colorScheme = scheme, typography = DesktopTypography, content = content)
}

private val DesktopTypography = Typography(
    titleLarge = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp),
    bodyMedium = TextStyle(fontSize = 13.sp),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
)
