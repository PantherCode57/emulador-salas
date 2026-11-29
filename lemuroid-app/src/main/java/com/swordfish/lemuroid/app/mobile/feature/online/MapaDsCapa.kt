package com.swordfish.lemuroid.app.mobile.feature.online

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pinta a los amigos de la sala encima de la pantalla de arriba de HeartGold y SoulSilver.
 *
 * En el mapa la cámara sigue a tu personaje: está siempre en el centro de la pantalla de arriba
 * (256×192, casillas de 16 píxeles). Así que un amigo que está dx casillas a la derecha y dz abajo
 * se pinta en (128 + 16·dx, 100 + 16·dz). La cámara de estos juegos está un poco inclinada, así que
 * lejos de ti la posición es aproximada. El muñeco es nuestro (no un sprite del juego) y va por
 * encima de todo: no se esconde detrás de árboles ni de casas.
 *
 * ladoALado: las pantallas de la DS una al lado de la otra (512×192) en vez de una encima de otra
 * (256×384, lo normal en el móvil).
 */
@Composable
fun MapaDsCapa(
    marcas: List<MapaDs.Marca>,
    ladoALado: Boolean,
    modifier: Modifier = Modifier,
) {
    if (marcas.isEmpty()) return
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val ancho = constraints.maxWidth.toFloat()
        val alto = constraints.maxHeight.toFloat()
        val (juegoAncho, juegoAlto) = if (ladoALado) 512f to 192f else 256f to 384f
        val escala = min(ancho / juegoAncho, alto / juegoAlto)
        // La pantalla de arriba, en píxeles de la vista (el juego va centrado y sin deformar).
        val x0 = (ancho - juegoAncho * escala) / 2f
        val y0 = (alto - juegoAlto * escala) / 2f
        val densidad = LocalDensity.current
        val anchoArriba = with(densidad) { (256f * escala).toDp() }
        val altoArriba = with(densidad) { (192f * escala).toDp() }
        Box(
            modifier =
                Modifier
                    .offset { IntOffset(x0.roundToInt(), y0.roundToInt()) }
                    .size(anchoArriba, altoArriba)
                    .clipToBounds(),
        ) {
            marcas.forEach { m ->
                key(m.id) { Amigo(m, escala) }
            }
        }
    }
}

@Composable
private fun Amigo(
    m: MapaDs.Marca,
    escala: Float,
) {
    // Las posiciones llegan cada segundo: se va de una a otra andando, como en el juego.
    val dx by animateFloatAsState(m.dx.toFloat(), tween(950, easing = LinearEasing), label = "dx")
    val dz by animateFloatAsState(m.dz.toFloat(), tween(950, easing = LinearEasing), label = "dz")
    if (abs(dx) > 9f || abs(dz) > 7f) return // fuera de la pantalla
    val color = colorDe(m.id)
    val casilla = 16f * escala
    val centroX = (128f + 16f * dx) * escala
    val pies = (100f + 16f * dz + 8f) * escala
    Layout(
        content = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    m.nombre,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier
                            .background(color.copy(alpha = 0.85f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                )
                Muneco(color, with(LocalDensity.current) { (casilla * 1.4f).toDp() })
            }
        },
    ) { medibles, restricciones ->
        val p = medibles.first().measure(restricciones.copy(minWidth = 0, minHeight = 0))
        layout(restricciones.maxWidth, restricciones.maxHeight) {
            p.place((centroX - p.width / 2f).roundToInt(), (pies - p.height).roundToInt())
        }
    }
}

/** Un muñequito de entrenador hecho a mano: sombra, cuerpo, cabeza y gorra del color del amigo. */
@Composable
private fun Muneco(
    color: Color,
    alto: androidx.compose.ui.unit.Dp,
) {
    Canvas(modifier = Modifier.size(alto * 0.8f, alto)) {
        val w = size.width
        val h = size.height
        drawOval(Color.Black.copy(alpha = 0.3f), Offset(w * 0.15f, h * 0.86f), Size(w * 0.7f, h * 0.14f))
        drawRoundRect(color, Offset(w * 0.25f, h * 0.45f), Size(w * 0.5f, h * 0.45f), CornerRadius(w * 0.15f))
        drawCircle(Color(0xFFFFE0C0), radius = w * 0.24f, center = Offset(w * 0.5f, h * 0.32f))
        drawRoundRect(color, Offset(w * 0.24f, h * 0.08f), Size(w * 0.52f, h * 0.16f), CornerRadius(w * 0.1f))
        drawRect(color, Offset(w * 0.5f, h * 0.18f), Size(w * 0.34f, h * 0.06f))
        drawCircle(Color.White, radius = w * 0.07f, center = Offset(w * 0.5f, h * 0.62f))
    }
}

private val colores =
    listOf(Color(0xFFE53935), Color(0xFF1E88E5), Color(0xFF43A047), Color(0xFFFB8C00), Color(0xFF8E24AA))

private fun colorDe(id: String) = colores[(id.hashCode() and 0x7fffffff) % colores.size]
