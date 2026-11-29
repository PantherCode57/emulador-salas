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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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
 * se pinta con los pies en (128 + 16·dx, 98 + 16·dz). La cámara de estos juegos está un poco
 * inclinada, así que lejos de ti la posición es aproximada. El personaje es el original (Eco o Lyra,
 * sacado de la ROM del jugador: SpritesDs), mirando hacia donde anda; va por encima de todo, así que
 * no se esconde detrás de árboles ni de casas.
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
        // Eco y Lyra, sacados de la ROM del jugador (SpritesDs).
        val hojas by produceState(emptyMap<Int, List<ImageBitmap>>()) {
            value =
                withContext(Dispatchers.IO) {
                    SpritesDs.hojas().mapValues { (_, h) ->
                        h.imagenes.map {
                            Bitmap.createBitmap(it, SpritesDs.LADO, SpritesDs.LADO, Bitmap.Config.ARGB_8888).asImageBitmap()
                        }
                    }
                }
        }
        Box(
            modifier =
                Modifier
                    .offset { IntOffset(x0.roundToInt(), y0.roundToInt()) }
                    .size(anchoArriba, altoArriba)
                    .clipToBounds(),
        ) {
            marcas.forEach { m ->
                key(m.id) { Amigo(m, escala, hojas) }
            }
        }
    }
}

@Composable
private fun Amigo(
    m: MapaDs.Marca,
    escala: Float,
    hojas: Map<Int, List<ImageBitmap>>,
) {
    // Las posiciones llegan cada segundo: se va de una a otra andando, como en el juego.
    val dx by animateFloatAsState(m.dx.toFloat(), tween(950, easing = LinearEasing), label = "dx")
    val dz by animateFloatAsState(m.dz.toFloat(), tween(950, easing = LinearEasing), label = "dz")
    if (abs(dx) > 9f || abs(dz) > 7f) return // fuera de la pantalla
    val andando = abs(dx - m.dx) > 0.01f || abs(dz - m.dz) > 0.01f
    var paso by remember { mutableIntStateOf(0) }
    LaunchedEffect(andando) {
        paso = 0
        while (andando) {
            delay(130)
            paso = (paso + 1) % 4
        }
    }
    val color = colorDe(m.id)
    val centroX = (128f + 16f * dx) * escala
    // Los pies de tu personaje están en y≈98 de la pantalla de arriba (medido en el juego).
    val pies = (98f + 16f * dz) * escala
    val imagenes = hojas[m.sexo] ?: hojas.values.firstOrNull()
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
                val lado = with(LocalDensity.current) { (SpritesDs.LADO * escala).toDp() }
                if (imagenes != null) {
                    val imagen = imagenes[(m.dir.coerceIn(0, 3)) * 4 + paso]
                    Canvas(modifier = Modifier.size(lado)) {
                        drawImage(
                            imagen,
                            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                            filterQuality = FilterQuality.None,
                        )
                    }
                } else {
                    Muneco(color, lado * 0.7f)
                }
            }
        },
    ) { medibles, restricciones ->
        val p = medibles.first().measure(restricciones.copy(minWidth = 0, minHeight = 0))
        layout(restricciones.maxWidth, restricciones.maxHeight) {
            // El sprite de 32×32 tiene los pies unos 4 píxeles por encima de su borde de abajo.
            p.place((centroX - p.width / 2f).roundToInt(), (pies - p.height + 4f * escala).roundToInt())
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
