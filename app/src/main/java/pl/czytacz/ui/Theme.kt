package pl.czytacz.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFF8D4E2A), onPrimary = Color.White,
    secondary = Color(0xFF6D5D4B), surface = Color(0xFFFFF8F3), background = Color(0xFFFFF8F3),
)
private val Dark = darkColorScheme(
    primary = Color(0xFFFFB68F), onPrimary = Color(0xFF4F2500),
    secondary = Color(0xFFD8C3AD), surface = Color(0xFF1B1612), background = Color(0xFF1B1612),
)

@Composable
fun CzytaczTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
