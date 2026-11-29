package main

// Salas de DS (HeartGold y SoulSilver): veros por el mapa.
//
// El juego de DS no lo abre el emulador de Panther (solo lleva mGBA), sino el RetroArch de la
// consola con melonDS. Mientras se juega desde una sala, esta parte:
//
//  1. Lee la memoria del juego con los comandos de red de RetroArch (READ_CORE_MEMORY, o
//     READ_CORE_RAM en los RetroArch viejos), por 127.0.0.1:55355 (network_cmd_enable ya va en
//     juego.cfg).
//  2. Encuentra dónde está tu partida en la memoria: busca los mismos bytes que hay en tu .srm (nombre
//     del entrenador, ID y SID, en el bloque pequeño de la partida). En ese bloque está el mapa en el
//     que estás (0x1234) y la casilla en la que se entró a él.
//  3. Encuentra al personaje: en esa casilla, justo al cargar la partida o al entrar en un mapa nuevo,
//     hay un objeto del mapa con la casilla (x, altura, z en s32) y cerca su posición fina (fx32: 16
//     unidades por casilla, 4096 por unidad). Ese es el que se sigue; si se pierde, se vuelve a buscar.
//  4. Manda tu mapa y tu casilla por la sala (puerto 4097, que lleva el enlace como los de GBA-PK y
//     el cable link) y enseña con mensajes de RetroArch (SHOW_MSG) dónde están tus amigos.
//
// El que tiene la sala abierta escucha en 127.0.0.1:4097 (centralita) y reparte lo que llega a los
// demás. Todos, también él, se conectan a 127.0.0.1:4097: el enlace de los amigos lo lleva por
// Tailscale a la centralita del anfitrión.
//
// Las posiciones salen de pokeheartgold y de la estructura de la partida de HGSS (Project Pokémon).
// Todo se apunta en registro.txt («mapa DS: …») para poder arreglarlo si en una versión cambia algo.

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	puertoMapaDS   = 4097
	tamRamDS       = 4 << 20 // la memoria principal de la DS: 4 MB desde 0x02000000
	cabeceraRamDS  = 0x3FFE00
	trozoLecturaDS = 2048 // bytes por petición (la respuesta va en texto: 3 caracteres por byte)
	ventanaDS      = 8    // peticiones a la vez

	// Bloque pequeño de la partida de HGSS.
	offNombre  = 0x64   // nombre del entrenador (16 bytes) + ID (2) + SID (2)
	largoFirma = 20     //
	offMapa    = 0x1234 // mapa en el que estás (y después: entrada, x, z de la casilla al entrar)
	tamBloqueP = 0xF628
)

// esHGSS: los códigos de juego de HeartGold (IPK*) y SoulSilver (IPG*).
func esHGSS(codigo string) bool {
	return strings.HasPrefix(codigo, "IPK") || strings.HasPrefix(codigo, "IPG")
}

// ---- La memoria del juego, por los comandos de red de RetroArch --------------------------------

type memoriaDS struct {
	conn *net.UDPConn
	cmd  string // READ_CORE_MEMORY o READ_CORE_RAM
	base uint32 // dónde empieza la memoria principal para ese comando
	mu   sync.Mutex
}

var errSinMemoria = errors.New("RetroArch no deja leer la memoria")

// abrirMemoriaDS prueba las dos formas de leer y se queda con la que devuelve la cabecera del juego
// (que la DS copia al final de la memoria principal). Devuelve también el código del juego (IPGS…).
func abrirMemoriaDS() (*memoriaDS, string, error) {
	dir, _ := net.ResolveUDPAddr("udp", "127.0.0.1:55355")
	conn, err := net.DialUDP("udp", nil, dir)
	if err != nil {
		return nil, "", err
	}
	_ = conn.SetReadBuffer(1 << 20)
	for _, modo := range []struct {
		cmd  string
		base uint32
	}{{"READ_CORE_MEMORY", 0x02000000}, {"READ_CORE_RAM", 0}} {
		m := &memoriaDS{conn: conn, cmd: modo.cmd, base: modo.base}
		cab, err := m.leer(cabeceraRamDS, 16)
		if err == nil && bytes.HasPrefix(cab, []byte("POKEMON")) {
			return m, string(bytes.TrimRight(cab[12:16], "\x00")), nil
		}
	}
	conn.Close()
	return nil, "", errSinMemoria
}

