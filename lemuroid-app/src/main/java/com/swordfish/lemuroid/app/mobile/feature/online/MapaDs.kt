package com.swordfish.lemuroid.app.mobile.feature.online

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Salas de DS (HeartGold y SoulSilver): veros por el mapa. Lo mismo que consola/pokemon/ds_mapa.go,
 * pero aquí no se puede leer la memoria del núcleo suelta: se pide una partida rápida (en ella va la
 * memoria principal de la DS entera, 4 MB) y se busca en ella.
 *
 * - La memoria principal es el trozo de la partida rápida que tiene la cabecera del juego en
 *   0x3FFE00 (la DS la copia ahí al arrancar: «POKEMON SS», «IPGS»…).
 * - La partida en la memoria: los bytes del nombre, el ID y el SID del .srm (bloque pequeño, 0x64).
 *   En ese bloque, en 0x1234, el mapa en el que estás y la casilla por la que entraste.
 * - El personaje: en esa casilla, al cargar o al entrar por una puerta, un objeto del mapa con la
 *   casilla (x, altura, z en s32) y cerca su posición fina (fx32, 16 unidades por casilla).
 * - Tu mapa y tu casilla van por la sala (puerto 4097, que lleva el enlace) y los de los amigos se
 *   enseñan con un aviso en pantalla.
 *
 * Funciona entre HeartGold y SoulSilver (mismos mapas) y con la consola.
 */
