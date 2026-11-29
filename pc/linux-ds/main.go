// Pokemulador DS para Linux: para probar en un PC con Linux que en las salas de HeartGold y
// SoulSilver os veis por el mapa. Es lo mismo que la app Pokémon de la consola, pero sin pantallas:
//
//	./pokemulador-ds --rom ~/Descargas/SoulSilver.nds            (crea una sala y te da el código)
//	./pokemulador-ds --rom ~/Descargas/SoulSilver.nds --codigo abc123   (entra en la de un amigo)
//
// Arranca el enlace de la consola compilado para PC (entra en Tailscale con tu cuenta: la primera
// vez da una dirección para abrir en el navegador), abre el juego en el RetroArch del PC con
// melonDS DS y sigue el mapa con ds_mapa.go (el mismo archivo que la consola; el workflow lo copia
// aquí al compilar). Lo que pasa sale en la pantalla del juego y en la terminal.
package main

import (
	"bufio"
	"crypto/rand"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

// Jugador: lo que usa ds_mapa.go.
type Jugador struct{ ID, Nombre string }

func logf(formato string, args ...any) { log.Printf(formato, args...) }

// comandoRetroArch: un comando de red de RetroArch (network_cmd_enable va en el .cfg que añadimos).
func comandoRetroArch(c string) {
	conn, err := net.Dial("udp", "127.0.0.1:55355")
	if err != nil {
		return
	}
	defer conn.Close()
	_, _ = conn.Write([]byte(c))
}

const alfabeto = "abcdefghijklmnopqrstuvwxyz0123456789"

func aleatorio(n int) string {
	b := make([]byte, n)
	_, _ = rand.Read(b)
	for i := range b {
		b[i] = alfabeto[int(b[i])%len(alfabeto)]
	}
	return string(b)
}

func existe(r string) bool { _, err := os.Stat(r); return err == nil }

func main() {
	log.SetFlags(log.Ltime)
	rom := flag.String("rom", "", "el juego (.nds) de HeartGold o SoulSilver")
	codigo := flag.String("codigo", "", "código de la sala de un amigo (sin él, se crea una sala nueva)")
	nombre := flag.String("nombre", "", "tu nombre en la sala (por defecto, el de tu usuario)")
	retroarch := flag.String("retroarch", "", "el programa de RetroArch (por defecto se busca solo)")
	nucleo := flag.String("nucleo", "", "el núcleo de DS (.so); por defecto melonDS DS o melonDS")
	flag.Parse()
	if *rom == "" || !existe(*rom) {
		fmt.Println("Uso: ./pokemulador-ds --rom TU_JUEGO.nds [--codigo CODIGO_DE_LA_SALA] [--nombre TU_NOMBRE]")
		os.Exit(2)
	}
	casa, _ := os.UserHomeDir()
	carpeta := filepath.Join(casa, ".config", "pokemulador-ds")
	_ = os.MkdirAll(filepath.Join(carpeta, "partidas"), 0o755)
	_ = os.MkdirAll(filepath.Join(carpeta, "amigos"), 0o755)

	// Quién eres: un identificador que no cambia en este PC.
	idArchivo := filepath.Join(carpeta, "id.txt")
	id, _ := os.ReadFile(idArchivo)
	if len(strings.TrimSpace(string(id))) == 0 {
		id = []byte("linux-" + aleatorio(8))
		_ = os.WriteFile(idArchivo, id, 0o644)
	}
	if *nombre == "" {
		*nombre = os.Getenv("USER")
	}
	c := strings.ToLower(strings.TrimSpace(*codigo))
	if c == "" {
		c = aleatorio(6)
		fmt.Printf("\n  Sala nueva. Dile a tu amigo este código: %s\n\n", strings.ToUpper(c))
	}

	// 1. La sala.
	yo, _ := os.Executable()
	enlace := filepath.Join(filepath.Dir(yo), "enlace")
	progreso := filepath.Join(carpeta, "progreso.json")
	p, _ := json.Marshal(map[string]any{"nombre": *nombre, "juego": filepath.Base(*rom), "sistema": "nds"})
	_ = os.WriteFile(progreso, p, 0o644)
	cmdEnlace := exec.Command(enlace, "sala", "--codigo", c, "--id", strings.TrimSpace(string(id)),
		"--progreso", progreso, "--amigos", filepath.Join(carpeta, "amigos"),
		"--estado", filepath.Join(carpeta, "tailscale"))
	entrada, _ := cmdEnlace.StdinPipe() // el enlace se cierra si se le cierra la entrada
	salida, _ := cmdEnlace.StdoutPipe()
	cmdEnlace.Stderr = cmdEnlace.Stdout
	if err := cmdEnlace.Start(); err != nil {
		log.Fatalf("No se pudo abrir el enlace (%s): %v", enlace, err)
	}
	rol := make(chan bool, 1)
	go func() {
		s := bufio.NewScanner(salida)
		for s.Scan() {
			var m map[string]any
			if json.Unmarshal(s.Bytes(), &m) != nil {
				continue
			}
			switch m["estado"] {
			case "login":
				fmt.Printf("\n  Entra con tu cuenta de Tailscale (la misma que la consola y el móvil):\n  %v\n\n", m["url"])
			case "rol":
				anfitrion := m["rol"] == "host"
				if anfitrion {
					log.Printf("sala: la tienes abierta tú (código %s)", strings.ToUpper(c))
				} else {
					log.Printf("sala: estás en la de tu amigo")
				}
				select {
				case rol <- anfitrion:
				default:
				}
			case "amigos":
				log.Printf("sala: amigos conectados: %v", m["n"])
			case "error":
				log.Printf("sala: ERROR: %v", m["mensaje"])
			default:
				log.Printf("sala: %v", m["estado"])
			}
		}
	}()

	// 2. El juego.
	cfg := filepath.Join(carpeta, "pokemulador-ds.cfg")
	partidas := filepath.Join(carpeta, "partidas")
	_ = os.WriteFile(cfg, []byte(fmt.Sprintf(
		"network_cmd_enable = \"true\"\nnetwork_cmd_port = \"55355\"\nsavefile_directory = %q\nsort_savefiles_enable = \"false\"\nsort_savefiles_by_content_enable = \"false\"\n",
		partidas)), 0o644)
	programa, args := buscarRetroArch(*retroarch, casa)
	core := *nucleo
	if core == "" {
		core = buscarNucleo(casa)
	}
	if programa == "" || core == "" {
		fmt.Println("\n  No encuentro RetroArch o el núcleo de DS. Instala RetroArch (por ejemplo:")
		fmt.Println("  flatpak install flathub org.libretro.RetroArch), ábrelo una vez y en")
		fmt.Println("  Menú principal › Actualizador en línea › Descargar núcleos baja «Nintendo - DS (melonDS DS)».")
		fmt.Println("  También puedes decirme dónde están: --retroarch /ruta/retroarch --nucleo /ruta/melondsds_libretro.so")
		_ = cmdEnlace.Process.Kill()
		os.Exit(1)
	}
	args = append(args, "-L", core, *rom, "--appendconfig", cfg)
	log.Printf("juego: %s %s", programa, strings.Join(args, " "))
	juego := exec.Command(programa, args...)
	// Las librerías que trae el paquete (las que el PC puede no tener, como libjack).
	if libs := junto("RetroArch", "usr", "lib"); strings.HasPrefix(programa, junto("RetroArch")) && existe(libs) {
		juego.Env = append(os.Environ(), "LD_LIBRARY_PATH="+libs+":"+os.Getenv("LD_LIBRARY_PATH"))
	}
	registroRA := filepath.Join(carpeta, "retroarch.txt")
	if f, err := os.Create(registroRA); err == nil {
		juego.Stdout, juego.Stderr = f, f
		defer f.Close()
	}
	if err := juego.Start(); err != nil {
		log.Fatalf("No se pudo abrir RetroArch: %v", err)
	}
	empezo := time.Now()
	fin := make(chan struct{})
	go func() {
		_ = juego.Wait()
		if time.Since(empezo) < 15*time.Second {
			fmt.Printf("\n  RetroArch se ha cerrado nada más abrirse. Esto es lo último que ha dicho (%s):\n\n", registroRA)
			if b, err := os.ReadFile(registroRA); err == nil {
				lineas := strings.Split(strings.TrimSpace(string(b)), "\n")
				for _, l := range lineas[max(0, len(lineas)-15):] {
					fmt.Println("    " + l)
				}
			}
			fmt.Println()
		}
		close(fin)
	}()

	// 3. El mapa, cuando se sepa quién tiene la sala.
	srm := filepath.Join(partidas, strings.TrimSuffix(filepath.Base(*rom), filepath.Ext(*rom))+".srm")
	var mapa *mapaDS
	senales := make(chan os.Signal, 1)
	signal.Notify(senales, os.Interrupt, syscall.SIGTERM)
	select {
	case anfitrion := <-rol:
		mapa = empezarMapaDS(anfitrion, &Jugador{ID: strings.TrimSpace(string(id)), Nombre: *nombre}, srm)
		select {
		case <-fin:
		case <-senales:
		}
	case <-time.After(90 * time.Second):
		log.Printf("sala: no se ha podido entrar en la sala; el juego sigue sin ella")
		select {
		case <-fin:
		case <-senales:
		}
	case <-fin:
	case <-senales:
	}
	mapa.parar()
	if juego.ProcessState == nil {
		_ = juego.Process.Signal(syscall.SIGTERM)
	}
	_ = entrada.Close()
	done := make(chan struct{})
	go func() { _ = cmdEnlace.Wait(); close(done) }()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		_ = cmdEnlace.Process.Kill()
	}
}