func (m *memoriaDS) cerrar() { m.conn.Close() }

func (m *memoriaDS) leer(dir uint32, n int) ([]byte, error) {
	trozos, err := m.leerVarios([]uint32{dir}, n)
	if err != nil {
		return nil, err
	}
	return trozos[dir], nil
}

// leerVarios pide varios trozos del mismo tamaño a la vez (RetroArch contesta a todos los que le
// lleguen en la misma imagen) y los devuelve por dirección.
func (m *memoriaDS) leerVarios(dirs []uint32, n int) (map[uint32][]byte, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	res := make(map[uint32][]byte, len(dirs))
	pendientes := append([]uint32(nil), dirs...)
	buf := make([]byte, 65536)
	for intento := 0; intento < 4 && len(pendientes) > 0; intento++ {
		for i := 0; i < len(pendientes); i += ventanaDS {
			grupo := pendientes[i:min(i+ventanaDS, len(pendientes))]
			for _, d := range grupo {
				if _, err := fmt.Fprintf(m.conn, "%s %x %d", m.cmd, m.base+d, n); err != nil {
					return nil, err
				}
			}
			_ = m.conn.SetReadDeadline(time.Now().Add(400 * time.Millisecond))
			for range grupo {
				k, err := m.conn.Read(buf)
				if err != nil {
					break // las que falten se piden otra vez
				}
				d, datos, err := m.respuesta(buf[:k])
				if err == errSinMemoria {
					return nil, err
				}
				if err == nil && len(datos) == n {
					res[d] = datos
				}
			}
		}
		var faltan []uint32
		for _, d := range pendientes {
			if _, ok := res[d]; !ok {
				faltan = append(faltan, d)
			}
		}
		pendientes = faltan
	}
	if len(pendientes) > 0 {
		return res, fmt.Errorf("RetroArch no contestó a %d lecturas", len(pendientes))
	}
	return res, nil
}

// respuesta: "READ_CORE_MEMORY 2000000 0a ff …" o "READ_CORE_MEMORY 2000000 -1 no memory map…".
func (m *memoriaDS) respuesta(b []byte) (uint32, []byte, error) {
	campos := strings.Fields(string(b))
	if len(campos) < 3 || campos[0] != m.cmd {
		return 0, nil, errors.New("respuesta rara")
	}
	d, err := strconv.ParseUint(campos[1], 16, 32)
	if err != nil {
		return 0, nil, err
	}
	if campos[2] == "-1" {
		return 0, nil, errSinMemoria
	}
	datos := make([]byte, 0, len(campos)-2)
	for _, c := range campos[2:] {
		v, err := strconv.ParseUint(c, 16, 8)
		if err != nil {
			return 0, nil, err
		}
		datos = append(datos, byte(v))
	}
	return uint32(d) - m.base, datos, nil
}

// todaLaRam lee los 4 MB (tarda unos segundos: solo al buscar la partida o al personaje).
func (m *memoriaDS) todaLaRam() ([]byte, error) {
	var dirs []uint32
	for d := uint32(0); d < tamRamDS; d += trozoLecturaDS {
		dirs = append(dirs, d)
	}
	trozos, err := m.leerVarios(dirs, trozoLecturaDS)
	if err != nil {
		return nil, err
	}
	ram := make([]byte, tamRamDS)
	for d, t := range trozos {
		copy(ram[d:], t)
	}
	return ram, nil
}

// ---- Buscar la partida y al personaje en la memoria (sin red: se prueba con pruebas) -----------

func s32(b []byte, o int) int32 { return int32(binary.LittleEndian.Uint32(b[o:])) }

// firmaPartida: el nombre, el ID y el SID del bloque pequeño del .srm (el de 0 o, si está vacío, la
// copia de 0x40000). Vacía si todavía no hay partida guardada.
func firmaPartida(srm []byte) []byte {
	for _, inicio := range []int{0, 0x40000} {
		if len(srm) < inicio+offNombre+largoFirma {
			continue
		}
		f := srm[inicio+offNombre : inicio+offNombre+largoFirma]
		if !bytes.Equal(f, make([]byte, largoFirma)) && !bytes.Equal(f, bytes.Repeat([]byte{0xFF}, largoFirma)) {
			return append([]byte(nil), f...)
		}
	}
	return nil
}

