package net.prototux.aare.ui.car

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * AARE Spirit (tuiles B) : fond animé de la tuile météo, discret et lent pour ne pas distraire au volant.
 * Soleil (halo qui respire), nuages qui dérivent, pluie, neige, brouillard, orage (éclair rare), nuit étoilée.
 * Le code est celui d'Open-Meteo (WMO).
 */
enum class Sky { CLEAR, CLOUDS, FOG, RAIN, SNOW, STORM }

fun skyFor(code: Int): Sky = when (code) {
    0, 1 -> Sky.CLEAR
    2, 3 -> Sky.CLOUDS
    45, 48 -> Sky.FOG
    in 51..67, in 80..82 -> Sky.RAIN
    in 71..77, 85, 86 -> Sky.SNOW
    in 95..99 -> Sky.STORM
    else -> Sky.CLOUDS
}

private fun skyColors(sky: Sky, day: Boolean): List<Color> = when {
    !day -> listOf(Color(0xFF060E1F), Color(0xFF0F2140))
    sky == Sky.CLEAR -> listOf(Color(0xFF1A4F86), Color(0xFF2F78B5))
    sky == Sky.STORM -> listOf(Color(0xFF101827), Color(0xFF263347))
    sky == Sky.RAIN -> listOf(Color(0xFF142338), Color(0xFF2A3E58))
    sky == Sky.SNOW -> listOf(Color(0xFF2A3E58), Color(0xFF4D6683))
    else -> listOf(Color(0xFF162B47), Color(0xFF30486A))
}

/** Particules fixes (positions tirées une fois), animées par un seul temps t ∈ [0,1). */
private class Particle(val x: Float, val y: Float, val speed: Float, val size: Float)

@Composable
fun WeatherSky(code: Int, day: Boolean, modifier: Modifier = Modifier) {
    val sky = skyFor(code)
    val colors = skyColors(sky, day)
    val transition = rememberInfiniteTransition(label = "sky")
    // Un cycle de 24 s : tout mouvement est un multiple de ce cycle, donc la boucle est sans saut.
    val t by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(24_000, easing = LinearEasing), RepeatMode.Restart), label = "t")
    val particles = remember(sky) {
        val r = Random(42)
        val count = when (sky) { Sky.RAIN, Sky.STORM -> 46; Sky.SNOW -> 34; else -> 40 }
        List(count) { Particle(r.nextFloat(), r.nextFloat(), 1f + r.nextInt(3), 0.6f + r.nextFloat() * 0.8f) }
    }
    Canvas(modifier) {
        drawRect(Brush.verticalGradient(colors))
        if (!day) stars(particles, t)
        when (sky) {
            Sky.CLEAR -> if (day) sun(t)
            Sky.CLOUDS -> clouds(t, 0.16f)
            Sky.FOG -> fog(t)
            Sky.RAIN -> { clouds(t, 0.12f); rain(particles, t, 0.28f) }
            Sky.SNOW -> { clouds(t, 0.10f); snow(particles, t) }
            Sky.STORM -> { clouds(t, 0.14f); rain(particles, t, 0.34f); flash(t) }
        }
    }
}

private fun DrawScope.sun(t: Float) {
    val c = Offset(size.width * 0.86f, size.height * 0.18f)
    val breathe = 1f + 0.08f * sin(2 * PI * t * 2).toFloat()
    val r = size.minDimension * 0.55f * breathe
    drawCircle(Brush.radialGradient(listOf(Color(0x55FFD36B), Color(0x00FFD36B)), c, r), r, c)
    drawCircle(Color(0x33FFE6A0), size.minDimension * 0.14f, c)
}

private fun DrawScope.stars(ps: List<Particle>, t: Float) {
    ps.forEachIndexed { i, p ->
        val twinkle = 0.35f + 0.35f * sin(2 * PI * (t * p.speed + i * 0.137f)).toFloat()
        drawCircle(Color.White.copy(alpha = twinkle.coerceIn(0.05f, 0.7f)), 1.1f * p.size, Offset(p.x * size.width, p.y * size.height * 0.7f))
    }
}

/**
 * Thor audit 1 : de vrais nuages (base plate et trois bosses) au lieu de cercles. Une seule forme par
 * nuage (union des contours), donc une transparence uniforme, sans zones plus claires où ils se croisent.
 */
private fun DrawScope.clouds(t: Float, alpha: Float) {
    val w = size.width; val h = size.height
    listOf(Triple(0.30f, 1f, 1.0f), Triple(0.58f, 2f, 1.25f), Triple(0.84f, 1f, 0.75f)).forEachIndexed { i, (y, laps, scale) ->
        val cw = h * 0.52f * scale
        val x = ((t * laps + i * 0.33f) % 1f) * (w + cw * 2) - cw
        drawPath(cloudPath(x, h * y, cw), Color.White.copy(alpha = alpha))
    }
}

/** Un nuage de largeur [cw], dont la base est posée en ([left], [baseY]). */
private fun cloudPath(left: Float, baseY: Float, cw: Float): Path = Path().apply {
    val bh = cw * 0.26f
    addRoundRect(RoundRect(left, baseY - bh, left + cw, baseY, CornerRadius(bh / 2, bh / 2)))
    addOval(Rect(Offset(left + cw * 0.30f, baseY - bh * 0.95f), cw * 0.20f))
    addOval(Rect(Offset(left + cw * 0.55f, baseY - bh * 1.25f), cw * 0.26f))
    addOval(Rect(Offset(left + cw * 0.78f, baseY - bh * 0.80f), cw * 0.16f))
}

private fun DrawScope.fog(t: Float) {
    val h = size.height
    for (i in 0 until 4) {
        val y = h * (0.25f + i * 0.2f) + h * 0.04f * sin(2 * PI * (t + i * 0.25f)).toFloat()
        drawRect(Color.White.copy(alpha = 0.07f), Offset(0f, y), androidx.compose.ui.geometry.Size(size.width, h * 0.09f))
    }
}

private fun DrawScope.rain(ps: List<Particle>, t: Float, alpha: Float) {
    val w = size.width; val h = size.height; val len = h * 0.07f
    val drop = Color(0xFFBFD8F2).copy(alpha = alpha)
    ps.forEach { p ->
        val y = ((p.y + t * p.speed * 6f) % 1f) * (h + len) - len
        val x = p.x * w
        drawLine(drop, Offset(x, y), Offset(x - len * 0.25f, y + len), strokeWidth = 1.4f * p.size, cap = StrokeCap.Round)
    }
}

private fun DrawScope.snow(ps: List<Particle>, t: Float) {
    val w = size.width; val h = size.height
    ps.forEachIndexed { i, p ->
        val y = ((p.y + t * p.speed) % 1f) * h
        val x = p.x * w + w * 0.02f * sin(2 * PI * (t * 3 + i * 0.21f)).toFloat()
        drawCircle(Color.White.copy(alpha = 0.55f), 2.2f * p.size, Offset(x, y))
    }
}

/** Un éclair bref et doux, deux fois par cycle (toutes les ~12 s). */
private fun DrawScope.flash(t: Float) {
    val phase = (t * 2f) % 1f
    val a = if (phase < 0.015f) 0.22f * (1f - phase / 0.015f) else 0f
    if (a > 0f) drawRect(Color.White.copy(alpha = a))
}
