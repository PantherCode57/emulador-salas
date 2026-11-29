package com.swordfish.lemuroid.app.mobile.feature.online

import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Los personajes originales del protagonista (Eco y Lyra), sacados de la ROM del propio jugador al
 * abrir el juego: la app no lleva ningún dibujo del juego. Es lo que hace GBA-PK en GBA.
 *
 * En la ROM de HeartGold y SoulSilver los personajes del mapa están en a/0/8/1 (un NARC con una
 * textura BTX0 por personaje); los del protagonista se llaman «hero» y «heroine». Cada uno tiene 32
 * imágenes de 32×32: 4 por dirección (arriba, abajo, izquierda, derecha; quieto, paso, quieto,
 * paso) y luego las de correr.
 */
object SpritesDs {
    /** Abre la ROM del juego que se está jugando (lo pone GameViewModelRetroGameView). */
    @Volatile
    var abrirRom: (() -> FileChannel?)? = null

    /** Las 16 imágenes de andar (ARGB, 32×32): [dirección × 4 + paso]. */
    class Hoja(val imagenes: List<IntArray>)

    const val LADO = 32

    @Volatile
    private var cache: Map<Int, Hoja>? = null

    /** 0: el chico (hero), 1: la chica (heroine). Vacío si no se puede leer la ROM. */
    fun hojas(): Map<Int, Hoja> {
        cache?.let { return it }
        val res =
            runCatching {
                abrirRom?.invoke()?.use { leerHojas(it) } ?: emptyMap()
            }.onFailure { Timber.e(it, "Mapa DS: no se pudieron leer los personajes de la ROM") }
                .getOrDefault(emptyMap())
        if (res.isNotEmpty()) cache = res
        return res
    }

    fun leerHojas(rom: FileChannel): Map<Int, Hoja> {
        val cab = leer(rom, 0, 0x50)
        val fnt = cab.getInt(0x40).toLong()
        val fat = cab.getInt(0x48).toLong()
        val id = buscarArchivo(rom, fnt, listOf("a", "0", "8", "1")) ?: return emptyMap()
        val ent = leer(rom, fat + 8L * id, 8)
        val inicio = ent.getInt(0).toLong() and 0xFFFFFFFFL
        val fin = ent.getInt(4).toLong() and 0xFFFFFFFFL
        val narc = leer(rom, inicio, (fin - inicio).toInt())
        val archivos = narc(narc)
        val res = HashMap<Int, Hoja>()
        for ((sexo, nombre) in listOf(0 to "hero", 1 to "heroine")) {
            for (a in archivos) {
                val hoja = runCatching { hoja(a, nombre) }.getOrNull() ?: continue
                res[sexo] = hoja
                break
            }
        }
        return res
    }

    private fun leer(
        rom: FileChannel,
        pos: Long,
        n: Int,
    ): ByteBuffer {
        val b = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        var p = pos
        while (b.hasRemaining()) {
            val k = rom.read(b, p)
            if (k <= 0) break
            p += k
        }
        b.flip()
        return b
    }

    /** El número de archivo de una ruta en la tabla de nombres de la ROM (FNT). */
    private fun buscarArchivo(
        rom: FileChannel,
        fnt: Long,
        ruta: List<String>,
    ): Int? {
        var dir = 0
        for ((i, parte) in ruta.withIndex()) {
            val d = leer(rom, fnt + 8L * dir, 8)
            var p = fnt + (d.getInt(0).toLong() and 0xFFFFFFFFL)
            var archivo = d.getShort(4).toInt() and 0xFFFF
            var encontrado = false
            while (true) {
                val l = leer(rom, p, 1).get(0).toInt() and 0xFF
                p++
                if (l == 0) break
                val largo = l and 0x7F
                val nombre = String(leer(rom, p, largo).array(), Charsets.ISO_8859_1)
                p += largo
                if (l < 0x80) {
                    if (nombre == parte && i == ruta.lastIndex) return archivo
                    archivo++
                } else {
                    val sub = leer(rom, p, 2).getShort(0).toInt() and 0xFFF
                    p += 2
                    if (nombre == parte && i < ruta.lastIndex) {
                        dir = sub
                        encontrado = true
                        break
                    }
                }
            }
            if (!encontrado) return null
        }
        return null
    }