class MapaDs(
    private val anfitrion: Boolean,
    private val id: String,
    private val nombre: String,
    /** La partida rápida del núcleo (null si ahora no se puede). */
    private val leerEstado: suspend () -> ByteArray?,
    /** La partida del juego (.srm). */
    private val leerPartida: suspend () -> ByteArray?,
    private val avisar: (String) -> Unit,
    /** Los amigos que están en tu mapa, para pintarlos encima del juego (MapaDsCapa). */
    private val marcas: (List<Marca>) -> Unit = {},
) {
    /** Un amigo en tu mapa: cuántas casillas está a tu derecha (dx) y abajo (dz). */
    data class Marca(val id: String, val nombre: String, val dx: Int, val dz: Int, val sexo: Int, val dir: Int)

    private var trabajo: Job? = null

    @Volatile
    private var activo = false
    private var centralita: ServerSocket? = null
    private var conexion: Socket? = null
    private val salida = LinkedBlockingQueue<String>(4)
    private val amigos = ConcurrentHashMap<String, Posicion>()

    data class Posicion(
        val id: String,
        val nombre: String,
        val estado: String,
        val mapa: Int,
        val x: Int,
        val z: Int,
        val t: Long,
        /** 0 chico, 1 chica (para pintar a Eco o a Lyra). */
        val sexo: Int = 0,
        /** Hacia dónde mira: 0 arriba, 1 abajo, 2 izquierda, 3 derecha. */
        val dir: Int = 1,
    ) {
        fun json(): String =
            JSONObject()
                .put("id", id).put("nombre", nombre).put("estado", estado)
                .put("mapa", mapa).put("x", x).put("z", z).put("t", t).put("sexo", sexo).put("dir", dir)
                .toString()

        companion object {
            fun de(linea: String): Posicion? =
                runCatching {
                    val j = JSONObject(linea)
                    Posicion(
                        j.optString("id"), j.optString("nombre"), j.optString("estado"),
                        j.optInt("mapa"), j.optInt("x"), j.optInt("z"), j.optLong("t"),
                        j.optInt("sexo"), j.optInt("dir", 1),
                    )
                }.getOrNull()
        }
    }

    fun empezar(scope: CoroutineScope) {
        if (trabajo != null) return
        activo = true
        if (anfitrion) thread(name = "mapa-ds-centralita", isDaemon = true) { abrirCentralita() }
        thread(name = "mapa-ds-conexion", isDaemon = true) { conectar() }
        trabajo = scope.launch(Dispatchers.Default) { seguir() }
    }

    fun parar() {
        marcas(emptyList())
        activo = false
        trabajo?.cancel()
        trabajo = null
        runCatching { centralita?.close() }
        runCatching { conexion?.close() }
    }

    // ---- El seguimiento -------------------------------------------------------------------------

    private suspend fun seguir() {
        var yo = Posicion(id, nombre, "buscando", 0, 0, 0, 0)
        var base = -1 // dónde empieza la memoria de la DS en la partida rápida
        var bloque = -1
        var jugador = -1
        var vigilados = emptyList<Int>()
        var ultimoMapa = -1
        var ultimoTexto = ""
        var proximaBusqueda = 0L
        var candidatasBase = emptyList<Int>()
        delay(8000) // que arranque el juego
        avisar("Sala DS: buscándote en el mapa…")
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            delay(CADA_MS)
            val estado = leerEstado() ?: continue
            val ahora = System.currentTimeMillis()
            if (base < 0 || !esCabecera(estado, base)) {
                bloque = -1
                // La cabecera puede salir más de una vez en la partida rápida: vale la memoria en
                // la que luego esté también tu partida.
                val bases = buscarMemorias(estado)
                if (bases.isEmpty()) continue
                val codigo = String(estado, bases[0] + CABECERA + 12, 4, Charsets.ISO_8859_1)
                if (!codigo.startsWith("IPK") && !codigo.startsWith("IPG")) {
                    Timber.i("Mapa DS: el juego es %s, no HeartGold ni SoulSilver", codigo)
                    return
                }
                base = bases[0]
                proximaBusqueda = 0
                candidatasBase = bases
            }
            if (bloque < 0 && ahora >= proximaBusqueda) {
                proximaBusqueda = ahora + 8_000
                // Con el .srm si el núcleo lo da; si no (melonDS y DeSmuME guardan la partida por su
                // cuenta), por cómo es el bloque de la partida.
                val firma = firmaPartida(leerPartida())
                for (b in candidatasBase) {
                    val encontrado = if (firma != null) buscarBloque(estado, b, firma) else -1
                    val bueno = if (encontrado >= 0) encontrado else buscarBloqueSinPartida(estado, b)
                    if (bueno >= 0) {
                        base = b
                        bloque = bueno
                        break
                    }
                }
                if (bloque < 0) {
                    yo = yo.copy(estado = "sin-partida")
                    Timber.i("Mapa DS: no encuentro la partida en la memoria (¿aún en el menú del juego?)")
                } else {
                    Timber.i("Mapa DS: memoria en %x, partida en %x (con .srm: %s)", base, bloque, firma != null)
                }
            }
            val ram = ByteBuffer.wrap(estado, base, TAM_RAM).slice().order(ByteOrder.LITTLE_ENDIAN)
            if (bloque >= 0) {
                val mapa = ram.getInt(bloque + OFF_MAPA)
                val lx = ram.getInt(bloque + OFF_MAPA + 8)
                val lz = ram.getInt(bloque + OFF_MAPA + 12)
                if (mapa != ultimoMapa) {
                    ultimoMapa = mapa
                    if (jugador < 0 || !conFx(ram, jugador, ram.getInt(jugador), ram.getInt(jugador + 8))) {
                        val saltar = bloque until bloque + TAM_BLOQUE
                        vigilados = candidatos(ram, lx, lz, saltar)
                        if (vigilados.isEmpty() && yo.estado == "ok") vigilados = candidatos(ram, yo.x, yo.z, saltar)
                        jugador = -1
                        Timber.i("Mapa DS: mapa %d, casilla %d,%d: %d posibles", mapa, lx, lz, vigilados.size)
                    } else {
                        vigilados = listOf(jugador)
                    }
                }
                jugador = vigilados.firstOrNull { it == jugador && conFx(ram, it, ram.getInt(it), ram.getInt(it + 8)) }
                    ?: vigilados.firstOrNull { conFx(ram, it, ram.getInt(it), ram.getInt(it + 8)) }
                    ?: -1
                yo =
                    if (jugador >= 0) {
                        if (yo.estado != "ok") avisar("Sala DS: ¡te veo! Tus amigos ya saben dónde estás")
                        val nx = ram.getInt(jugador)
                        val nz = ram.getInt(jugador + 8)
                        val dir =
                            when {
                                yo.estado != "ok" || yo.mapa != mapa -> yo.dir
                                nz < yo.z -> 0
                                nz > yo.z -> 1
                                nx < yo.x -> 2
                                nx > yo.x -> 3
                                else -> yo.dir
                            }
                        val sexo = (ram.get(bloque + 0x7C).toInt() and 0xFF).coerceIn(0, 1)
                        yo.copy(estado = "ok", mapa = mapa, x = nx, z = nz, dir = dir, sexo = sexo)
                    } else {
                        yo.copy(estado = "buscando", mapa = mapa)
                    }
            }
            yo = yo.copy(t = ahora)
            salida.offer(yo.json())
            amigos.values.removeAll { ahora - it.t > 15_000 }
            val lista = amigos.values.toList()
            marcas(marcasDe(yo, lista))
            // Los avisos solo cuando cambia algo (dónde está cada uno ya se ve en el mapa).
            val texto = textoAmigos(yo, lista).first
            if (texto.isNotEmpty() && texto != ultimoTexto) {
                avisar(texto)
                ultimoTexto = texto
            }
        }
    }

    // ---- La sala ----------------------------------------------------------------------------------

    /** La del anfitrión: reparte cada línea a todos los demás. */
    private fun abrirCentralita() {
        val ss =
            try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PUERTO))
                }
            } catch (e: Exception) {
                Timber.e(e, "Mapa DS: no se pudo abrir la centralita")
                return
            }
        centralita = ss
        val conexiones = CopyOnWriteArrayList<Pair<Socket, OutputStream>>()
        while (!ss.isClosed) {
            val c = runCatching { ss.accept() }.getOrNull() ?: break
            val par = c to c.getOutputStream()
            conexiones.add(par)
            thread(name = "mapa-ds-amigo", isDaemon = true) {
                runCatching {
                    BufferedReader(InputStreamReader(c.getInputStream())).forEachLine { linea ->
                        if (linea.length > 4096) return@forEachLine
                        val bytes = (linea + "\n").toByteArray()
                        conexiones.forEach { (otro, s) -> if (otro !== c) runCatching { s.write(bytes) } }
                    }
                }
                conexiones.remove(par)
                runCatching { c.close() }
            }
        }
        conexiones.forEach { runCatching { it.first.close() } }
    }

    /** Manda lo nuestro y recibe lo de los demás; si se corta, vuelve a conectar. */
    private fun conectar() {
        while (activo) {
            val s =
                try {
                    Socket().apply { connect(InetSocketAddress("127.0.0.1", PUERTO), 3000) }
                } catch (e: Exception) {
                    Thread.sleep(2000)
                    continue
                }
            conexion = s
            val lector =
                thread(name = "mapa-ds-lector", isDaemon = true) {
                    runCatching {
                        BufferedReader(InputStreamReader(s.getInputStream())).forEachLine { linea ->
                            val p = Posicion.de(linea) ?: return@forEachLine
                            if (p.id.isNotEmpty() && p.id != id) amigos[p.id] = p
                        }
                    }
                    runCatching { s.close() }
                }
            try {
                val out = s.getOutputStream()
                while (lector.isAlive && activo) {
                    val linea = salida.poll(1, TimeUnit.SECONDS) ?: continue
                    out.write((linea + "\n").toByteArray())
                }
            } catch (e: Exception) {
                // Se cortó: se conecta otra vez.
            }
            runCatching { s.close() }
        }
    }

    companion object {
        const val PUERTO = 4097
        private const val CADA_MS = 1000L
        private const val TAM_RAM = 4 shl 20
        private const val CABECERA = 0x3FFE00
        private const val OFF_NOMBRE = 0x64
        private const val LARGO_FIRMA = 20
        private const val OFF_MAPA = 0x1234
        private const val TAM_BLOQUE = 0xF628

        private fun esCabecera(
            e: ByteArray,
            base: Int,
        ): Boolean =
            base >= 0 && base + TAM_RAM <= e.size &&
                String(e, base + CABECERA, 7, Charsets.ISO_8859_1) == "POKEMON"

        /** Dónde puede empezar la memoria de la DS en la partida rápida. */
        fun buscarMemorias(e: ByteArray): List<Int> {
            val firma = "POKEMON".toByteArray()
            val bases = ArrayList<Int>()
            var i = indice(e, firma, CABECERA)
            while (i >= 0 && bases.size < 8) {
                val base = i - CABECERA
                if (base + TAM_RAM <= e.size) bases.add(base)
                i = indice(e, firma, i + 1)
            }
            return bases
        }

        fun firmaPartida(srm: ByteArray?): ByteArray? {
            srm ?: return null
            for (inicio in intArrayOf(0, 0x40000)) {
                if (srm.size < inicio + OFF_NOMBRE + LARGO_FIRMA) continue
                val f = srm.copyOfRange(inicio + OFF_NOMBRE, inicio + OFF_NOMBRE + LARGO_FIRMA)
                if (f.any { it != 0.toByte() } && f.any { it != 0xFF.toByte() }) return f
            }
            return null
        }

        /** El bloque pequeño de la partida en la memoria (relativo a la memoria), o -1. */
        fun buscarBloque(
            e: ByteArray,
            base: Int,
            firma: ByteArray,
        ): Int {
            val ram = ByteBuffer.wrap(e, base, TAM_RAM).slice().order(ByteOrder.LITTLE_ENDIAN)
            var i = indice(e, firma, base)
            while (i >= 0 && i < base + TAM_RAM) {
                val b = i - base - OFF_NOMBRE
                if (b >= 0 && b + OFF_MAPA + 16 <= TAM_RAM) {
                    val m = ram.getInt(b + OFF_MAPA)
                    if (m in 1..999) return b
                }
                i = indice(e, firma, i + 1)
            }
            return -1
        }

        /**
         * El bloque de la partida sin el .srm: el nombre del entrenador en 0x64 (letras de la DS, de 1
         * a 7, y 0xFFFF al final), el dinero en 0x78 (como mucho 999999), el sexo en 0x7C (0 o 1), el
         * idioma en 0x7D (1 a 8) y el mapa en 0x1234 (1 a 999) con una casilla con sentido detrás.
         */
        fun buscarBloqueSinPartida(
            e: ByteArray,
            base: Int,
        ): Int {
            val ram = ByteBuffer.wrap(e, base, TAM_RAM).slice().order(ByteOrder.LITTLE_ENDIAN)
            var b = 0
            while (b + OFF_MAPA + 16 <= TAM_RAM) {
                if (pareceBloque(ram, b)) return b
                b += 4
            }
            return -1
        }

        private fun pareceBloque(
            ram: ByteBuffer,
            b: Int,
        ): Boolean {
            if (ram.getInt(b + OFF_MAPA) !in 1..999) return false
            val sexo = ram.get(b + 0x7C).toInt() and 0xFF
            val idioma = ram.get(b + 0x7D).toInt() and 0xFF
            if (sexo > 1 || idioma !in 1..8) return false
            if ((ram.getInt(b + 0x78).toLong() and 0xFFFFFFFFL) > 999_999L) return false
            if (ram.getInt(b + OFF_MAPA + 8) !in 0..4095 || ram.getInt(b + OFF_MAPA + 12) !in 0..4095) return false
            var letras = 0
            while (letras < 8) {
                val c = ram.getShort(b + OFF_NOMBRE + 2 * letras).toInt() and 0xFFFF
                if (c == 0xFFFF) break
                if (c == 0 || c > 0x01EF) return false
                letras++
            }
            if (letras == 0 || letras > 7) return false
            return (ram.getShort(b + OFF_NOMBRE + 2 * letras).toInt() and 0xFFFF) == 0xFFFF
        }

        private fun indice(
            e: ByteArray,
            f: ByteArray,
            desde: Int,
        ): Int {
            var i = maxOf(0, desde)
            val ultimo = e.size - f.size
            while (i <= ultimo) {
                if (e[i] == f[0]) {
                    var j = 1
                    while (j < f.size && e[i + j] == f[j]) j++
                    if (j == f.size) return i
                }
                i++
            }
            return -1
        }

        private fun casillaFx(v: Int) = (v shr 12) shr 4

        fun conFx(
            ram: ByteBuffer,
            a: Int,
            x: Int,
            z: Int,
        ): Boolean {
            var w = maxOf(0, a - 0x60) and 3.inv()
            while (w <= a + 0x80 && w + 12 <= TAM_RAM) {
                if (w != a) {
                    val fx = ram.getInt(w)
                    if (fx != x && casillaFx(fx) == x && casillaFx(ram.getInt(w + 8)) == z) return true
                }
                w += 4
            }
            return false
        }

        fun candidatos(
            ram: ByteBuffer,
            x: Int,
            z: Int,
            saltar: IntRange,
        ): List<Int> {
            val buenos = ArrayList<Int>()
            val otros = ArrayList<Int>()
            var a = 0
            while (a + 12 <= TAM_RAM) {
                if (a !in saltar && ram.getInt(a) == x && ram.getInt(a + 8) == z && ram.getInt(a + 4) in -512..512) {
                    if (conFx(ram, a, x, z)) buenos.add(a) else otros.add(a)
                }
                a += 4
            }
            return (buenos + otros).take(24)
        }

        /** Los amigos que están en tu mapa (si os ha encontrado a los dos). */
        fun marcasDe(
            yo: Posicion,
            amigos: List<Posicion>,
        ): List<Marca> =
            if (yo.estado != "ok") {
                emptyList()
            } else {
                amigos.filter { it.estado == "ok" && it.mapa == yo.mapa }
                    .map { Marca(it.id, it.nombre, it.x - yo.x, it.z - yo.z, it.sexo, it.dir) }
            }

        /** El aviso para la pantalla y si hay alguien en tu mapa. */
        fun textoAmigos(
            yo: Posicion,
            amigos: List<Posicion>,
        ): Pair<String, Boolean> {
            var cerca = false
            val partes =
                amigos.sortedBy { it.nombre }.map { p ->
                    when {
                        p.estado != "ok" || yo.estado != "ok" -> "${p.nombre} está en la sala"
                        p.mapa != yo.mapa -> "${p.nombre} está en otro sitio"
                        abs(p.x - yo.x) + abs(p.z - yo.z) <= 1 -> {
                            cerca = true
                            "¡${p.nombre} está a tu lado! Para combatir o intercambiar, id al Club Wi-Fi"
                        }
                        else -> {
                            cerca = true
                            "${p.nombre} está en tu mapa"
                        }
                    }
                }
            return partes.joinToString(" · ") to cerca
        }
    }
}