// buscarBloque: dónde empieza en la memoria el bloque pequeño de la partida, o -1. Si la firma sale
// varias veces, vale la que tenga un mapa con sentido en 0x1234.
func buscarBloque(ram, firma []byte) int {
	desde := 0
	for {
		i := bytes.Index(ram[desde:], firma)
		if i < 0 {
			return -1
		}
		base := desde + i - offNombre
		if base >= 0 && base+offMapa+20 <= len(ram) {
			if m := s32(ram, base+offMapa); m > 0 && m < 1000 {
				return base
			}
		}
		desde += i + 1
	}
}

// buscarBloqueSinPartida: el bloque pequeño de la partida en la memoria sin ayuda del .srm (hay
// núcleos de DS que guardan la partida por su cuenta y no la dan). Se reconoce por cómo es: el nombre
// del entrenador en 0x64 (letras de la DS, de 1 a 7, y 0xFFFF al final), el dinero en 0x78 (como
// mucho 999999), el sexo en 0x7C (0 o 1), el idioma en 0x7D (1 a 8) y el mapa en 0x1234 (1 a 999)
// con una casilla con sentido detrás. Si salen varios, vale el primero.
func buscarBloqueSinPartida(ram []byte) int {
	for base := 0; base+offMapa+16 <= len(ram); base += 4 {
		if pareceBloque(ram, base) {
			return base
		}
	}
	return -1
}

func pareceBloque(ram []byte, base int) bool {
	if m := s32(ram, base+offMapa); m < 1 || m > 999 {
		return false
	}
	if ram[base+0x7C] > 1 || ram[base+0x7D] < 1 || ram[base+0x7D] > 8 {
		return false
	}
	if binary.LittleEndian.Uint32(ram[base+0x78:]) > 999999 {
		return false
	}
	if x, z := s32(ram, base+offMapa+8), s32(ram, base+offMapa+12); x < 0 || x > 4095 || z < 0 || z > 4095 {
		return false
	}
	letras := 0
	for i := 0; i < 8; i++ {
		c := binary.LittleEndian.Uint16(ram[base+offNombre+2*i:])
		if c == 0xFFFF {
			break
		}
		if c == 0 || c > 0x01EF {
			return false
		}
		letras++
	}
	if letras == 0 || letras > 7 {
		return false
	}
	return binary.LittleEndian.Uint16(ram[base+offNombre+2*letras:]) == 0xFFFF
}

// lugar: el mapa en el que estás y la casilla por la que entraste (o donde guardaste).
type lugar struct{ mapa, x, z int32 }

func leerLugar(b []byte) lugar {
	return lugar{mapa: s32(b, 0), x: s32(b, 8), z: s32(b, 12)}
}

// casillaFx: la casilla de una posición fina (fx32, 16 unidades por casilla).
func casillaFx(v int32) int32 { return (v >> 12) >> 4 }

// conFx: si cerca de la casilla (x, altura, z) en a está también su posición fina.
func conFx(ram []byte, a int, x, z int32) bool {
	for w := max(0, a-0x60) &^ 3; w <= a+0x80 && w+12 <= len(ram); w += 4 {
		if w == a {
			continue
		}
		if casillaFx(s32(ram, w)) == x && casillaFx(s32(ram, w+8)) == z && s32(ram, w) != x {
			return true
		}
	}
	return false
}

// candidatos: los objetos del mapa que están en la casilla (x, z), los que tienen su posición fina
// primero. No se mira el bloque de la partida (ahí la casilla está, pero no se mueve).
func candidatos(ram []byte, x, z int32, saltar [2]int) []int {
	type cand struct {
		a     int
		bueno bool
	}
	var lista []cand
	for a := 0; a+12 <= len(ram); a += 4 {
		if a >= saltar[0] && a < saltar[1] {
			continue
		}
		if s32(ram, a) != x || s32(ram, a+8) != z {
			continue
		}
		if h := s32(ram, a+4); h < -512 || h > 512 {
			continue
		}
		lista = append(lista, cand{a, conFx(ram, a, x, z)})
	}
	sort.SliceStable(lista, func(i, j int) bool { return lista[i].bueno && !lista[j].bueno })
	var res []int
	for _, c := range lista {
		if len(res) == 24 {
			break
		}
		res = append(res, c.a)
	}
	return res
}

// ---- Lo que se cuentan por la sala --------------------------------------------------------------

