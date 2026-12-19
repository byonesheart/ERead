package com.eyue.reader.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

internal fun inkPalette(dark: Boolean) = (if (dark) DarkAppColors else LightAppColors).run {
    val paper = Color(if (dark) 0xFF201F1B else 0xFFF7F2E7)
    val sheet = Color(if (dark) 0xFF2C2A25 else 0xFFFFFCF4)
    val ink = Color(if (dark) 0xFFEDE6D6 else 0xFF262922)
    val seal = Color(if (dark) 0xFFFFA38B else 0xFFA33320)
    val wash = Color(if (dark) 0xFF423F36 else 0xFFE9E3D5)
    val mist = Color(if (dark) 0xFFC3BCAD else 0xFF635F55)
    copy(background = paper, surface = sheet, onSurface = ink, onBackground = ink,
        primary = seal, secondary = seal, primaryContainer = wash, secondaryContainer = wash,
        onPrimaryContainer = ink, onSecondaryContainer = ink, surfaceVariant = wash,
        onSurfaceVariant = mist, outline = mist, outlineVariant = wash, surfaceTint = seal,
        surfaceContainer = paper, surfaceContainerLow = sheet, surfaceContainerHigh = wash,
        surfaceContainerHighest = wash, surfaceContainerLowest = sheet)
}

internal val inkType = Typography().run {
    fun androidx.compose.ui.text.TextStyle.song() = copy(fontFamily = FontFamily.Serif)
    copy(displayLarge = displayLarge.song(),
        displayMedium = displayMedium.song(),
        displaySmall = displaySmall.song(),
        headlineLarge = headlineLarge.song(),
        headlineMedium = headlineMedium.song(),
        headlineSmall = headlineSmall.song(),
        titleLarge = titleLarge.song(),
        titleMedium = titleMedium.song(),
        titleSmall = titleSmall.song(),
        bodyLarge = bodyLarge.song(),
        bodyMedium = bodyMedium.song(),
        bodySmall = bodySmall.song(),
        labelLarge = labelLarge.song(),
        labelMedium = labelMedium.song(),
        labelSmall = labelSmall.song())
}

// 24-unit pen strokes. The open page echoes the three arms of the E阅 mark.
@Composable
internal fun inkGlyph(name: String, label: String?, modifier: Modifier, tint: Color): Boolean {
    if (name !in setOf("MenuBook", "LibraryBooks", "Tune", "Brush", "Bookmark", "BookmarkBorder", "Search", "Add")) return false
    val seal = androidx.compose.material3.MaterialTheme.colorScheme.primary
    Canvas(modifier.size(24.dp).semantics { if (label != null) contentDescription = label }) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            fun brush(x: Float, y: Float, u: Float, v: Float, w: Float = 1.9f) {
                val d = kotlin.math.hypot(u-x,v-y)
                val a = (y-v)*w/d
                val b = (u-x)*w/d
                drawPath(Path().apply {
                    moveTo(x,y)
                    quadraticTo((x+u)/2+a,(y+v)/2+b,u,v)
                    lineTo(x-a*.7f,y-b*.7f)
                    close()
                }, tint)
            }
            when (name) {
                "MenuBook" -> {
                    drawPath(Path().apply {
                        moveTo(2f,6f); quadraticTo(7f,2f,12f,7f); quadraticTo(16f,3f,21f,4f)
                        lineTo(21f,19f); quadraticTo(16f,17f,12f,21f)
                        quadraticTo(8f,17f,2f,20f); close()
                    }, tint, style = Stroke(1.5f))
                    brush(12f,7f,12f,21f); brush(3f,12f,10f,11f); brush(18f,6f,18f,16f,1f)
                    drawRect(seal, Offset(14f,14f), Size(2.5f,2.5f))
                }
                "LibraryBooks" -> {
                    drawRect(tint, Offset(2f,2f), Size(20f,20f), style = Stroke(1.6f))
                    for (x in listOf(6f,10f,14f)) brush(x,6f,if (x==14f) 18f else x,18f,2.5f)
                    brush(5f,18f,20f,18f,1f)
                }
                "Tune","Brush" -> {
                    drawOval(tint, Offset(2f,10f), Size(18f,11f), style = Stroke(1.7f))
                    brush(21f,3f,11f,13f,2.5f); brush(12f,13f,6f,17f,3.6f)
                    drawRect(seal,Offset(3f,4f),Size(3f,3f))
                }
                "Search" -> {
                    drawCircle(tint,6.7f,Offset(10f,10f),style=Stroke(1.6f))
                    brush(15f,15f,22f,22f,2.7f)
                }
                "Add" -> { brush(3f,12f,22f,11f); brush(12f,3f,12f,22f) }
                else -> drawPath(Path().apply {
                    moveTo(6f,3f); lineTo(18f,3f); lineTo(18f,21f); lineTo(12f,16f); lineTo(6f,21f); close()
                },tint,style=if(name=="Bookmark") androidx.compose.ui.graphics.drawscope.Fill else Stroke(1.6f))
            }
        }
    }
    return true
}
