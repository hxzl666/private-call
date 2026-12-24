package com.victor.privatecall

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

// Victor design law: MD3E + MaterialShapes, bold superellipse shapes,
// restrained single color (Kotatsu-like: one color, rows are rows,
// hierarchy by size/spacing), NO divider lines anywhere.
private val Accent = Color(0xFF2F6FED)

private val DarkColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    background = Color(0xFF101418),
    onBackground = Color(0xFFE8ECF1),
    surface = Color(0xFF171D24),
    onSurface = Color(0xFFE8ECF1),
    surfaceVariant = Color(0xFF1E2630),
    onSurfaceVariant = Color(0xFF9AA7B5),
    error = Color(0xFFE5484D),
    onError = Color.White,
)

private val LightColors = lightColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    background = Color(0xFFF4F6F9),
    onBackground = Color(0xFF141A21),
    surface = Color.White,
    onSurface = Color(0xFF141A21),
    surfaceVariant = Color(0xFFE7ECF2),
    onSurfaceVariant = Color(0xFF5B6B7B),
    error = Color(0xFFD92D20),
    onError = Color.White,
)

/** Bold superellipse (squircle) shape — FlClash-like, data itself never deformed. */
class SuperellipseShape(private val exponent: Double = 4.5) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path()
        val a = size.width / 2f
        val b = size.height / 2f
        val steps = 72
        for (i in 0..steps) {
            val t = 2.0 * Math.PI * i / steps
            val c = cos(t)
            val s = sin(t)
            val x = a + a * sign(c) * abs(c).pow(2.0 / exponent)
            val y = b + b * sign(s) * abs(s).pow(2.0 / exponent)
            if (i == 0) path.moveTo(x.toFloat(), y.toFloat()) else path.lineTo(x.toFloat(), y.toFloat())
        }
        path.close()
        return Outline.Generic(path)
    }
}

val Squircle = SuperellipseShape(4.5)
val SquircleSoft = SuperellipseShape(3.2)

@Composable
fun PrivateCallTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        // MaterialTheme Shapes require CornerBasedShape; bold large radii there,
        // true superellipse Squircle applied explicitly on cards/buttons/preview.
        shapes = Shapes(
            extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(percent = 28),
            small = androidx.compose.foundation.shape.RoundedCornerShape(percent = 32),
            medium = androidx.compose.foundation.shape.RoundedCornerShape(percent = 36),
            large = androidx.compose.foundation.shape.RoundedCornerShape(percent = 40),
            extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(percent = 44),
        ),
        content = content,
    )
}