type posicionDS struct {
	ID     string `json:"id"`
	Nombre string `json:"nombre"`
	Estado string `json:"estado"` // buscando, ok, sin-partida, sin-memoria
	Mapa   int32  `json:"mapa"`
	X      int32  `json:"x"`
	Z      int32  `json:"z"`
	T      int64  `json:"t"`
	Sexo   int    `json:"sexo"` // 0 chico, 1 chica (el móvil pinta a Eco o a Lyra)
	Dir    int    `json:"dir"`  // hacia dónde mira: 0 arriba, 1 abajo, 2 izquierda, 3 derecha
}

// centralitaDS: la del anfitrión. Reparte cada línea a todos los demás.
func centralitaDS(ctx context.Context) {
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", puertoMapaDS))
	if err != nil {
		logf("mapa DS: no se pudo abrir la centralita: %v", err)
		return
	}
	go func() { <-ctx.Done(); ln.Close() }()
	var mu sync.Mutex
	conexiones := map[net.Conn]bool{}
	for {
		c, err := ln.Accept()
		if err != nil {
			mu.Lock()
			for c := range conexiones {
				c.Close()
			}
			mu.Unlock()
			return
		}
		mu.Lock()
		conexiones[c] = true
		mu.Unlock()
		go func() {
			defer func() { mu.Lock(); delete(conexiones, c); mu.Unlock(); c.Close() }()
			r := bufio.NewReader(c)
			for {
				linea, err := r.ReadBytes('\n')
				if err != nil {
					return
				}
				if len(linea) > 4096 {
					continue
				}
				mu.Lock()
				for otra := range conexiones {
					if otra != c {
						_ = otra.SetWriteDeadline(time.Now().Add(2 * time.Second))
						_, _ = otra.Write(linea)
					}
				}
				mu.Unlock()
			}
		}()
	}
}

// ---- El seguimiento mientras se juega -----------------------------------------------------------

type mapaDS struct {
	cancelar context.CancelFunc
	hecho    chan struct{}
}

// empezarMapaDS arranca todo (anfitrion: si tenemos la sala abierta). srm: la partida del juego.
func empezarMapaDS(anfitrion bool, jug *Jugador, srm string) *mapaDS {
	ctx, cancelar := context.WithCancel(context.Background())
	m := &mapaDS{cancelar: cancelar, hecho: make(chan struct{})}
	if anfitrion {
		go centralitaDS(ctx)
	}
	go func() {
		defer close(m.hecho)
		seguirDS(ctx, jug.ID, jug.Nombre, srm)
	}()
	return m
}

func (m *mapaDS) parar() {
	if m == nil {
		return
	}
	m.cancelar()
	select {
	case <-m.hecho:
	case <-time.After(3 * time.Second):
	}
}

func mensajeRA(texto string) {
	logf("mapa DS: %s", texto)
	comandoRetroArch("SHOW_MSG " + texto)
}