// junto: una ruta al lado de este programa (el paquete trae RetroArch y el núcleo).
func junto(partes ...string) string {
	yo, _ := os.Executable()
	return filepath.Join(append([]string{filepath.Dir(yo)}, partes...)...)
}

// buscarRetroArch: el de --retroarch, el que viene en el paquete, el del sistema o el de Flatpak.
func buscarRetroArch(dado, casa string) (string, []string) {
	if dado != "" {
		return dado, nil
	}
	if r := junto("RetroArch", "AppRun"); existe(r) {
		return r, nil
	}
	if r, err := exec.LookPath("retroarch"); err == nil {
		return r, nil
	}
	if f, err := exec.LookPath("flatpak"); err == nil {
		if exec.Command(f, "info", "org.libretro.RetroArch").Run() == nil {
			return f, []string{"run", "--filesystem=home", "org.libretro.RetroArch"}
		}
	}
	for _, r := range []string{filepath.Join(casa, "Aplicaciones", "RetroArch.AppImage"), filepath.Join(casa, "RetroArch.AppImage")} {
		if existe(r) {
			return r, nil
		}
	}
	return "", nil
}

func buscarNucleo(casa string) string {
	carpetas := []string{
		junto("nucleos"),
		filepath.Join(casa, ".config", "retroarch", "cores"),
		filepath.Join(casa, ".var", "app", "org.libretro.RetroArch", "config", "retroarch", "cores"),
		"/usr/lib/libretro", "/usr/lib64/libretro", "/usr/lib/x86_64-linux-gnu/libretro",
	}
	for _, n := range []string{"melondsds_libretro.so", "melonds_libretro.so"} {
		for _, c := range carpetas {
			if r := filepath.Join(c, n); existe(r) {
				return r
			}
		}
	}
	return ""
}