    /** Los archivos de un NARC. */
    private fun narc(b: ByteBuffer): List<ByteBuffer> {
        var p = b.getShort(12).toInt() and 0xFFFF
        val tamFat = b.getInt(p + 4)
        val n = b.getShort(p + 8).toInt() and 0xFFFF
        val entradas = (0 until n).map { b.getInt(p + 12 + 8 * it) to b.getInt(p + 16 + 8 * it) }
        p += tamFat
        p += b.getInt(p + 4) // BTNF
        val datos = p + 8 // GMIF
        return entradas.map { (a, e) ->
            val s = b.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            s.position(datos + a).limit(datos + e)
            s.slice().order(ByteOrder.LITTLE_ENDIAN)
        }
    }

    private class Lista(val entradas: List<Int>, val nombres: List<String>)

    private fun lista(
        t: ByteBuffer,
        off: Int,
        tamEntrada: Int,
    ): Lista {
        val n = t.get(off + 1).toInt() and 0xFF
        val datos = off + 4 + 8 + 4 * n + 4
        val nombresEn = datos + n * tamEntrada
        val entradas = (0 until n).map { datos + it * tamEntrada }
        val nombres =
            (0 until n).map { k ->
                val bytes = ByteArray(16) { t.get(nombresEn + 16 * k + it) }
                String(bytes, Charsets.ISO_8859_1).trimEnd('\u0000')
            }
        return Lista(entradas, nombres)
    }

    /** La hoja de un personaje si este BTX0 es el que se llama así. */
    fun hoja(
        btx: ByteBuffer,
        nombre: String,
    ): Hoja? {
        if (btx.limit() < 0x14 || btx.get(0) != 'B'.code.toByte() || btx.get(3) != '0'.code.toByte()) return null
        val t0 = btx.getInt(0x10)
        val t = btx.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        t.position(t0)
        val tex = t.slice().order(ByteOrder.LITTLE_ENDIAN)
        val defTex = tex.getShort(0x0E).toInt() and 0xFFFF
        val datosTex = tex.getInt(0x14)
        val defPal = tex.getInt(0x34)
        val datosPal = tex.getInt(0x38)
        val paletas = lista(tex, defPal, 4)
        if (paletas.nombres.firstOrNull() != nombre) return null
        val paleta = datosPal + (tex.getShort(paletas.entradas[0]).toInt() and 0xFFFF) * 8
        val texturas = lista(tex, defTex, 8)
        val orden =
            texturas.nombres.indices.sortedBy { texturas.nombres[it].substringAfterLast('.').toIntOrNull() ?: 999 }
        val imagenes =
            orden.take(16).map { i ->
                val e = texturas.entradas[i]
                val off = datosTex + (tex.getShort(e).toInt() and 0xFFFF) * 8
                val par = tex.getShort(e + 2).toInt() and 0xFFFF
                imagen(tex, off, par, paleta)
            }
        return if (imagenes.size == 16) Hoja(imagenes) else null
    }

    private fun imagen(
        t: ByteBuffer,
        off: Int,
        par: Int,
        paleta: Int,
    ): IntArray {
        val w = 8 shl ((par shr 4) and 7)
        val h = 8 shl ((par shr 7) and 7)
        val bpp =
            when ((par shr 10) and 7) {
                2 -> 2
                3 -> 4
                4 -> 8
                else -> return IntArray(LADO * LADO)
            }
        val transparente = (par shr 13) and 1 == 1
        val mascara = (1 shl bpp) - 1
        val res = IntArray(LADO * LADO)
        for (y in 0 until minOf(h, LADO)) {
            for (x in 0 until minOf(w, LADO)) {
                val bit = (y * w + x) * bpp
                val v = ((t.get(off + bit / 8).toInt() and 0xFF) shr (bit % 8)) and mascara
                if (v == 0 && transparente) continue
                val c = t.getShort(paleta + 2 * v).toInt() and 0xFFFF
                val r = (c and 31) shl 3
                val g = ((c shr 5) and 31) shl 3
                val b = ((c shr 10) and 31) shl 3
                res[y * LADO + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return res
    }
}