func seguirDS(ctx context.Context, id, nombre string, srm string) {
	esperar := func(d time.Duration) bool {
		select {
		case <-ctx.Done():
			return false
		case <-time.After(d):
			return true
		}
	}
	// RetroArch tarda en abrir el juego.
	var mem *memoriaDS
	var codigo string
	for i := 0; mem == nil; i++ {
		if !esperar(2 * time.Second) {
			return
		}
		var err error
		mem, codigo, err = abrirMemoriaDS()
		if err != nil && i == 15 {
			logf("mapa DS: %v", err)
			mensajeRA("Sala DS: este RetroArch no deja leer el juego; no os veréis por el mapa")
		}
	}
	defer mem.cerrar()
	if !esHGSS(codigo) {
		logf("mapa DS: el juego es %q, no HeartGold ni SoulSilver: no se sigue el mapa", codigo)
		return
	}
	logf("mapa DS: %s, memoria con %s", codigo, mem.cmd)

	yo := posicionDS{ID: id, Nombre: nombre, Estado: "buscando", Dir: 1}
	amigos := map[string]posicionDS{}
	var muAmigos sync.Mutex
	salida := make(chan []byte, 4)
	go conectarCentralita(ctx, salida, func(p posicionDS) {
		if p.ID == "" || p.ID == id {
			return
		}
		muAmigos.Lock()
		amigos[p.ID] = p
		muAmigos.Unlock()
	})

	bloque := -1
	jugador := -1
	var vigilados []int
	ultimoMapa := int32(-1)
	ultimoMensaje := ""
	var cuandoMensaje time.Time
	proximaBusqueda := time.Now()
	var antes posicionDS
	var cuandoAntes time.Time
	mensajeRA("Sala DS: buscándote en el mapa…")

	for esperar(500 * time.Millisecond) {
		ahora := time.Now()
		// 1. La partida en la memoria.
		if bloque < 0 && !ahora.Before(proximaBusqueda) {
			proximaBusqueda = ahora.Add(8 * time.Second)
			datos, _ := os.ReadFile(srm)
			firma := firmaPartida(datos)
			if ram, err := mem.todaLaRam(); err != nil {
				logf("mapa DS: leer la memoria: %v", err)
			} else {
				if firma != nil {
					bloque = buscarBloque(ram, firma)
				}
				if bloque < 0 {
					// Sin .srm (o no casa): se busca la partida por cómo es.
					bloque = buscarBloqueSinPartida(ram)
				}
				if bloque < 0 {
					yo.Estado = "sin-partida"
					logf("mapa DS: no encuentro la partida en la memoria (¿aún en el menú del juego?)")
				} else {
					logf("mapa DS: partida en 0x%07x (con .srm: %v)", 0x02000000+bloque, firma != nil)
				}
			}
		}
		// 2. Dónde estás.
		if bloque >= 0 {
			b, err := mem.leer(uint32(bloque+offMapa), 16)
			if err != nil {
				continue
			}
			l := leerLugar(b)
			if l.mapa != ultimoMapa {
				// Mapa nuevo: se espera a que el juego coloque al personaje. Si se ha pasado andando
				// (de una ruta a un pueblo) el personaje sigue donde estaba; si se ha entrado por una
				// puerta, se le busca en la casilla por la que se ha entrado.
				ultimoMapa = l.mapa
				if !esperar(1500 * time.Millisecond) {
					return
				}
				if b, err = mem.leer(uint32(bloque+offMapa), 16); err == nil {
					l = leerLugar(b)
					ultimoMapa = l.mapa
				}
				if jugador >= 0 && elegirJugador(mem, []int{jugador}, jugador) == jugador {
					vigilados = []int{jugador}
				} else if ram, err := mem.todaLaRam(); err == nil {
					saltar := [2]int{bloque, bloque + tamBloqueP}
					vigilados = candidatos(ram, l.x, l.z, saltar)
					if len(vigilados) == 0 && yo.Estado == "ok" {
						vigilados = candidatos(ram, yo.X, yo.Z, saltar)
					}
					jugador = -1
					logf("mapa DS: mapa %d, casilla %d,%d: %d posibles", l.mapa, l.x, l.z, len(vigilados))
				}
			}
			jugador = elegirJugador(mem, vigilados, jugador)
			yo.Mapa = l.mapa
			if jugador >= 0 {
				if p, err := mem.leer(uint32(jugador), 12); err == nil {
					nx, nz := s32(p, 0), s32(p, 8)
					if yo.Estado == "ok" {
						switch {
						case nz < yo.Z:
							yo.Dir = 0
						case nz > yo.Z:
							yo.Dir = 1
						case nx < yo.X:
							yo.Dir = 2
						case nx > yo.X:
							yo.Dir = 3
						}
					}
					yo.X, yo.Z = nx, nz
				}
				if b, err := mem.leer(uint32(bloque+0x7C), 1); err == nil && b[0] <= 1 {
					yo.Sexo = int(b[0])
				}
				if yo.Estado != "ok" {
					mensajeRA("Sala DS: ¡te veo! Tus amigos ya saben dónde estás")
				}
				yo.Estado = "ok"
			} else {
				yo.Estado = "buscando"
			}
		}
		// 3. Contarlo y enseñar a los amigos.
		if yo.Estado == "ok" && (yo.Mapa != antes.Mapa || yo.X != antes.X || yo.Z != antes.Z) && ahora.Sub(cuandoAntes) > 3*time.Second {
			logf("mapa DS: tú estás en el mapa %d, casilla %d,%d", yo.Mapa, yo.X, yo.Z)
			antes, cuandoAntes = yo, ahora
		}
		yo.T = ahora.UnixMilli()
		if j, err := json.Marshal(yo); err == nil {
			select {
			case salida <- append(j, '\n'):
			default:
			}
		}
		muAmigos.Lock()
		lista := make([]posicionDS, 0, len(amigos))
		for k, p := range amigos {
			if ahora.UnixMilli()-p.T > 15000 {
				delete(amigos, k)
				continue
			}
			lista = append(lista, p)
		}
		muAmigos.Unlock()
		texto, repetir := textoAmigos(yo, lista)
		if texto != "" && (texto != ultimoMensaje || (repetir && ahora.Sub(cuandoMensaje) > 4*time.Second)) {
			mensajeRA(texto)
			ultimoMensaje, cuandoMensaje = texto, ahora
		}
	}
}

