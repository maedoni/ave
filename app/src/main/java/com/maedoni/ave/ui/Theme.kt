package com.maedoni.ave.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Accent = Color(0xFFE8B86D)
val Surface1 = Color(0xFF151515)
val Surface2 = Color(0xFF242424)
val Muted = Color(0xFF8A8A8A)

@Composable
fun AveTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent,
            onPrimary = Color.Black,
            background = Color.Black,
            surface = Surface1,
            surfaceVariant = Surface2,
            onSurface = Color.White,
            onBackground = Color.White,
        ),
        content = content,
    )
}