// elegirJugador: de los objetos vigilados, el que sigue teniendo su posición fina al lado. Se
// prefiere el que ya era; si no, el primero que valga.
func elegirJugador(mem *memoriaDS, vigilados []int, antes int) int {
	if len(vigilados) == 0 {
		return -1
	}
	dirs := make([]uint32, len(vigilados))
	for i, a := range vigilados {
		dirs[i] = uint32(max(0, a-0x60))
	}
	trozos, err := mem.leerVarios(dirs, 0xF0)
	if err != nil && len(trozos) == 0 {
		return antes
	}
	elegido := -1
	for i, a := range vigilados {
		t, ok := trozos[dirs[i]]
		if !ok {
			continue
		}
		o := a - int(dirs[i])
		if conFx(t, o, s32(t, o), s32(t, o+8)) {
			if a == antes {
				return a
			}
			if elegido < 0 {
				elegido = a
			}
		}
	}
	return elegido
}

// textoAmigos: el mensaje para la pantalla. repetir: hay alguien cerca (se vuelve a enseñar).
func textoAmigos(yo posicionDS, amigos []posicionDS) (string, bool) {
	sort.Slice(amigos, func(i, j int) bool { return amigos[i].Nombre < amigos[j].Nombre })
	var partes []string
	cerca := false
	for _, p := range amigos {
		switch {
		case p.Estado != "ok" || yo.Estado != "ok":
			partes = append(partes, p.Nombre+" está en la sala")
		case p.Mapa != yo.Mapa:
			partes = append(partes, p.Nombre+" está en otro sitio")
		default:
			dx, dz := p.X-yo.X, p.Z-yo.Z
			if abs32(dx)+abs32(dz) <= 1 {
				partes = append(partes, "¡"+p.Nombre+" está a tu lado! Para combatir o intercambiar, id al Club Wi-Fi")
			} else {
				partes = append(partes, p.Nombre+" está aquí: "+direccion(dx, "a la derecha", "a la izquierda")+
					unir(dx, dz)+direccion(dz, "abajo", "arriba"))
			}
			cerca = true
		}
	}
	return strings.Join(partes, " · "), cerca
}

func direccion(d int32, positivo, negativo string) string {
	switch {
	case d > 0:
		return fmt.Sprintf("%d %s", d, positivo)
	case d < 0:
		return fmt.Sprintf("%d %s", -d, negativo)
	}
	return ""
}

func unir(dx, dz int32) string {
	if dx != 0 && dz != 0 {
		return " y "
	}
	return ""
}

func abs32(v int32) int32 {
	if v < 0 {
		return -v
	}
	return v
}

// conectarCentralita: manda lo nuestro y recibe lo de los demás; si se corta, vuelve a conectar.
func conectarCentralita(ctx context.Context, salida <-chan []byte, llega func(posicionDS)) {
	for ctx.Err() == nil {
		c, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", puertoMapaDS), 3*time.Second)
		if err != nil {
			select {
			case <-ctx.Done():
				return
			case <-time.After(2 * time.Second):
				continue
			}
		}
		fin := make(chan struct{})
		go func() {
			defer close(fin)
			r := bufio.NewReader(c)
			for {
				linea, err := r.ReadBytes('\n')
				if err != nil {
					return
				}
				var p posicionDS
				if json.Unmarshal(linea, &p) == nil {
					llega(p)
				}
			}
		}()
	enviar:
		for {
			select {
			case <-ctx.Done():
				c.Close()
				return
			case <-fin:
				break enviar
			case l := <-salida:
				_ = c.SetWriteDeadline(time.Now().Add(3 * time.Second))
				if _, err := c.Write(l); err != nil {
					break enviar
				}
			}
		}
		c.Close()
	}
}
