#!/usr/bin/env python3
"""start.py — liga a ISO do Gentoo Sob Demanda no QEMU e mostra a máquina no navegador do celular.

- inicia o QEMU com a ISO (e o disco virtual disco.qcow2), usando a RAM e a CPU do aparelho
- pega cada frame da máquina pelo protocolo VNC (RFB), direto do QEMU
- abre uma página (só em 127.0.0.1) que mostra os frames e manda de volta
  o toque (vira mouse) e o teclado do Android (e atalhos: Ctrl+8 #, ONEMO...)

Só usa a biblioteca padrão do Python. No Termux:
    pkg install python qemu-system-aarch64-headless qemu-utils
    python start.py                    # acha a gsd-arm64.iso (ou use --iso / --baixar)
    python start.py --gravar quadros   # também salva cada frame como PNG

Num PC Linux (x86_64) usa o qemu-system-x86_64 e a gsd-amd64.iso (com KVM, se houver).
"""
import argparse
import base64
import hashlib
import http.server
import json
import os
import platform
import queue
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import webbrowser
import zlib
import ctypes
import ctypes.util

INDICE = "https://github.com/a30208777-ai/Gentoo-install-new/releases/latest/download/gsd-isos.json"
MB = 1024 * 1024
SEM_ESPACO = "ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO {e}"


def humano(b):
    u = ["B", "KB", "MB", "GB", "TB"]
    v, i = float(b), 0
    while v >= 1024 and i < len(u) - 1:
        v /= 1024
        i += 1
    return f"{int(b)} B" if i == 0 else f"{v:.1f} {u[i]}"


def sem_espaco(detalhe):
    print(f"\n==== SEM ESPAÇO ====\n{SEM_ESPACO.replace('{e}', detalhe)}\n", file=sys.stderr)
    sys.exit(1)


# ---------------------------------------------------------------- máquina (QEMU)

def arquitetura():
    m = platform.machine().lower()
    if m in ("aarch64", "arm64"):
        return "arm64"
    if m in ("x86_64", "amd64"):
        return "amd64"
    raise SystemExit(f"processador {m} não roda nenhuma ISO do Gentoo Sob Demanda (precisa de 64 bits)")


def memoria_mb():
    """Metade da RAM do aparelho, entre 1 e 4 GB, múltipla de 256 MB (igual ao APK)."""
    try:
        with open("/proc/meminfo") as f:
            total_kb = int(next(l for l in f if l.startswith("MemTotal")).split()[1])
    except (OSError, StopIteration, ValueError):
        return 2048
    return max(1024, min(4096, total_kb // 1024 // 2)) // 256 * 256


def nucleos():
    return max(1, min(4, (os.cpu_count() or 2) - 1))


def prefixos():
    p = [os.environ.get("PREFIX", ""), "/usr", "/usr/local", "/opt/homebrew"]
    return [x for x in p if x]


def achar_firmware_arm64():
    nomes = ["share/qemu/edk2-aarch64-code.fd", "share/AAVMF/AAVMF_CODE.fd",
             "share/qemu-efi-aarch64/QEMU_EFI.fd"]
    for pre in prefixos():
        for n in nomes:
            c = os.path.join(pre, n)
            if os.path.isfile(c):
                return c
    raise SystemExit("não achei o firmware UEFI arm64 (edk2-aarch64-code.fd). "
                     "No Termux: pkg install qemu-system-aarch64-headless")


def tem_kvm():
    return os.access("/dev/kvm", os.R_OK | os.W_OK)


PORTA_OPT = 8090  # porta do /opt/gsd dentro do Gentoo


def comando_qemu(arch, iso, disco, mem, cpus, qmp_porta, opt_porta, firmware=None, kvm=False):
    """Linha de comando do QEMU (testável). Sem VNC: a tela vem do /opt (versão normal, pela
    rede da máquina) ou do print do QEMU pelo QMP (versão de recuperação)."""
    if arch == "arm64":
        # ramfb: tela desde o firmware (logo, GRUB, boot) — a virtio-gpu só acendia com o driver do Linux
        c = ["qemu-system-aarch64", "-M", "virt", "-cpu", "host" if kvm else "max,pauth=off",
             "-accel", "kvm" if kvm else "tcg,thread=multi,tb-size=256", "-bios", firmware,
             "-device", "ramfb", "-device", "qemu-xhci", "-device", "usb-kbd"]
    else:
        c = ["qemu-system-x86_64", "-machine", "q35", "-accel", "kvm" if kvm else "tcg",
             "-cpu", "host" if kvm else "max", "-vga", "std", "-device", "qemu-xhci"]
    c += ["-name", "Gentoo Sob Demanda", "-smp", str(cpus), "-m", f"{mem}M",
          "-device", "usb-tablet",  # mouse absoluto: o toque vai exatamente onde o dedo está
          "-drive", f"if=none,id=hd,format=qcow2,cache=writeback,discard=unmap,file={disco}",
          "-device", "virtio-blk-pci,drive=hd,bootindex=0"]
    if iso:
        if arch == "arm64":
            c += ["-device", "virtio-scsi-pci,id=scsi",
                  "-drive", f"if=none,id=cd,media=cdrom,readonly=on,file={iso}",
                  "-device", "scsi-cd,drive=cd,bootindex=1"]
        else:
            c += ["-drive", f"if=none,id=cd,media=cdrom,readonly=on,file={iso}",
                  "-device", "ide-cd,drive=cd,bootindex=1"]
    c += ["-netdev", f"user,id=rede,hostfwd=tcp:127.0.0.1:{opt_porta}-:{PORTA_OPT}",
          "-device", "virtio-net-pci,netdev=rede",
          "-display", "none", "-qmp", f"tcp:127.0.0.1:{qmp_porta},server=on,wait=off",
          "-monitor", "none", "-serial", "none"]
    return c


def porta_livre():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def achar_iso(arch, explicita):
    if explicita:
        if not os.path.isfile(explicita):
            raise SystemExit(f"ISO não encontrada: {explicita}")
        return explicita
    nome = f"gsd-{arch}.iso"
    casa = os.path.expanduser("~")
    for d in (".", casa, f"{casa}/storage/downloads", f"{casa}/storage/shared/Download",
              "/sdcard/Download", "/storage/emulated/0/Download"):
        c = os.path.join(d, nome)
        if os.path.isfile(c):
            return c
    return None


def ler_indice():
    with urllib.request.urlopen(INDICE, timeout=60) as r:
        return json.load(r)


def atualizar_iso(arch, pasta):
    """Deixa em PASTA a ISO mais nova da release: só baixa se o SHA-256 mudou (ou se falta)."""
    os.makedirs(pasta, exist_ok=True)
    nome = f"gsd-{arch}.iso"
    local, marca = os.path.join(pasta, nome), os.path.join(pasta, nome + ".sha256-local")
    try:
        indice = ler_indice()
    except OSError as e:
        if os.path.isfile(local):
            print(f"sem acesso ao índice ({e}); usando a ISO que já está aqui")
            return local
        raise SystemExit(f"não consegui ler o índice das ISOs: {e}")
    iso = next((i for i in indice["isos"] if i["arch"] == arch), None)
    if not iso:
        raise SystemExit(f"a release não tem ISO para {arch}")
    if os.path.isfile(local) and os.path.isfile(marca) and open(marca).read().strip() == iso["sha256"]:
        print(f"ISO em dia ({nome}, versão {indice.get('versao', '?')})")
        return local
    print(f"ISO nova na release (versão {indice.get('versao', '?')}): baixando")
    if os.path.isfile(local):
        os.remove(local)  # libera o espaço antes de baixar a nova
    return baixar_iso(arch, pasta, indice)


def baixar_iso(arch, pasta, indice=None):
    """Baixa a ISO da release pública (em partes), junta e confere o SHA-256."""
    indice = indice or ler_indice()
    iso = next((i for i in indice["isos"] if i["arch"] == arch), None)
    if not iso:
        raise SystemExit(f"a release não tem ISO para {arch}")
    destino = os.path.join(pasta, iso["nome"])
    livre = shutil.disk_usage(pasta).free
    if livre < iso["tamanho"] + 256 * MB:
        sem_espaco(f"(precisa {humano(iso['tamanho'] + 256 * MB)}, livre {humano(livre)})")
    sha = hashlib.sha256()
    feito = 0
    with open(destino + ".baixando", "wb") as out:
        for i, p in enumerate(iso["partes"], 1):
            with urllib.request.urlopen(p["url"], timeout=120) as r:
                while bloco := r.read(1 << 20):
                    out.write(bloco)
                    sha.update(bloco)
                    feito += len(bloco)
                    print(f"\rbaixando {iso['nome']} parte {i}/{len(iso['partes'])}: "
                          f"{humano(feito)} de {humano(iso['tamanho'])}   ", end="", flush=True)
    print()
    if sha.hexdigest() != iso["sha256"]:
        os.remove(destino + ".baixando")
        raise SystemExit("a ISO baixada veio corrompida (SHA-256 diferente); rode de novo")
    os.replace(destino + ".baixando", destino)
    with open(destino + ".sha256-local", "w") as f:
        f.write(iso["sha256"] + "\n")
    return destino


# ---------------------------------------------------------------- tela (print + teclado/toque, sem VNC)

def keysym(ch):
    """Caractere -> keysym X11 (Latin-1 é o próprio código; o resto, 0x01000000 + código)."""
    cp = ord(ch)
    return cp if 0x20 <= cp <= 0xFF else 0x01000000 | cp


TECLAS = {  # nomes do navegador (KeyboardEvent.key) -> keysym
    "Backspace": 0xFF08, "Tab": 0xFF09, "Enter": 0xFF0D, "Escape": 0xFF1B, "Delete": 0xFFFF,
    "Home": 0xFF50, "ArrowLeft": 0xFF51, "ArrowUp": 0xFF52, "ArrowRight": 0xFF53, "ArrowDown": 0xFF54,
    "PageUp": 0xFF55, "PageDown": 0xFF56, "End": 0xFF57, "Insert": 0xFF63,
    "Shift": 0xFFE1, "Control": 0xFFE3, "Alt": 0xFFE9, "Meta": 0xFFEB, "Super": 0xFFEB,
    **{f"F{n}": 0xFFBE + n - 1 for n in range(1, 13)},
}


# ---- teclas físicas (scancodes XT), para o QEMU não errar o layout ----
# Com a extensão "QEMU Extended Key Event" o app manda a tecla física; o Gentoo traduz com o
# layout dele (o GSD usa ABNT2). Assim ":" "#" "ç" e acentos saem certos.
XT = {"Escape": 0x01, "Backspace": 0x0E, "Tab": 0x0F, "Enter": 0x1C, "Control": 0x1D, "Shift": 0x2A,
      "Alt": 0x38, " ": 0x39, "AltGraph": 0xB8, "Home": 0xC7, "ArrowUp": 0xC8, "PageUp": 0xC9,
      "ArrowLeft": 0xCB, "ArrowRight": 0xCD, "End": 0xCF, "ArrowDown": 0xD0, "PageDown": 0xD1,
      "Insert": 0xD2, "Delete": 0xD3, "Meta": 0xDB, "Super": 0xDB,
      **{f"F{n}": 0x3B + n - 1 for n in range(1, 11)}, "F11": 0x57, "F12": 0x58}


def mapa_layout(layout):
    """caractere -> lista de passos (scancode, com_shift); acentos viram tecla morta + letra."""
    m = {}

    def tecla(code, normal, shift):
        if normal:
            m.setdefault(normal, [(code, False)])
        if shift:
            m.setdefault(shift, [(code, True)])

    for i, ch in enumerate("qwertyuiop"):
        tecla(0x10 + i, ch, ch.upper())
    for i, ch in enumerate("asdfghjkl"):
        tecla(0x1E + i, ch, ch.upper())
    for i, ch in enumerate("zxcvbnm"):
        tecla(0x2C + i, ch, ch.upper())
    tecla(0x39, " ", None)
    if layout == "us":
        for i, (n, s) in enumerate(zip("1234567890", "!@#$%^&*()")):
            tecla(0x02 + i, n, s)
        for code, n, s in ((0x29, "`", "~"), (0x0C, "-", "_"), (0x0D, "=", "+"), (0x1A, "[", "{"),
                           (0x1B, "]", "}"), (0x2B, "\\", "|"), (0x27, ";", ":"), (0x28, "'", '"'),
                           (0x33, ",", "<"), (0x34, ".", ">"), (0x35, "/", "?")):
            tecla(code, n, s)
        return m
    # ABNT2 (br): teclas mortas ´ ` (0x1A), ~ ^ (0x28) e ¨ (Shift+6)
    for i, (n, s) in enumerate(zip("1234567890", "!@#$%\0&*()")):
        if s != "\0":
            tecla(0x02 + i, n, s)
    for code, n, s in ((0x29, "'", '"'), (0x0C, "-", "_"), (0x0D, "=", "+"), (0x1B, "[", "{"),
                       (0x2B, "]", "}"), (0x56, "\\", "|"), (0x27, "ç", "Ç"), (0x33, ",", "<"),
                       (0x34, ".", ">"), (0x35, ";", ":"), (0x73, "/", "?")):
        tecla(code, n, s)
    mortas = {"´": (0x1A, False), "`": (0x1A, True), "~": (0x28, False), "^": (0x28, True), "¨": (0x07, True)}
    acentos = {"´": "áéíóúÁÉÍÓÚ", "`": "àèìòùÀÈÌÒÙ", "~": "ãõñÃÕÑ", "^": "âêîôûÂÊÎÔÛ", "¨": "äëïöüÄËÏÖÜ"}
    base = {"á": "a", "é": "e", "í": "i", "ó": "o", "ú": "u", "à": "a", "è": "e", "ì": "i", "ò": "o",
            "ù": "u", "ã": "a", "õ": "o", "ñ": "n", "â": "a", "ê": "e", "î": "i", "ô": "o", "û": "u",
            "ä": "a", "ë": "e", "ï": "i", "ö": "o", "ü": "u"}
    for morta, letras in acentos.items():
        for ch in letras:
            b = base[ch.lower()]
            m[ch] = [mortas[morta]] + m[b.upper() if ch.isupper() else b]
        m[morta] = [mortas[morta], (0x39, False)]  # o acento sozinho: tecla morta + espaço
    return m


def png(largura, altura, rgbx):
    """Codifica o framebuffer (R,G,B,X por pixel) como PNG RGB, só com zlib."""
    rgb = bytearray(largura * altura * 3)
    rgb[0::3] = rgbx[0::4]
    rgb[1::3] = rgbx[1::4]
    rgb[2::3] = rgbx[2::4]
    linha = largura * 3
    cru = b"".join(b"\x00" + rgb[y * linha:(y + 1) * linha] for y in range(altura))

    def bloco(tipo, dados):
        return (struct.pack(">I", len(dados)) + tipo + dados
                + struct.pack(">I", zlib.crc32(tipo + dados) & 0xFFFFFFFF))

    return (b"\x89PNG\r\n\x1a\n"
            + bloco(b"IHDR", struct.pack(">IIBBBBB", largura, altura, 8, 2, 0, 0, 0))
            + bloco(b"IDAT", zlib.compress(cru, 1))
            + bloco(b"IEND", b""))


# O teclado emulado do QEMU tem uma fila pequena: numa máquina lenta (emulada), teclas mandadas
# de uma vez enchem a fila e as que sobram somem. Por isso as teclas saem num ritmo fixo.
INTERVALO_TECLA = 0.02


class TelaBase:
    """O que é comum às duas fontes de tela: compara prints por blocos, guarda o último, avisa
    as páginas conectadas do que mudou e manda teclado/toque num ritmo que a máquina aguenta."""

    BLOCO = 64  # altura das faixas / largura dos blocos da comparação

    def __init__(self, gravar=None, layout="br"):
        self.gravar = gravar
        self.mapa = mapa_layout(layout)
        self.ext = True
        self.largura = self.altura = 0
        self.fb = bytearray()          # R,G,B,X por pixel
        self.quadro = 0
        self.cond = threading.Condition()
        self.png_cache = (-1, b"")
        self.vivo = False
        self.clientes = set()          # páginas conectadas por WebSocket
        self.ultimo_pedido = time.monotonic()  # última vez que alguém pediu a tela (/frame)
        self.foco = (0, 0)             # último toque/mouse: essa região vai primeiro
        self.fila_teclas = queue.Queue()
        self.ultima_entrada = 0.0
        if gravar:
            os.makedirs(gravar, exist_ok=True)

    # --- prints -> o que mudou ---
    def novo_print(self, w, h, rgbx):
        """Compara com o print anterior (faixas de linhas, depois blocos) e anota o que mudou."""
        with self.cond:
            if (w, h) != (self.largura, self.altura):
                self.largura, self.altura, self.fb = w, h, bytearray(rgbx)
                for c in self.clientes:
                    c.tudo = True
                self._fim_quadro([])
                return
            mudou, antigo, linha, B = [], self.fb, w * 4, self.BLOCO
            for y0 in range(0, h, B):
                y1 = min(h, y0 + B)
                linhas = [y for y in range(y0, y1) if rgbx[y * linha:(y + 1) * linha] != antigo[y * linha:(y + 1) * linha]]
                if not linhas:
                    continue
                ya, yb = linhas[0], linhas[-1] + 1
                inicio = None
                for x0 in range(0, w, B):
                    bw = min(B, w - x0)
                    dif = any(rgbx[(y * w + x0) * 4:(y * w + x0 + bw) * 4] != antigo[(y * w + x0) * 4:(y * w + x0 + bw) * 4]
                              for y in linhas)
                    if dif and inicio is None:
                        inicio = x0
                    if not dif and inicio is not None:
                        mudou.append((inicio, ya, x0 - inicio, yb - ya))
                        inicio = None
                if inicio is not None:
                    mudou.append((inicio, ya, w - inicio, yb - ya))
            if not mudou:
                return
            self.fb = bytearray(rgbx)
            self._fim_quadro(mudou)

    def _fim_quadro(self, mudou):  # com self.cond
        self.quadro += 1
        for c in self.clientes:
            c.dano.extend(mudou)
        self.cond.notify_all()
        if self.gravar:
            dados = png(self.largura, self.altura, self.fb)
            with open(os.path.join(self.gravar, f"quadro_{self.quadro:07d}.png"), "wb") as f:
                f.write(dados)

    def intervalo(self):
        """Mexeu agora há pouco: prints rápidos; parado: mais devagar (a página recebe o tique)."""
        agora = time.monotonic()
        if not self.clientes and agora - self.ultimo_pedido > 5 and agora - self.ultima_entrada > 5:
            return 2.0  # ninguém olhando (o APK mostra a placa direto): sobra processador para o Linux
        return 0.1 if agora - self.ultima_entrada < 3 else 0.4

    def recorte(self, x, y, w, h):
        """Pixels (R,G,B,X) de uma região (chamar com self.cond)."""
        W = self.largura
        return b"".join(bytes(self.fb[((y + r) * W + x) * 4:((y + r) * W + x + w) * 4]) for r in range(h))

    def frame_png(self):
        self.ultimo_pedido = time.monotonic()
        with self.cond:
            if self.png_cache[0] != self.quadro:
                self.png_cache = (self.quadro, png(self.largura, self.altura, self.fb))
            return self.png_cache

    def esperar_quadro(self, depois, segundos=10.0):
        with self.cond:
            self.cond.wait_for(lambda: self.quadro > depois or not self.vivo, timeout=segundos)
        return self.frame_png()

    # --- entrada: fila com ritmo fixo ---
    def _teclas(self):
        try:
            while True:
                item = self.fila_teclas.get()
                if isinstance(item, float):
                    time.sleep(item)
                    continue
                self.executar(item)
                time.sleep(INTERVALO_TECLA)
        except (OSError, ConnectionError):
            pass

    def iniciar_entrada(self):
        threading.Thread(target=self._teclas, daemon=True).start()

    def evento(self, e):
        self.ultima_entrada = time.monotonic()
        t = e.get("t")
        if t == "ponteiro":
            self.ponteiro(e["x"], e["y"], int(e.get("b", 0)))
        elif t == "tecla":
            if "d" in e:  # teclado físico: o Shift já vem apertado por ele
                self.nome(e["k"], bool(e["d"]))
            else:  # apertar e soltar (teclado do Android, botões da barra)
                self.digitar(e["k"])
        elif t == "texto":
            for ch in e["v"]:
                self.digitar(ch)
        elif t == "atalho":
            for k in e["k"]:
                self.nome(k, True)
            self.fila_teclas.put(float(e.get("segurar", 0.4)))  # segura (na fila, depois de apertar)
            for k in reversed(e["k"]):
                self.nome(k, False)

    def estado(self):
        return {"quadro": self.quadro, "largura": self.largura, "altura": self.altura, "vivo": self.vivo}


class TelaQmp(TelaBase):
    """Versão de RECUPERAÇÃO (fora do Gentoo): o próprio QEMU tira o print da tela (QMP
    "screendump") num FIFO — sem VNC e sem gravar arquivo a cada quadro — e o toque/teclado
    vão pelo QMP ("input-send-event": teclas físicas e mouse absoluto do usb-tablet)."""

    def __init__(self, host, porta, gravar=None, layout="br"):
        super().__init__(gravar, layout)
        self.host, self.porta = host, porta
        self.sock = self.arq = None
        self.trava_qmp = threading.Lock()
        self.botoes = 0
        self.pasta = tempfile.mkdtemp(prefix="gsd-tela-")
        self.cano = os.path.join(self.pasta, "tela.ppm")
        try:
            os.mkfifo(self.cano, 0o600)
            self.fifo = True
        except (OSError, AttributeError):
            self.fifo = False

    def conectar(self, espera=60):
        fim = time.time() + espera
        while True:
            try:
                self.sock = socket.create_connection((self.host, self.porta), timeout=5)
                break
            except OSError:
                if time.time() > fim:
                    raise
                time.sleep(0.3)
        self.sock.settimeout(30)
        self.arq = self.sock.makefile("rwb")
        ola = self.arq.readline()
        if b"QMP" not in ola:
            raise ConnectionError(f"não é o QMP do QEMU: {ola[:60]!r}")
        self.comando({"execute": "qmp_capabilities"})
        self.vivo = True
        self.iniciar_entrada()

    def comando(self, cmd):
        with self.trava_qmp:
            self.arq.write(json.dumps(cmd).encode() + b"\n")
            self.arq.flush()
            while True:
                linha = self.arq.readline()
                if not linha:
                    raise ConnectionError("o QEMU fechou o QMP")
                r = json.loads(linha)
                if "return" in r:
                    return r["return"]
                if "error" in r:
                    raise ConnectionError(r["error"].get("desc", str(r)))

    def tirar_print(self):
        lido = {}
        if self.fifo:  # o leitor abre o cano antes; o QEMU escreve e fecha
            def ler():
                with open(self.cano, "rb") as f:
                    lido["d"] = f.read()
            t = threading.Thread(target=ler, daemon=True)
            t.start()
            self.comando({"execute": "screendump", "arguments": {"filename": self.cano}})
            t.join(10)
        else:
            self.comando({"execute": "screendump", "arguments": {"filename": self.cano}})
            with open(self.cano, "rb") as f:
                lido["d"] = f.read()
        return ler_ppm(lido.get("d", b""))

    def rodar(self):
        try:
            while self.vivo:
                t0 = time.monotonic()
                w, h, rgbx = self.tirar_print()
                self.novo_print(w, h, rgbx)
                time.sleep(max(0.0, self.intervalo() - (time.monotonic() - t0)))
        except (ConnectionError, OSError, ValueError):
            pass
        finally:
            self.vivo = False
            with self.cond:
                self.cond.notify_all()

    def executar(self, eventos):
        self.comando({"execute": "input-send-event", "arguments": {"events": eventos}})

    def ponteiro(self, x, y, botoes):
        x = max(0, min(max(self.largura, 1) - 1, int(x)))
        y = max(0, min(max(self.altura, 1) - 1, int(y)))
        self.foco = (x, y)
        ev = [{"type": "abs", "data": {"axis": "x", "value": x * 0x7FFF // max(self.largura - 1, 1)}},
              {"type": "abs", "data": {"axis": "y", "value": y * 0x7FFF // max(self.altura - 1, 1)}}]
        for i, nome in enumerate(("left", "middle", "right", "wheel-up", "wheel-down")):
            bit = 1 << i
            if (botoes & bit) != (self.botoes & bit):
                ev.append({"type": "btn", "data": {"down": bool(botoes & bit), "button": nome}})
        self.botoes = botoes
        self.executar(ev)  # mouse sem fila: na hora

    def fisica(self, code, apertada):
        self.fila_teclas.put([{"type": "key", "data": {"down": apertada, "key": {"type": "number", "data": code}}}])

    def nome(self, k, apertada):
        code = XT.get(k) or (self.mapa[k.lower()][-1][0] if len(k) == 1 and k.lower() in self.mapa else None)
        if code:
            self.fisica(code, apertada)

    def digitar(self, ch):
        if ch == "\n":
            ch = "Enter"
        passos = [(XT[ch], False)] if ch in XT else self.mapa.get(ch)
        for code, shift in passos or []:
            if shift:
                self.fisica(XT["Shift"], True)
            self.fisica(code, True)
            self.fisica(code, False)
            if shift:
                self.fisica(XT["Shift"], False)


def ler_ppm(d):
    """PPM (P6) -> (largura, altura, R,G,B,X)."""
    if d[:2] != b"P6":
        raise ValueError("o print não é PPM")
    campos, i = [], 2
    while len(campos) < 3:
        while d[i:i + 1].isspace():
            i += 1
        if d[i:i + 1] == b"#":
            i = d.index(b"\n", i) + 1
            continue
        j = i
        while d[j:j + 1].isdigit():
            j += 1
        campos.append(int(d[i:j]))
        i = j
    i += 1
    w, h = campos[0], campos[1]
    rgb = d[i:i + w * h * 3]
    if len(rgb) < w * h * 3:
        raise ValueError("print cortado")
    rgbx = bytearray(w * h * 4)
    rgbx[0::4], rgbx[1::4], rgbx[2::4] = rgb[0::3], rgb[1::3], rgb[2::3]
    return w, h, rgbx


# nomes de tecla do navegador -> keysym do X (para o xdotool, dentro do Gentoo)
NOMES_X = {"Enter": "Return", "Backspace": "BackSpace", "ArrowLeft": "Left", "ArrowRight": "Right",
           "ArrowUp": "Up", "ArrowDown": "Down", "Control": "Control_L", "Alt": "Alt_L", "Shift": "Shift_L",
           "Meta": "Super_L", "Super": "Super_L", "PageUp": "Prior", "PageDown": "Next", "Escape": "Escape",
           "Tab": "Tab", "Delete": "Delete", "Home": "Home", "End": "End", "Insert": "Insert", " ": "space",
           **{f"F{n}": f"F{n}" for n in range(1, 13)}}


class PrintDireto:
    """Print da tela do X direto da memória (XGetImage pela libX11, com ctypes): bem mais rápido
    que abrir o xwd a cada quadro — dentro da emulação, abrir um programa custa caro."""

    class XImage(ctypes.Structure):
        _fields_ = [("width", ctypes.c_int), ("height", ctypes.c_int), ("xoffset", ctypes.c_int),
                    ("format", ctypes.c_int), ("data", ctypes.c_void_p), ("byte_order", ctypes.c_int),
                    ("bitmap_unit", ctypes.c_int), ("bitmap_bit_order", ctypes.c_int),
                    ("bitmap_pad", ctypes.c_int), ("depth", ctypes.c_int),
                    ("bytes_per_line", ctypes.c_int), ("bits_per_pixel", ctypes.c_int),
                    ("red_mask", ctypes.c_ulong), ("green_mask", ctypes.c_ulong),
                    ("blue_mask", ctypes.c_ulong)]

    def __init__(self, display, ambiente):
        nome = ctypes.util.find_library("X11") or "libX11.so.6"
        x = self.x = ctypes.CDLL(nome)
        x.XOpenDisplay.restype = ctypes.c_void_p
        x.XOpenDisplay.argtypes = [ctypes.c_char_p]
        x.XDefaultRootWindow.restype = ctypes.c_ulong
        x.XDefaultRootWindow.argtypes = [ctypes.c_void_p]
        x.XGetWindowAttributes.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_void_p]
        x.XGetImage.restype = ctypes.POINTER(self.XImage)
        x.XGetImage.argtypes = [ctypes.c_void_p, ctypes.c_ulong, ctypes.c_int, ctypes.c_int,
                                ctypes.c_uint, ctypes.c_uint, ctypes.c_ulong, ctypes.c_int]
        x.XDestroyImage.argtypes = [ctypes.POINTER(self.XImage)]
        x.XDisplayWidth.argtypes = x.XDisplayHeight.argtypes = [ctypes.c_void_p, ctypes.c_int]
        # um erro do X não pode fechar o /opt: só marca a conexão como perdida e abre outra
        tipo_erro = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)
        self._erro = tipo_erro(lambda d, e: 0)
        x.XSetErrorHandler(self._erro)
        self._io = tipo_erro(lambda d, e: self._perdeu())
        # o padrão da libX11 fecha o programa quando o X cai: troca pelos dois avisos acima
        self._io_aviso = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_void_p)(lambda d: self._perdeu())
        x.XSetIOErrorHandler(self._io_aviso)
        if hasattr(x, "XSetIOErrorExitHandler"):
            x.XSetIOErrorExitHandler.argtypes = [ctypes.c_void_p, tipo_erro, ctypes.c_void_p]
        self.nome, self.ambiente, self.d = display.encode(), ambiente, None
        # o mouse usa a MESMA conexão (XTEST, sem abrir programa nenhum): uma trava entre os dois
        self.trava = threading.Lock()
        self.xtest = None
        try:
            t = ctypes.CDLL(ctypes.util.find_library("Xtst") or "libXtst.so.6")
            t.XTestFakeMotionEvent.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_ulong]
            t.XTestFakeButtonEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint, ctypes.c_int, ctypes.c_ulong]
            self.xtest = t
        except OSError:
            pass
        x.XFlush.argtypes = [ctypes.c_void_p]

    def _perdeu(self):
        self.d = None  # o X caiu (ou reiniciou): a próxima tentativa abre de novo
        return 0

    def abrir(self):
        if self.ambiente.get("XAUTHORITY"):
            os.environ["XAUTHORITY"] = self.ambiente["XAUTHORITY"]
        d = self.x.XOpenDisplay(self.nome)
        if not d:
            raise ConnectionError("o X ainda não ligou")
        if hasattr(self.x, "XSetIOErrorExitHandler"):
            self.x.XSetIOErrorExitHandler(d, self._io, None)
        self.d, self.raiz = d, self.x.XDefaultRootWindow(d)

    def mouse(self, x, y, botoes_mudados):
        """Move o mouse e aperta/solta botões direto no X (microssegundos, sem o xdotool).
        botoes_mudados: [(número do botão do X, apertado?)]. False se não deu (usa o xdotool)."""
        if not self.xtest:
            return False
        with self.trava:
            if not self.d:
                try:
                    self.abrir()
                except ConnectionError:
                    return False
            self.xtest.XTestFakeMotionEvent(self.d, -1, x, y, 0)
            for num, apertado in botoes_mudados:
                self.xtest.XTestFakeButtonEvent(self.d, num, 1 if apertado else 0, 0)
            self.x.XFlush(self.d)
            return bool(self.d)

    def tirar(self):
        with self.trava:
            return self._tirar()

    def _tirar(self):
        if not self.d:
            self.abrir()
        w, h = self.x.XDisplayWidth(self.d, 0), self.x.XDisplayHeight(self.d, 0)
        img = self.x.XGetImage(self.d, self.raiz, 0, 0, w, h, 0xFFFFFFFF, 2)  # ZPixmap
        if not img or not self.d:
            self.d = None
            raise ConnectionError("print do X falhou")
        try:
            i = img.contents
            if i.bits_per_pixel not in (24, 32):
                raise ValueError(f"X com {i.bits_per_pixel} bits por pixel")
            bruto = ctypes.string_at(i.data, i.bytes_per_line * i.height)
            rgbx = separar_canais(bruto, i.width, i.height, i.bytes_per_line, i.byte_order,
                                  (i.red_mask, i.green_mask, i.blue_mask), i.bits_per_pixel)
            return i.width, i.height, rgbx
        finally:
            self.x.XDestroyImage(img)


class PrintFb:
    """Antes da área de trabalho abrir (o X ainda não ligou): print do console direto do
    framebuffer (/dev/fb0). Assim o /opt fica sempre no ar, do boot até o desktop."""

    def __init__(self, n=0):
        self.dev, self.sys = f"/dev/fb{n}", f"/sys/class/graphics/fb{n}"

    def _ler(self, nome):
        with open(f"{self.sys}/{nome}") as f:
            return f.read().strip()

    def tirar(self):
        w, h = (int(v) for v in self._ler("virtual_size").split(","))
        bpp, linha = int(self._ler("bits_per_pixel")), int(self._ler("stride"))
        if bpp != 32 or not w or not h:
            raise ValueError(f"framebuffer com {bpp} bits por pixel")
        with open(self.dev, "rb") as f:
            bruto = f.read(linha * h)
        if len(bruto) < linha * h:
            raise ValueError("framebuffer cortado")
        return w, h, separar_canais(bruto, w, h, linha, 0, (0xFF0000, 0xFF00, 0xFF), 32)


def quadro_espera(w=640, h=480):
    """Sem X e sem framebuffer: um quadro liso (o /opt continua respondendo)."""
    return w, h, bytearray(b"\x1d\x1b\x2e\x00" * (w * h))


class TelaX(TelaBase):
    """Versão NORMAL (dentro do Gentoo, em /opt/gsd): tira o print da tela do X — da placa de
    vídeo de verdade ou da placa falsa (driver dummy) — com xwd, e manda toque/teclado com xdotool.
    Funciona mesmo quando a máquina virtual não mostra imagem nenhuma."""

    def __init__(self, display=":0", gravar=None, placa="real"):
        super().__init__(gravar, "br")
        self.display, self.placa = display, placa
        self.botoes = 0
        self.direto = None  # PrintDireto (rápido) ou False (xwd)
        self.console = PrintFb()

    def ambiente(self):
        env = dict(os.environ, DISPLAY=self.display, LC_ALL="C.UTF-8")  # xdotool lê o texto em UTF-8
        auth = xauthority(self.display)
        if auth:
            env["XAUTHORITY"] = auth
        return env

    def tirar_print(self):
        if self.direto is None:
            try:
                self.direto = PrintDireto(self.display, self.ambiente())
            except OSError:
                self.direto = False  # sem libX11 pelo ctypes: usa o xwd
        if self.direto:
            if not self.direto.d:  # o X ainda não ligou (ou reiniciou): o cookie pode ter mudado
                self.direto.ambiente = self.ambiente()
            return self.direto.tirar()
        r = subprocess.run(["xwd", "-root", "-silent"], capture_output=True, env=self.ambiente(), timeout=10)
        if r.returncode != 0:
            raise ConnectionError(r.stderr.decode(errors="replace").strip() or "xwd falhou")
        return ler_xwd(r.stdout)

    def rodar(self):
        self.vivo = True
        self.iniciar_entrada()
        falhas = 0
        while True:
            t0 = time.monotonic()
            try:
                w, h, rgbx = self.tirar_print()
                self.novo_print(w, h, rgbx)
                falhas = 0
            except Exception:  # noqa: BLE001 — qualquer erro: o /opt não pode parar
                # o X ainda não subiu (ou reiniciou): mostra o console (framebuffer) e tenta o X
                # de novo no próximo quadro — o /opt nunca fica fora do ar
                falhas += 1
                try:
                    self.novo_print(*self.console.tirar())
                except Exception:  # noqa: BLE001
                    if not self.largura:  # nada na tela ainda: um quadro liso (senão fica o último)
                        self.novo_print(*quadro_espera())
                time.sleep(max(0.25, self.intervalo() - (time.monotonic() - t0)))
                continue
            time.sleep(max(0.0, self.intervalo() - (time.monotonic() - t0)))

    def executar(self, args):
        subprocess.run(["xdotool", *args], env=self.ambiente(), capture_output=True, timeout=10)

    def ponteiro(self, x, y, botoes):
        x = max(0, min(max(self.largura, 1) - 1, int(x)))
        y = max(0, min(max(self.altura, 1) - 1, int(y)))
        self.foco = (x, y)
        mudados = [(i + 1, bool(botoes & (1 << i))) for i in range(5) if (botoes ^ self.botoes) & (1 << i)]
        self.botoes = botoes
        # rápido: XTEST pela conexão que já tira o print (o toque chega na hora, sem fila)
        if self.direto and self.direto.mouse(x, y, mudados):
            return
        args = ["mousemove", str(x), str(y)]
        for num, apertado in mudados:
            args += ["mousedown" if apertado else "mouseup", str(num)]
        self.executar(args)

    def nome(self, k, apertada):
        sym = NOMES_X.get(k, k)
        self.fila_teclas.put(["keydown" if apertada else "keyup", sym])

    def digitar(self, ch):
        if ch == "\n":
            ch = "Enter"
        if ch in NOMES_X:
            self.fila_teclas.put(["key", NOMES_X[ch]])
        elif ord(ch) < 128:
            self.fila_teclas.put(["type", "--delay", "0", "--", ch])
        else:
            # acentos (ç, ã, é, €...): "type" perde a letra; "key U00E7" não. Maiúscula vai com Shift.
            self.fila_teclas.put(["key", ("shift+" if ch != ch.lower() else "") + f"U{ord(ch):04X}"])

    def estado(self):
        try:  # o /opt liga antes do gsd-placa decidir: lê a placa a cada pedido
            self.placa = open("/run/gsd/placa").read().strip() or self.placa
        except OSError:
            pass
        return dict(super().estado(), placa=self.placa)


def xauthority(display):
    """O cookie do X que o lightdm usa (root lê): -auth do processo do Xorg."""
    if os.environ.get("XAUTHORITY"):
        return os.environ["XAUTHORITY"]
    try:
        for pid in os.listdir("/proc"):
            if not pid.isdigit():
                continue
            try:
                args = open(f"/proc/{pid}/cmdline", "rb").read().split(b"\0")
            except OSError:
                continue
            if args and os.path.basename(args[0]).startswith(b"X") and display.encode() in args and b"-auth" in args:
                return args[args.index(b"-auth") + 1].decode()
    except OSError:
        pass
    return None


def separar_canais(img, w, h, por_linha, ordem, mascaras, bpp=32):
    """Pixels do X (24 ou 32 bits por pixel, com as máscaras de cor) -> R,G,B,X. O tamanho real do
    pixel vem da linha: a placa de verdade (virtio-gpu) pode dizer 24 bits e guardar 4 bytes."""
    tam = 4 if bpp == 32 or por_linha >= w * 4 else 3
    if por_linha != w * tam:
        img = b"".join(img[y * por_linha:y * por_linha + w * tam] for y in range(h))
    rgbx = bytearray(w * h * 4)
    for canal, m in enumerate(mascaras):
        n = (m.bit_length() - 1) // 8
        rgbx[canal::4] = img[(n if ordem == 0 else tam - 1 - n)::tam][:w * h]
    return rgbx


def ler_xwd(d):
    """Print do xwd (formato XWD, ZPixmap 24/32 bits) -> (largura, altura, R,G,B,X)."""
    campos = struct.unpack(">25I", d[:100])
    tam_cab, formato, prof = campos[0], campos[2], campos[3]
    w, h, ordem, bpp, por_linha = campos[4], campos[5], campos[7], campos[11], campos[12]
    masc = campos[14:17]
    ncores = campos[19]
    if formato != 2 or bpp not in (24, 32):
        raise ValueError(f"xwd sem suporte (formato {formato}, {bpp} bits, profundidade {prof})")
    ini = tam_cab + ncores * 12
    img = d[ini:ini + por_linha * h]
    if len(img) < por_linha * h:
        raise ValueError("xwd cortado")
    rgbx = separar_canais(img, w, h, por_linha, ordem, masc, bpp)
    return w, h, rgbx


# ---------------------------------------------------------------- envio por WebSocket

TICK_SEGUNDOS = 1.0       # nada mudou nesse tempo: manda um "tique" (a tela nunca fica em 0 fps)
QUADRO_INTEIRO_SEG = 10   # de tempos em tempos manda a tela inteira (corrige qualquer erro)


def planejar(dano, largura, altura, foco, maximo=24):
    """Decide o que mandar: só as regiões que mudaram, a do foco (onde o usuário mexeu) primeiro.

    Pedaços muito numerosos viram um retângulo só (o que cobre todos); se isso for quase a
    tela inteira, manda a tela inteira.
    """
    if not dano:
        return []
    rets = []
    for x, y, w, h in dano:  # corta o que sair da tela
        w, h = min(w, largura - x), min(h, altura - y)
        if w > 0 and h > 0:
            rets.append((x, y, w, h))
    if not rets:
        return []
    if len(rets) > maximo:
        x0 = min(r[0] for r in rets)
        y0 = min(r[1] for r in rets)
        x1 = max(r[0] + r[2] for r in rets)
        y1 = max(r[1] + r[3] for r in rets)
        rets = [(x0, y0, x1 - x0, y1 - y0)]
    if sum(w * h for _, _, w, h in rets) > 0.6 * largura * altura:
        return [(0, 0, largura, altura)]
    fx, fy = foco

    def distancia(r):
        x, y, w, h = r
        dx = max(x - fx, 0, fx - (x + w))
        dy = max(y - fy, 0, fy - (y + h))
        return dx * dx + dy * dy

    return sorted(set(rets), key=distancia)


def ws_aceitar(chave):
    return base64.b64encode(hashlib.sha1((chave + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()


def ws_quadro(opcode, dados):
    """Monta um quadro WebSocket do servidor (sem máscara)."""
    n = len(dados)
    if n < 126:
        cab = struct.pack(">BB", 0x80 | opcode, n)
    elif n < 65536:
        cab = struct.pack(">BBH", 0x80 | opcode, 126, n)
    else:
        cab = struct.pack(">BBQ", 0x80 | opcode, 127, n)
    return cab + dados


def ws_ler(arquivo):
    """Lê um quadro do cliente (com máscara). Devolve (opcode, dados) ou (None, b"") se fechou."""
    cab = arquivo.read(2)
    if len(cab) < 2:
        return None, b""
    opcode, n = cab[0] & 0x0F, cab[1] & 0x7F
    if n == 126:
        n = struct.unpack(">H", arquivo.read(2))[0]
    elif n == 127:
        n = struct.unpack(">Q", arquivo.read(8))[0]
    mascara = arquivo.read(4) if cab[1] & 0x80 else b"\0\0\0\0"
    dados = bytearray(arquivo.read(n))
    for i in range(len(dados)):
        dados[i] ^= mascara[i % 4]
    return opcode, bytes(dados)


class ClienteWS:
    """Uma tela conectada: recebe, sem pedir, só as regiões que mudaram."""

    def __init__(self, tela, sock):
        self.tela, self.sock = tela, sock
        self.dano = []
        self.tudo = True      # a primeira mensagem é a tela inteira
        self.fechado = False
        self.trava = threading.Lock()
        self.ultimo_inteiro = 0.0

    def enviar(self, opcode, dados):
        with self.trava:
            self.sock.sendall(ws_quadro(opcode, dados))

    def empurrar(self):
        """Laço de envio: espera mudança (ou 1 s) e manda; nunca fica parado sem mandar nada."""
        t = self.tela
        try:
            while not self.fechado:
                with t.cond:
                    t.cond.wait_for(lambda: self.dano or self.tudo or self.fechado or not t.vivo,
                                    timeout=TICK_SEGUNDOS)
                    if self.fechado or not t.vivo:
                        break
                    W, H, q = t.largura, t.altura, t.quadro
                    agora = time.monotonic()
                    inteiro = self.tudo or (agora - self.ultimo_inteiro > QUADRO_INTEIRO_SEG and not self.dano)
                    rets = [(0, 0, W, H)] if inteiro else planejar(self.dano, W, H, t.foco)
                    self.dano, self.tudo = [], False
                    if inteiro:
                        self.ultimo_inteiro = agora
                    pedacos = [(r, t.recorte(*r)) for r in rets]
                if not pedacos:  # nada mudou em 1 s: "tique" (conta como quadro)
                    self.enviar(0x2, struct.pack(">BI", 3, q))
                    continue
                for i, ((x, y, w, h), px) in enumerate(pedacos):
                    ultimo = int(i == len(pedacos) - 1)
                    cab = struct.pack(">BBHHHHHHI", 1, ultimo, x, y, w, h, W, H, q)
                    self.enviar(0x2, cab + png(w, h, px))
        except OSError:
            pass
        finally:
            self.fechado = True


# ---------------------------------------------------------------- página no navegador

PAGINA = r"""<!doctype html>
<html lang="pt-BR"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>Gentoo Sob Demanda</title>
<style>
 html,body{margin:0;height:100%;background:#111;color:#ddd;font:14px sans-serif;overflow:hidden;touch-action:none}
 #barra{position:fixed;left:0;right:0;bottom:0;display:flex;gap:4px;padding:4px;background:#222;overflow-x:auto;z-index:2}
 #barra button{flex:0 0 auto;min-width:44px;height:40px;border:0;border-radius:6px;background:#3a3a3a;color:#fff;font-size:14px}
 #barra button.on{background:#54487a}
 #tela{position:absolute;left:0;top:0;right:0;bottom:48px;display:flex;align-items:center;justify-content:center}
 canvas{max-width:100%;max-height:100%;image-rendering:auto;background:#000;cursor:none}
 /* cursor do mouse desenhado por cima da tela: o print da placa virtio não traz o cursor do X */
 #cursor{position:fixed;left:0;top:0;height:1.5cm;width:auto;pointer-events:none;z-index:1;display:none;
   margin:-2px 0 0 -2px;filter:drop-shadow(1px 2px 2px rgba(0,0,0,.6))}
 body.controle #cursor{display:none!important}
 #info{position:fixed;top:4px;right:6px;font-size:11px;opacity:.6;z-index:2}
 #entrada{position:fixed;left:-1000px;top:0;width:10px;height:10px;opacity:0}
 #setas{position:fixed;right:10px;bottom:60px;display:grid;grid-template-columns:repeat(3,52px);
   grid-template-rows:repeat(3,52px);gap:4px;z-index:3;opacity:.55;touch-action:none}
 #setas.oculto{display:none}
 #setas button{border:0;border-radius:10px;background:#3a3a3a;color:#fff;font-size:24px;user-select:none}
 #setas button:active{background:#54487a}
 /* modo TV: só a tela, ocupando tudo */
 body.tv #barra, body.tv #setas, body.tv #entrada{display:none}
 body.tv #tela{bottom:0} body.tv #info{opacity:.25}
 /* modo controle: o celular vira touchpad + teclado + atalhos; a tela vai na TV */
 body.controle #tela{display:none}
 #touchpad{display:none;position:absolute;left:0;top:0;right:0;bottom:48px;background:#1b1b1b;
   color:#777;font-size:15px;text-align:center;padding-top:30vh;line-height:1.7;touch-action:none;user-select:none}
 body.controle #touchpad{display:block}
 #ligando{display:none;position:fixed;inset:0;z-index:9;background:#111;color:#eee;font-size:22px;
   flex-direction:column;align-items:center;justify-content:center;gap:18px;text-align:center}
 body.controle #ligando.ativo{display:flex}
 #ligando .roda{width:46px;height:46px;border:5px solid #444;border-top-color:#8a7bd6;border-radius:50%;animation:gira 1s linear infinite}
 #ligando button{border:0;border-radius:8px;background:#333;color:#bbb;padding:10px 16px;font-size:14px}
 @keyframes gira{to{transform:rotate(360deg)}}
 #arrastar{display:none} body.controle #arrastar{display:inline-block}
 #aviso{display:none;position:fixed;left:8px;right:8px;top:8px;z-index:8;background:#3b2f12;color:#ffe2a6;
   border:1px solid #a7802c;border-radius:10px;padding:12px 40px 12px 14px;font-size:15px;line-height:1.4}
 #aviso.ativo{display:block} #aviso.bom{background:#163222;color:#bff0cf;border-color:#3c8a5a}
 #aviso button{position:absolute;right:6px;top:6px;border:0;background:none;color:inherit;font-size:20px}
 #versao{position:fixed;top:4px;left:6px;font-size:11px;opacity:.6;z-index:2}
 /* tela de carregamento (só no APK): logo + bolinha girando + linha + o que está iniciando + CMD */
 #carga{display:none;position:fixed;inset:0;z-index:7;background:#0c0b12;color:#ddd;overflow:hidden}
 #carga.ativo{display:block} body.controle #carga{display:none}
 #carga .meio{position:absolute;left:0;right:0;top:14%;display:flex;flex-direction:column;align-items:center;gap:12px}
 #carga .logo{position:relative;width:112px;height:112px}
 #carga .logo svg{width:112px;height:112px}
 #carga .logo .roda{position:absolute;inset:-14px;border:4px solid transparent;border-top-color:#8a7bd6;
   border-right-color:#8a7bd6;border-radius:50%;animation:gira 1s linear infinite}
 #carga .nome{font-size:24px;letter-spacing:1px;color:#f2f0fa;font-weight:600;margin-top:6px}
 #carga .sub{font-size:12px;color:#8f89a8;margin-top:-8px;letter-spacing:.5px}
 #carga .linha{width:min(76vw,420px);height:6px;background:#2a2638;border-radius:3px;overflow:hidden;margin-top:8px}
 #carga .linha div{height:100%;width:3%;background:linear-gradient(90deg,#6a5bb0,#b3a6f2);transition:width .8s}
 #carga .dados{width:min(76vw,420px);display:flex;justify-content:space-between;font-size:12px;color:#8f89a8;margin-top:-6px}
 #etapa{max-width:86vw;font-size:15px;color:#e4e0f5;text-align:center;min-height:1.4em;white-space:nowrap;
   overflow:hidden;text-overflow:ellipsis}
 #fases{list-style:none;margin:6px 0 0;padding:0;display:flex;flex-direction:column;gap:7px;width:min(76vw,300px)}
 #fases li{display:flex;align-items:center;gap:10px;font-size:13px;color:#5f5a74}
 #fases li i{flex:none;width:18px;height:18px;border-radius:50%;border:2px solid #3a3550;display:grid;place-items:center;
   font-style:normal;font-size:11px;font-weight:700}
 #fases li.feita{color:#a9a3c4} #fases li.feita i{background:#3d8f5f;border-color:#3d8f5f;color:#fff}
 #fases li.agora{color:#f2f0fa} #fases li.agora i{border-color:#9d8ee8;border-top-color:transparent;animation:gira .9s linear infinite}
 #dica{font-size:12px;color:#7c7695;text-align:center;max-width:80vw;min-height:1.3em}
 #cmd{position:absolute;left:8px;bottom:8px;width:min(52vw,380px);max-height:24vh;margin:0;padding:22px 8px 6px;
   background:#07060bcc;border:1px solid #2c2840;border-radius:8px;color:#9fd8a8;font:10px/1.45 monospace;
   white-space:pre-wrap;word-break:break-word;overflow:hidden;opacity:.9}
 #cmd::before{content:"CMD";position:absolute;top:5px;left:8px;font:600 10px sans-serif;color:#7c7695;letter-spacing:1px}
 #cmd.fechado{max-height:none;height:0;padding:22px 8px 0;width:60px}
 #erroTopo{display:none;position:absolute;left:8px;right:8px;top:8px;background:#5a1010;color:#ffd6d6;
   border:1px solid #c33;border-radius:10px;padding:10px 12px;font-size:14px;line-height:1.4}
 #erroTopo.ativo{display:block}
 #carga.pisca{animation:pisca .35s ease-in-out 5 alternate}
 @keyframes pisca{from{background:#0c0b12}to{background:#7a0d0d}}
 #verTela{position:absolute;right:8px;bottom:8px;border:0;border-radius:8px;background:#2a2638;color:#bbb;
   padding:9px 14px;font-size:13px}
</style></head><body>
<div id="tela"><canvas id="c" width="640" height="480"></canvas></div>
<svg id="cursor" viewBox="0 0 20 30" aria-hidden="true"><path d="M2 2 L2 24 L7.5 18.5 L11.5 27.5 L15 26 L11 17 L18.5 17 Z"
 fill="#fff" stroke="#111" stroke-width="1.6" stroke-linejoin="round"/></svg>
<div id="info">ligando...</div>
<div id="versao"></div>
<div id="aviso"><span id="avisoTexto"></span><button id="fecharAviso">✕</button></div>
<div id="carga"><div id="erroTopo"></div>
 <div class="meio"><div class="logo"><div class="roda"></div>
  <svg viewBox="0 0 100 100" aria-hidden="true"><defs><linearGradient id="lg" x1="0" y1="0" x2="1" y2="1">
   <stop offset="0" stop-color="#f1eefc"/><stop offset="1" stop-color="#9d8ee8"/></linearGradient></defs>
   <rect id="ladrilho" x="6" y="6" width="88" height="88" rx="22" fill="#2e2747"/>
   <g id="gota" transform="translate(16 16) scale(.68)">
   <path d="M34 10C64 0 94 20 88 47C84 64 64 70 50 81C41 88 28 95 19 88C11 81 21 71 36 63C46 57 39 53 28 51C9 47 5 21 34 10Z" fill="url(#lg)"/>
   <path d="M52 25C62 23 70 30 67 38C65 44 57 46 51 43C44 40 43 27 52 25Z" fill="#2e2747"/></g></svg></div>
  <div class="nome" id="cargaNome">Linux mod</div><div class="sub" id="cargaSub">Gentoo Sob Demanda</div>
  <div class="linha"><div id="progresso"></div></div>
  <div class="dados"><span id="cargaPctTxt">3%</span><span id="cargaTempo">0 s</span></div>
  <div id="etapa">Ligando…</div>
  <ul id="fases"><li data-f="0"><i></i>Firmware da máquina</li><li data-f="1"><i></i>GRUB e o Linux</li>
   <li data-f="2"><i></i>Serviços do sistema</li><li data-f="3"><i></i>Área de trabalho</li></ul>
  <div id="dica"></div></div>
 <pre id="cmd"></pre><button id="verTela">ver a tela</button></div>
<div id="touchpad">Touchpad<br>arrastar o dedo: mexe o mouse · tocar: clique<br>
 2 dedos: tocar = botão direito · arrastar = rolar<br>⌨ teclado · ✥ setas</div>
<div id="ligando" class="ativo"><div class="roda"></div><div>Ligando TV controle…</div>
 <button id="pularLigando">Já está na TV</button></div>
<textarea id="entrada" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false"></textarea>
<div id="setas">
 <span></span><button data-s="ArrowUp">▲</button><span></span>
 <button data-s="ArrowLeft">◀</button><span></span><button data-s="ArrowRight">▶</button>
 <span></span><button data-s="ArrowDown">▼</button><span></span>
</div>
<div id="barra">
 <button id="kb">⌨</button><button id="mostrarSetas" class="on" title="setas na tela">✥</button><button id="arrastar" title="segurar o botão do mouse">🖱 segurar</button><button data-m="Control">Ctrl</button><button data-m="Alt">Alt</button>
 <button data-m="Shift">Shift</button><button data-m="Super">❖</button>
 <button data-k="Escape">Esc</button><button data-k="Tab">Tab</button>
 <button data-k="ArrowLeft">←</button><button data-k="ArrowUp">↑</button>
 <button data-k="ArrowDown">↓</button><button data-k="ArrowRight">→</button>
 <button data-k="Enter">⏎</button><button data-k="Backspace">⌫</button>
 <button id="ctrl8">Ctrl+8 #</button><button id="onemo">ONEMO</button>
 <button data-a='["Control","Alt","Delete"]'>Ctrl+Alt+Del</button>
 <button data-a='["Control","Alt","F7"]' title="volta para a tela gráfica">Ctrl+Alt+F7</button>
 <button data-a='["Control","Alt","F1"]' title="console de texto">Ctrl+Alt+F1</button>
 <button data-k="F1">F1</button><button data-k="F2">F2</button><button data-k="F3">F3</button>
 <button data-k="F4">F4</button><button data-k="F5">F5</button><button data-k="F6">F6</button>
 <button data-k="F7">F7</button><button data-k="F8">F8</button><button data-k="F9">F9</button>
 <button data-k="F10">F10</button><button data-k="F11">F11</button><button data-k="F12">F12</button>
</div>
<script>
const c=document.getElementById('c'),g=c.getContext('2d'),info=document.getElementById('info');
const ent=document.getElementById('entrada');
let quadro=0, W=640, H=480, mods={};
let ws=null, falhasWs=0, n=0, t0=performance.now(), fila=Promise.resolve();
// fonte da tela: '/g' = versão NORMAL (o /opt/gsd dentro do Gentoo, placa real ou falsa);
// '' = versão de RECUPERAÇÃO (o print que o próprio QEMU tira). O servidor diz qual usar.
let fonte='', geracao=0;
// cursor (~1,5 cm): fica onde o último toque/mouse mandou o ponteiro do Gentoo
let curX=-1,curY=-1;
function mostrarCursor(){
  const cur=document.getElementById('cursor');if(!cur||curX<0)return;
  const r=c.getBoundingClientRect();if(!r.width)return;
  cur.style.transform=`translate(${r.left+curX*r.width/W}px,${r.top+curY*r.height/H}px)`;cur.style.display='block';
}
addEventListener('resize',mostrarCursor);
function manda(evs){
  for(let i=evs.length-1;i>=0;i--)if(evs[i].t==='ponteiro'){curX=evs[i].x;curY=evs[i].y;mostrarCursor();
    if(modo==='controle')fetch('/mouse',{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({x:Math.round(curX),y:Math.round(curY)})}).catch(()=>{}); // a TV desenha o cursor
    break;}
  if(ws&&ws.readyState===1){ws.send(JSON.stringify(evs));return;}
  fetch(fonte+'/entrada',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(evs)});
}
function contar(q){ // um "quadro" = um lote de regiões (ou o tique de 1 s): nunca 0 fps
  quadro=q; n++;
  const dt=performance.now()-t0;
  if(dt>=1000){info.textContent=`${W}×${H} · ${Math.max(1,Math.round(n*1000/dt))} fps · quadro ${quadro}`;t0=performance.now();n=0;}
}
// ---- quadros empurrados pelo servidor (WebSocket): só as regiões que mudaram ----
function conectar(){
  const minha=geracao;
  ws=new WebSocket((location.protocol==='https:'?'wss://':'ws://')+location.host+fonte+'/ws');
  ws.binaryType='arraybuffer';
  ws.geracao=minha;
  ws.onopen=()=>{falhasWs=0;info.textContent='conectado';};
  ws.onmessage=e=>{
    const d=new DataView(e.data), tipo=d.getUint8(0);
    if(tipo===3){contar(d.getUint32(1));return;}               // tique: nada mudou
    if(tipo!==1)return;
    const ultimo=d.getUint8(1),x=d.getUint16(2),y=d.getUint16(4),
          FW=d.getUint16(10),FH=d.getUint16(12),q=d.getUint32(14);
    const blob=new Blob([new Uint8Array(e.data,18)],{type:'image/png'});
    fila=fila.then(()=>createImageBitmap(blob)).then(img=>{      // desenha na ordem que chegou
      if(c.width!==FW||c.height!==FH){c.width=W=FW;c.height=H=FH;}
      g.drawImage(img,x,y); if(ultimo){contar(q); if(modo==='tv')avisarTvPronta();}
    }).catch(()=>{});
  };
  ws.onclose=e=>{if(e.target.geracao!==geracao)return; // trocou de versão: o novo já conectou
    ws=null;falhasWs++;
    if(falhasWs>=3){info.textContent='sem WebSocket: modo pedindo quadro a quadro';frames();return;}
    info.textContent='reconectando...';setTimeout(conectar,1000);};
}
// ---- modo antigo (se o WebSocket não passar por algum proxy) ----
async function frames(){
  for(;;){
    try{
      const r=await fetch(fonte+'/frame?depois='+quadro,{cache:'no-store'});
      if(r.status==204){info.textContent='máquina desligada';await new Promise(s=>setTimeout(s,1000));continue;}
      const q=+r.headers.get('X-Quadro');
      const img=await createImageBitmap(await r.blob());
      if(c.width!=img.width||c.height!=img.height){c.width=W=img.width;c.height=H=img.height;}
      g.drawImage(img,0,0); contar(q);
    }catch(e){info.textContent='reconectando...';await new Promise(s=>setTimeout(s,1000));}
  }
}
// ---- vigia: versão normal ou de recuperação (troca na hora e explica o que aconteceu) ----
let avisoVisto=-1;
const aviso=document.getElementById('aviso'),versao=document.getElementById('versao');
document.getElementById('fecharAviso').onclick=()=>aviso.classList.remove('ativo');
function trocarFonte(nova){
  if(nova===fonte)return;
  fonte=nova; geracao++; falhasWs=0;
  if(ws){const v=ws;ws=null;try{v.close();}catch(_){}}
  if(modo!=='controle')conectar(); // o controle só manda toque/teclado (por fonte+'/entrada')
}
async function vigiar(){
  try{
    const e=await (await fetch('/estado',{cache:'no-store'})).json();
    if(e.modo){
      versao.textContent=e.modo==='normal'?('versão normal · /opt'+(e.placa==='falsa'?' · placa de vídeo falsa':''))
        :e.modo==='recuperacao'?'versão de recuperação':'ligando…';
      trocarFonte(e.fonte==='g'?'/g':'');
      if(e.aviso_id!==avisoVisto){
        if(e.aviso&&(avisoVisto>=0||e.modo==='recuperacao')){
          document.getElementById('avisoTexto').textContent=e.aviso;
          aviso.classList.toggle('bom',e.modo==='normal'); aviso.classList.add('ativo');
          clearTimeout(aviso.t); aviso.t=setTimeout(()=>aviso.classList.remove('ativo'),15000);
        }
        avisoVisto=e.aviso_id;
      }
    }
  }catch(_){}
}
setInterval(vigiar,2000); vigiar();
// ---- modos: normal (tela + controle), tv (só a tela) e controle (celular vira touchpad) ----
const modo=new URLSearchParams(location.search).get('modo')||'';
if(modo)document.body.classList.add(modo);
if(modo==='tv'){ // na TV o toque vem do celular: pergunta onde o mouse está e desenha o cursor
  let mouseN=0;
  setInterval(async()=>{try{const m=await (await fetch('/mouse',{cache:'no-store'})).json();
    if(m.n&&m.n!==mouseN){mouseN=m.n;curX=m.x;curY=m.y;mostrarCursor();}}catch(_){}},120);
}
let tvAvisada=false;
function avisarTvPronta(){ // modo tv: depois do 1º quadro, o app avisa o celular
  if(tvAvisada)return;tvAvisada=true;
  if(window.Android&&Android.tvPronta)Android.tvPronta();
}
window.tvPronta=()=>document.getElementById('ligando').classList.remove('ativo'); // chamado pelo app
document.getElementById('pularLigando').onclick=window.tvPronta;
if(modo==='controle'){
  const tp=document.getElementById('touchpad');
  let cx=320,cy=240,ult=null,mov=0,t0=0,dedos=0,yRolar=null,pend=null,segurando=false;
  async function tamanho(){try{const e=await (await fetch(fonte+'/estado',{cache:'no-store'})).json();
    if(e.largura&&(W!==e.largura||H!==e.altura)){W=e.largura;H=e.altura;cx=W/2;cy=H/2;}}catch(_){}}
  tamanho();setInterval(tamanho,3000);
  const K=()=>1.8*W/Math.max(tp.clientWidth,1); // sensibilidade: atravessar o touchpad ~ 1,8 telas
  const B=()=>segurando?1:0;
  function mover(dx,dy){
    cx=Math.max(0,Math.min(W-1,cx+dx*K()));cy=Math.max(0,Math.min(H-1,cy+dy*K()));
    if(!pend)pend=setTimeout(()=>{pend=null;manda([{t:'ponteiro',x:cx,y:cy,b:B()}]);},30);
  }
  const clique=b=>manda([{t:'ponteiro',x:cx,y:cy,b:b|B()},{t:'ponteiro',x:cx,y:cy,b:B()}]);
  tp.addEventListener('touchstart',e=>{e.preventDefault();
    if(e.touches.length===1&&dedos===0){const t=e.touches[0];ult={x:t.clientX,y:t.clientY};mov=0;t0=Date.now();}
    dedos=Math.max(dedos,e.touches.length);
    if(e.touches.length===2)yRolar=(e.touches[0].clientY+e.touches[1].clientY)/2;
  },{passive:false});
  tp.addEventListener('touchmove',e=>{e.preventDefault();
    if(e.touches.length>=2&&yRolar!==null){const y=(e.touches[0].clientY+e.touches[1].clientY)/2,d=y-yRolar;
      mov+=Math.abs(d);if(Math.abs(d)>28){clique(d<0?16:8);yRolar=y;}return;}
    if(!ult||e.touches.length!==1)return;
    const t=e.touches[0],dx=t.clientX-ult.x,dy=t.clientY-ult.y;
    mov+=Math.abs(dx)+Math.abs(dy);ult={x:t.clientX,y:t.clientY};mover(dx,dy);
  },{passive:false});
  tp.addEventListener('touchend',e=>{e.preventDefault();
    if(e.touches.length>0)return;
    if(Date.now()-t0<300&&mov<12)clique(dedos>=2?4:1); // toque = clique; 2 dedos = botão direito
    dedos=0;yRolar=null;ult=null;
  },{passive:false});
  document.getElementById('arrastar').onclick=e=>{segurando=!segurando;e.target.classList.toggle('on',segurando);
    manda([{t:'ponteiro',x:cx,y:cy,b:B()}]);};
  info.textContent='controle';
} else {
  conectar();
}
// ---- toque = mouse (toque: clique · arrastar: arrasta · segurar: botão direito · 2 dedos: rolar) ----
function pos(t){const r=c.getBoundingClientRect();return{x:(t.clientX-r.left)*W/r.width,y:(t.clientY-r.top)*H/r.height};}
let ini=null, longo=null, arrastando=false, ultimoY=null;
c.addEventListener('touchstart',e=>{e.preventDefault();
  if(e.touches.length==2){clearTimeout(longo);ini=null;ultimoY=(e.touches[0].clientY+e.touches[1].clientY)/2;return;}
  const p=pos(e.touches[0]);ini={...p,t:Date.now()};arrastando=false;manda([{t:'ponteiro',x:p.x,y:p.y,b:0}]);
  longo=setTimeout(()=>{if(ini){manda([{t:'ponteiro',x:ini.x,y:ini.y,b:4},{t:'ponteiro',x:ini.x,y:ini.y,b:0}]);ini=null;}},600);
},{passive:false});
c.addEventListener('touchmove',e=>{e.preventDefault();
  if(e.touches.length==2&&ultimoY!==null){const y=(e.touches[0].clientY+e.touches[1].clientY)/2,d=y-ultimoY;
    if(Math.abs(d)>25){const b=d<0?16:8,p=pos(e.touches[0]);manda([{t:'ponteiro',x:p.x,y:p.y,b},{t:'ponteiro',x:p.x,y:p.y,b:0}]);ultimoY=y;}return;}
  if(!ini)return;const p=pos(e.touches[0]);
  if(!arrastando&&Math.hypot(p.x-ini.x,p.y-ini.y)>8){arrastando=true;clearTimeout(longo);manda([{t:'ponteiro',x:ini.x,y:ini.y,b:1}]);}
  if(arrastando)manda([{t:'ponteiro',x:p.x,y:p.y,b:1}]);
},{passive:false});
c.addEventListener('touchend',e=>{e.preventDefault();clearTimeout(longo);
  if(e.touches.length==0)ultimoY=null;if(!ini)return;
  const p=arrastando?pos(e.changedTouches[0]):ini;
  manda(arrastando?[{t:'ponteiro',x:p.x,y:p.y,b:0}]:[{t:'ponteiro',x:p.x,y:p.y,b:1},{t:'ponteiro',x:p.x,y:p.y,b:0}]);
  ini=null;arrastando=false;
},{passive:false});
// mouse de verdade (PC ou mouse no celular)
let bm=0;const bit=b=>[1,2,4][b]||0;
c.addEventListener('mousemove',e=>{const p=pos(e);manda([{t:'ponteiro',x:p.x,y:p.y,b:bm}]);});
c.addEventListener('mousedown',e=>{bm|=bit(e.button);const p=pos(e);manda([{t:'ponteiro',x:p.x,y:p.y,b:bm}]);});
c.addEventListener('mouseup',e=>{bm&=~bit(e.button);const p=pos(e);manda([{t:'ponteiro',x:p.x,y:p.y,b:bm}]);});
c.addEventListener('contextmenu',e=>e.preventDefault());
c.addEventListener('wheel',e=>{e.preventDefault();const p=pos(e),b=e.deltaY<0?8:16;manda([{t:'ponteiro',x:p.x,y:p.y,b},{t:'ponteiro',x:p.x,y:p.y,b:0}]);},{passive:false});
// ---- teclado do Android ----
function comMods(evs){const ativos=Object.keys(mods).filter(k=>mods[k]);
  const out=[...ativos.map(k=>({t:'tecla',k,d:1})),...evs,...ativos.reverse().map(k=>({t:'tecla',k,d:0}))];
  ativos.forEach(k=>{mods[k]=false;document.querySelector(`[data-m="${k}"]`).classList.remove('on');});return out;}
document.getElementById('kb').onclick=()=>{ent.focus();};
ent.addEventListener('input',e=>{
  if(e.inputType==='deleteContentBackward')manda(comMods([{t:'tecla',k:'Backspace'}]));
  else if(e.inputType==='insertLineBreak')manda(comMods([{t:'tecla',k:'Enter'}]));
  else if(e.data){const evs=[...e.data].map(ch=>({t:'tecla',k:ch}));manda(comMods(evs));}
  ent.value='';
});
ent.addEventListener('keydown',e=>{ // teclas especiais (o Gboard manda 'Unidentified' para letras)
  if(['Enter','Backspace','Tab','Escape','ArrowLeft','ArrowRight','ArrowUp','ArrowDown','Delete','Home','End','PageUp','PageDown'].includes(e.key)
     || /^F\d+$/.test(e.key)){e.preventDefault();manda(comMods([{t:'tecla',k:e.key}]));}
});
document.addEventListener('keydown',e=>{ // teclado físico (Bluetooth/OTG ou PC)
  if(document.activeElement===ent)return;e.preventDefault();manda([{t:'tecla',k:e.key,d:1}]);});
document.addEventListener('keyup',e=>{if(document.activeElement===ent)return;e.preventDefault();manda([{t:'tecla',k:e.key,d:0}]);});
document.querySelectorAll('[data-m]').forEach(b=>b.onclick=()=>{const k=b.dataset.m;mods[k]=!mods[k];b.classList.toggle('on',mods[k]);ent.focus();});
document.querySelectorAll('[data-k]').forEach(b=>b.onclick=()=>{manda(comMods([{t:'tecla',k:b.dataset.k}]));});
document.querySelectorAll('[data-a]').forEach(b=>b.onclick=()=>manda([{t:'atalho',k:JSON.parse(b.dataset.a)}]));
// direcional na tela: toque = uma vez; segurando, repete como num teclado
document.querySelectorAll('[data-s]').forEach(b=>{
  let espera=null, repete=null;
  const parar=()=>{clearTimeout(espera);clearInterval(repete);espera=repete=null;};
  b.addEventListener('pointerdown',e=>{e.preventDefault();parar();
    manda(comMods([{t:'tecla',k:b.dataset.s}]));
    espera=setTimeout(()=>{repete=setInterval(()=>manda([{t:'tecla',k:b.dataset.s}]),120);},400);});
  ['pointerup','pointerleave','pointercancel'].forEach(ev=>b.addEventListener(ev,parar));
});
document.getElementById('mostrarSetas').onclick=e=>{
  const s=document.getElementById('setas');s.classList.toggle('oculto');e.target.classList.toggle('on',!s.classList.contains('oculto'));};
// Ctrl+8 e depois # (easter egg) · ONEMO = Ctrl+6+7+8+0+Alt, tudo junto
document.getElementById('ctrl8').onclick=()=>manda([{t:'atalho',k:['Control','8'],segurar:0.15},{t:'tecla',k:'#'}]);
document.getElementById('onemo').onclick=()=>manda([{t:'atalho',k:['Control','6','7','8','0','Alt'],segurar:0.8}]);
// ---- tela de carregamento (APK): no lugar do logo do firmware, até a área de trabalho aparecer ----
const carga=document.getElementById('carga'), progresso=document.getElementById('progresso'),
  etapa=document.getElementById('etapa'), cmd=document.getElementById('cmd'), erroTopo=document.getElementById('erroTopo');
let cargaFim=false, errosVistos=0, loginEm=0, cargaPct=3, etapaTxt='', etapaDesde=Date.now(), cargaGeracao=null;
const ESC=/\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)?|\x1b\[[0-9;?=!]*[A-Za-z]|\x1b[%()][@-~A-Za-z0-9]|\x1b./g;
const ERRO=/\[ !! \]|\bERROR\b|Kernel panic|\bOops\b|\bfailed\b|\bFAILED\b|\bfalhou\b/;
// avisos que aparecem em todo boot e não são problema (disco ainda vazio, firmware x86 na ISO, login)
const IGNORAR=/^\S+@\S+:.*[$#] |^\[GENTOO\]|BdsDxe: failed to load|can't be loaded on AARCH64|Image at [0-9A-Fa-f]+ start failed|Call to flock failed/;
// barulho do firmware que não ajuda ninguém: fica fora do CMD
const RUIDO=/Tpm2|Tcg2|Image type X64|BdsDxe: failed|Image at [0-9A-Fa-f]+ start failed|^\[!p\]|\[6n|^Error: Image at|^\s*\)\s*$|^(Starting|Mounting|Stopping|Unmounting|Activating|Expecting) |^\/init: line|can't create \/root\/etc|^[!\]]?p?104|^\s*$/;
// nomes amigáveis dos serviços do Linux mod (o systemd corta a descrição com "…")
const NOMES={'gsd-dados':'Disco de dados (/home e /GENTOO)','gsd-placa':'Placa de vídeo','gsd-tela':'Tela para o app (/opt)',
  'gsd-vigia':'Vigia da tela','gsd-programas':'Programas instalados','NetworkManager':'Internet','lightdm':'Tela de entrada (lightdm)',
  'dbus':'Comunicação do sistema','systemd-logind':'Login de usuários','systemd-journald':'Registro do sistema',
  'systemd-udevd':'Dispositivos','basic':'Sistema básico','graphical':'Interface gráfica','multi-user':'Sistema completo',
  'local-fs':'Discos','network':'Rede','network-online':'Internet conectada','sysinit':'Início do sistema',
  'swap':'Memória extra (swap)','timers':'Tarefas agendadas','sockets':'Comunicação','getty':'Terminais',
  'serial-getty@ttyAMA0':'Terminal da serial (o app entra por ele)','serial-getty@ttyS0':'Terminal da serial (o app entra por ele)',
  'live-config':'Configuração do Linux mod','keyboard-setup':'Teclado','console-setup':'Console',
  'systemd-timesyncd':'Relógio','cron':'Agendador','polkit':'Permissões','udisks2':'Pendrives e discos',
  'wpa_supplicant':'Wi-Fi','ModemManager':'Modem','user@1000':'Sessão do usuário'};
function amigavel(t){ // "[  OK  ] Started gsd-placa.service - GSD: placa…" -> "Placa de vídeo"
  let x=t.replace(/^\[\s*(?:OK|FAILED|DEPEND)\s*\]\s*/,'').replace(/^(?:Started|Finished|Reached target|Mounted|Created slice|Listening on|Set up automount|Failed to start|Activated swap|Found device|Stopped|Closed)\s+/,'').replace(/\.$/,'');
  const SUF=/\.(?:service|target|mount|socket|timer|path|slice|swap|device|automount)$/;
  let unidade, desc;
  if(/…/.test(x)){ // o systemd cortou no meio: começo = unidade, fim = descrição
    const partes=x.split('…'); unidade=partes[0].split(/\s+/)[0]; desc=partes[partes.length-1].trim();
    unidade=/^[\w@.\\-]+\.[a-z]*$/.test(unidade)?unidade.replace(/\.[a-z]*$/,''):'';
    // a descrição também pode vir cortada no começo ("lush Journal…"): tira a palavra pela metade
    if(!/^[A-Z]/.test(desc)) desc=desc.replace(/^\S*\s+(?:-\s+)?/,'');
    if(!/^[A-Z]/.test(desc)) desc='';
  } else {
    const m=x.match(/^(\S+)\s+-\s+(.*)$/);
    if(m&&SUF.test(m[1])){unidade=m[1];desc=m[2];} else desc=x;
  }
  unidade=(unidade||'').replace(SUF,'');
  if(NOMES[unidade]) return NOMES[unidade];
  desc=(desc||'').replace(/^GSD:\s*/,'');
  return desc||unidade||x;
}
function lerBoot(log){
  const linhas=log.replace(ESC,'').split(/\r?\n|\r/).map(l=>l.replace(/\s+$/,'')).filter(l=>l.trim());
  let pct=3, txt='Ligando o firmware da máquina…', passos=0, ultimo='', erros=[], systemd=false, fase=0, gentoo=false;
  const cmdLinhas=[];
  for(const l of linhas){
    const t=l.trim();
    if(/BdsDxe: (loading|starting)/.test(t)){pct=Math.max(pct,10);fase=Math.max(fase,1);txt='Carregando o GRUB e o Linux…';}
    else if(/OpenRC .* is starting up/.test(t)){pct=Math.max(pct,30);fase=Math.max(fase,2);gentoo=true;txt='Iniciando o Gentoo…';}
    else if(/^\* .*\.\.\.$/.test(t)&&!/WARNING/.test(t)){passos++;ultimo=t.replace(/^\* /,'').replace(/\s*\.\.\.$/,'');txt=ultimo+'…';}
    else if(/Welcome to .*(Debian|Linux)|systemd\[1\]: .*(Debian|running in system mode)/.test(t)){pct=Math.max(pct,30);fase=Math.max(fase,2);txt='Iniciando o Linux mod…';systemd=true;}
    else if(/^\[\s*OK\s*\] (Started|Finished|Reached target|Mounted) /.test(t)){ // systemd (Linux mod)
      passos++;ultimo=amigavel(t);txt='Ligando: '+ultimo;
      if(/graphical\.target|lightdm/.test(t))fase=Math.max(fase,3);}
    else if(/login:/.test(t)){pct=Math.max(pct,92);fase=3;txt='Abrindo a área de trabalho…';}
    else if(/UEFI Interactive Shell/.test(t)){ // o firmware não achou nada para ligar
      txt='O firmware não achou a ISO nem o Gentoo no disco';
      erros.push('o firmware não achou a ISO nem o Gentoo no disco (abriu o UEFI Shell). Desligue a máquina, '
        +'espere o download da gsd-arm64.iso terminar no app e ligue de novo');
    }
    if(ERRO.test(t)&&!IGNORAR.test(t)){ // "[ !! ]" sozinho = o passo anterior falhou
      const resto=/^\[FAILED\]/.test(t)?'não ligou: '+amigavel(t):t.replace(/\[ !! \]/,'').replace(/^\*\s*/,'').trim();
      erros.push(ultimo&&!/^\* |^\[FAILED\]/.test(t)?ultimo+(resto?' — '+resto:''):resto);
    }
    // o CMD mostra o que interessa: ✓ o que ligou, ✗ o que falhou, e as outras linhas sem o barulho
    if(RUIDO.test(t)||IGNORAR.test(t)&&!/BdsDxe: (loading|starting)/.test(t)) continue;
    if(/^\[\s*OK\s*\]/.test(t)){const a=amigavel(t);if(cmdLinhas[cmdLinhas.length-1]!=='✓ '+a)cmdLinhas.push('✓ '+a);}
    else if(/^\[FAILED\]/.test(t)) cmdLinhas.push('✗ '+amigavel(t));
    else if(/BdsDxe: starting/.test(t)) cmdLinhas.push('› '+(/CD-ROM/.test(t)?'ligando pela ISO':'ligando pelo disco'));
    else if(!/BdsDxe: loading/.test(t)) cmdLinhas.push(t);
  }
  // quantas etapas o boot tem (aprende no 1º boot): o systemd do Linux mod mostra ~70, o OpenRC ~20
  const chave=systemd?'gsd_passos_sd':'gsd_passos', padrao=systemd?70:20;
  let esperado=padrao; try{esperado=+localStorage.getItem(chave)||padrao;}catch(e){}
  if(pct>=30&&pct<92) pct=Math.max(pct,30+Math.round(60*Math.min(1,passos/esperado)));
  return {pct,txt,passos,erros,chave,fase,gentoo,cauda:cmdLinhas.slice(-8).join('\n'),login:linhas.some(l=>/login:/.test(l))};
}
const cargaNome=document.getElementById('cargaNome'), cargaSub=document.getElementById('cargaSub'),
  cargaPctTxt=document.getElementById('cargaPctTxt'), cargaTempo=document.getElementById('cargaTempo'),
  dica=document.getElementById('dica'), fases=[...document.querySelectorAll('#fases li')];
let cargaInicio=Date.now();
cmd.onclick=()=>cmd.classList.toggle('fechado');
function mostrarFase(f){fases.forEach((li,i)=>{li.className=i<f?'feita':i===f?'agora':'';li.firstChild.textContent=i<f?'✓':'';});}
function tempo(ms){const s=Math.floor(ms/1000);return s<60?s+' s':Math.floor(s/60)+' min '+String(s%60).padStart(2,'0')+' s';}
const DICAS=['Na primeira vez no celular pode levar alguns minutos.','O próximo boot é mais rápido: o app guarda a máquina ligada.',
  'No Linux mod, o botão "Gentoo sob demanda" baixa o Gentoo sem mexer no boot.','O CMD usa o Gentoo quando ele estiver em /GENTOO.',
  'Toque no CMD para esconder ou mostrar.'];
function fecharCarga(){cargaFim=true;carga.classList.remove('ativo');}
document.getElementById('verTela').onclick=fecharCarga;
function novoBoot(){ // a máquina reiniciou: a tela de carregamento começa de novo
  cargaFim=false;errosVistos=0;loginEm=0;cargaPct=3;etapaTxt='';etapaDesde=Date.now();cargaInicio=Date.now();mostrarFase(0);
  progresso.style.width='3%';erroTopo.classList.remove('ativo');
}
let cargaLeve=0;
async function vigiarBoot(){
  if(cargaFim&&(++cargaLeve%5))return; // já ligou: só confere de vez em quando se reiniciou
  let b; try{b=await (await fetch(cargaFim?'/boot?leve=1':'/boot',{cache:'no-store'})).json();}catch(e){return;}
  if(!b.ativo){fecharCarga();return;}
  if(cargaGeracao!==null&&b.geracao!==undefined&&b.geracao!==cargaGeracao){
    novoBoot();
    if(b.aviso){ // "Reiniciando: a tela ficou preta…" em vermelho lá em cima, piscando
      erroTopo.textContent=b.aviso;erroTopo.classList.add('ativo');
      carga.classList.add('ativo');carga.classList.remove('pisca');void carga.offsetWidth;carga.classList.add('pisca');
    }
  }
  cargaGeracao=b.geracao;
  if(cargaFim)return;
  carga.classList.add('ativo');
  const r=lerBoot(b.log||'');
  if(r.login&&!loginEm)loginEm=Date.now();
  let txt=r.txt, pct=r.pct;
  if(b.aviso&&/Continuando/.test(b.aviso)){txt=b.aviso;pct=Math.max(pct,80);}
  if(b.aviso&&/Escolhendo o usuário/.test(b.aviso)&&r.login)txt=b.aviso;
  if(b.pronto||(loginEm&&Date.now()-loginEm>300000)){
    pct=100;txt='Pronto!';
    try{if(r.passos>5)localStorage.setItem(r.chave,r.passos);}catch(e){}
    progresso.style.width='100%';etapa.textContent=txt;cargaPctTxt.textContent='100%';mostrarFase(4);
    setTimeout(fecharCarga,900);cargaFim=true;return;
  }
  if(txt!==etapaTxt){etapaTxt=txt;etapaDesde=Date.now();}
  if(pct<30) pct=Math.min(29,pct+Math.floor((Date.now()-etapaDesde)/20000)); // Linux calado: a linha anda devagar
  cargaPct=Math.max(cargaPct,pct); progresso.style.width=cargaPct+'%'; etapa.textContent=txt;
  cargaPctTxt.textContent=cargaPct+'%'; cargaTempo.textContent=tempo(Date.now()-cargaInicio); mostrarFase(r.fase);
  // o Gentoo instalado no disco (OpenRC) usa o nome dele; a ISO liga o Linux mod
  cargaNome.textContent=r.gentoo?'Gentoo':'Linux mod'; cargaSub.textContent=r.gentoo?'instalado no disco':'Gentoo Sob Demanda';
  dica.textContent=DICAS[Math.floor((Date.now()-cargaInicio)/8000)%DICAS.length];
  cmd.textContent=r.cauda||'(esperando o firmware…)';
  if(r.erros.length>errosVistos){ // deu erro: pisca em vermelho, avisa lá em cima e continua
    errosVistos=r.erros.length;
    erroTopo.textContent='Ops, deu um erro em: '+r.erros[r.erros.length-1].slice(0,220)
      +(r.erros.length>1?' ('+r.erros.length+' erros)':'')+' — continuando…';
    erroTopo.classList.add('ativo');
    carga.classList.remove('pisca');void carga.offsetWidth;carga.classList.add('pisca');
  }
}
setInterval(vigiarBoot,1000); vigiarBoot();
</script></body></html>
"""


class Vigia:
    """Vigia a versão NORMAL (o /opt/gsd dentro do Gentoo). Se ela parar de responder, troca na
    hora para a de RECUPERAÇÃO (print do QEMU) e explica o que aconteceu; quando volta, volta."""

    FALHAS_PARA_TROCAR = 3

    def __init__(self, opt_porta):
        self.opt_porta = opt_porta
        self.ok = False
        self.ja_respondeu = False
        self.placa = None
        self.falhas = 0
        self.modo = "iniciando"     # iniciando | normal | recuperacao
        self.aviso, self.aviso_id = "", 0

    def checar(self):
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{self.opt_porta}/estado", timeout=1.5) as r:
                e = json.load(r)
            ok = bool(e.get("vivo")) and e.get("largura", 0) > 0
            self.placa = e.get("placa", self.placa)
        except (OSError, ValueError):
            ok = False
        self.registrar(ok)

    def registrar(self, ok):
        if ok:
            self.falhas = 0
            if self.modo == "recuperacao":
                self.avisar("O /opt voltou a responder: de volta para a versão normal. "
                            "Os apps pausados foram retomados.")
            self.ok, self.ja_respondeu, self.modo = True, True, "normal"
            return
        self.falhas += 1
        if self.modo == "normal" and self.falhas >= self.FALHAS_PARA_TROCAR:
            self.ok, self.modo = False, "recuperacao"
            parte = " nem a placa de vídeo falsa" if self.placa == "falsa" else ""
            self.avisar(f"O /opt não está mais respondendo{parte}, então foi mudado para a versão de "
                        "recuperação. Os apps continuam; os que estavam pesando no processador foram pausados.")

    def avisar(self, texto):
        self.aviso, self.aviso_id = texto, self.aviso_id + 1

    def rodar(self):
        while True:
            self.checar()
            time.sleep(1)

    def estado(self):
        # a página usa o /opt (fonte "g") só na versão normal
        return {"modo": self.modo, "fonte": "g" if self.modo == "normal" else "",
                "placa": self.placa, "aviso": self.aviso, "aviso_id": self.aviso_id}


def servidor(tela, porta, host="127.0.0.1", vigia=None):
    mouse = {"n": 0}
    class Pedido(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *a):  # silêncio
            pass

        def responder(self, codigo, tipo, corpo, extra=None):
            self.send_response(codigo)
            self.send_header("Content-Type", tipo)
            self.send_header("Content-Length", str(len(corpo)))
            self.send_header("Cache-Control", "no-store")
            for k, v in (extra or {}).items():
                self.send_header(k, v)
            self.end_headers()
            self.wfile.write(corpo)

        def websocket(self):
            chave = self.headers.get("Sec-WebSocket-Key")
            if not chave or "websocket" not in self.headers.get("Upgrade", "").lower():
                self.responder(400, "text/plain", b"precisa de WebSocket")
                return
            self.send_response(101)
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", ws_aceitar(chave))
            self.end_headers()
            self.wfile.flush()
            self.close_connection = True
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            c = ClienteWS(tela, self.connection)
            with tela.cond:
                tela.clientes.add(c)
            envio = threading.Thread(target=c.empurrar, daemon=True)
            envio.start()
            try:
                while not c.fechado:  # o que chega: toque/teclado (JSON) e controle
                    opcode, dados = ws_ler(self.rfile)
                    if opcode is None or opcode == 0x8:
                        break
                    if opcode == 0x9:
                        c.enviar(0xA, dados)
                    elif opcode == 0x1:
                        try:
                            for e in json.loads(dados):
                                tela.evento(e)
                        except (ValueError, KeyError, TypeError):
                            pass
            except OSError:
                pass
            finally:
                c.fechado = True
                with tela.cond:
                    tela.clientes.discard(c)
                    tela.cond.notify_all()

        def repassar(self):
            """/g/... vai para o /opt dentro do Gentoo (também WebSocket), pela rede da máquina."""
            try:
                alvo = socket.create_connection(("127.0.0.1", vigia.opt_porta), timeout=5)
            except OSError:
                self.responder(502, "text/plain", b"o /opt nao responde")
                return
            alvo.settimeout(None)
            upgrade = "websocket" in self.headers.get("Upgrade", "").lower()
            cab = [f"{self.command} {self.path[2:] or '/'} HTTP/1.1"]
            cab += [f"{k}: {v}" for k, v in self.headers.items() if k.lower() not in ("host", "connection")]
            cab += [f"Host: 127.0.0.1:{PORTA_OPT}", "Connection: " + ("Upgrade" if upgrade else "close"), "", ""]
            alvo.sendall("\r\n".join(cab).encode("latin-1"))
            n = int(self.headers.get("Content-Length", 0) or 0)
            if n:
                alvo.sendall(self.rfile.read(n))
            self.close_connection = True

            def de_volta():
                try:
                    while True:
                        d = alvo.recv(65536)
                        if not d:
                            break
                        self.wfile.write(d)
                        self.wfile.flush()
                except OSError:
                    pass
                finally:
                    try:
                        self.connection.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass

            volta = threading.Thread(target=de_volta, daemon=True)
            volta.start()
            if upgrade:
                try:
                    while True:
                        d = self.rfile.read1(65536)
                        if not d:
                            break
                        alvo.sendall(d)
                except OSError:
                    pass
            volta.join()
            alvo.close()

        def do_GET(self):
            caminho, _, consulta = self.path.partition("?")
            if vigia and caminho.startswith("/g/"):
                self.repassar()
            elif caminho == "/ws":
                self.websocket()
            elif caminho == "/":
                self.responder(200, "text/html; charset=utf-8", PAGINA.encode())
            elif caminho == "/frame":
                depois = int(dict(p.split("=", 1) for p in consulta.split("&") if "=" in p).get("depois", -1))
                if not tela.vivo:
                    self.responder(204, "text/plain", b"")
                    return
                q, dados = tela.esperar_quadro(depois)
                self.responder(200, "image/png", dados, {"X-Quadro": str(q)})
            elif caminho == "/boot":  # tela de carregamento: só no APK (aqui a serial não é guardada)
                self.responder(200, "application/json", b'{"ativo": false}')
            elif caminho == "/mouse":  # onde está o mouse: o celular (controle) conta, a TV desenha
                self.responder(200, "application/json", json.dumps(mouse).encode())
            elif caminho == "/estado":
                e = tela.estado()
                if vigia:
                    e.update(vigia.estado())
                self.responder(200, "application/json", json.dumps(e).encode())
            else:
                self.responder(404, "text/plain", b"nao encontrado")

        def do_POST(self):
            if vigia and self.path.startswith("/g/"):
                self.repassar()
                return
            if self.path == "/mouse":
                try:
                    m = json.loads(self.rfile.read(min(int(self.headers.get("Content-Length", 0)), 4096)))
                    mouse.update(x=int(m["x"]), y=int(m["y"]), n=mouse["n"] + 1)
                    self.responder(204, "text/plain", b"")
                except (ValueError, KeyError, TypeError) as erro:
                    self.responder(400, "text/plain", str(erro).encode())
                return
            if self.path != "/entrada":
                self.responder(404, "text/plain", b"nao encontrado")
                return
            try:
                eventos = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
                for e in eventos:
                    tela.evento(e)
                self.responder(204, "text/plain", b"")
            except (ValueError, KeyError, TypeError, OSError) as erro:
                self.responder(400, "text/plain", str(erro).encode())

    s = http.server.ThreadingHTTPServer((host, porta), Pedido)  # 127.0.0.1: só no próprio aparelho
    s.daemon_threads = True
    return s


def abrir_navegador(url):
    for cmd in ("termux-open-url", "xdg-open"):
        if shutil.which(cmd):
            subprocess.Popen([cmd, url], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            return
    try:
        webbrowser.open(url)
    except webbrowser.Error:
        pass


# ---------------------------------------------------------------- principal

def main(argv=None):
    ap = argparse.ArgumentParser(description="Liga a ISO do Gentoo Sob Demanda e mostra no navegador (toque + teclado).")
    ap.add_argument("--iso", help="caminho da ISO (padrão: procura gsd-<arch>.iso)")
    ap.add_argument("--baixar", action="store_true", help="baixa a ISO da release se não achar")
    ap.add_argument("--atualizar", metavar="PASTA",
                    help="mantém em PASTA a ISO mais nova da release (baixa de novo só se mudou)")
    ap.add_argument("--disco", default=os.path.expanduser("~/gsd/disco.qcow2"), help="disco virtual (criado se faltar)")
    ap.add_argument("--tamanho-disco", type=int, default=64, help="tamanho máximo do disco em GB (cresce sob demanda)")
    ap.add_argument("--mem", type=int, default=memoria_mb(), help="memória da máquina em MB")
    ap.add_argument("--cpus", type=int, default=nucleos(), help="núcleos da máquina")
    ap.add_argument("--porta", type=int, default=8090, help="porta da página (só 127.0.0.1)")
    ap.add_argument("--teclado", default="br", choices=["br", "us"],
                    help="layout do teclado da máquina (o Gentoo do GSD usa br/ABNT2)")
    ap.add_argument("--gravar", metavar="PASTA", help="salva cada frame como PNG nesta pasta")
    ap.add_argument("--sem-iso", action="store_true", help="liga só pelo disco (Gentoo já instalado)")
    ap.add_argument("--nao-abrir", action="store_true", help="não abre o navegador sozinho")
    ap.add_argument("--convidado", action="store_true",
                    help="modo /opt/gsd: roda DENTRO do Gentoo, tira print do X (placa real ou falsa)")
    ap.add_argument("--display", default=":0", help="(--convidado) tela do X")
    ap.add_argument("--host", default="127.0.0.1",
                    help="(--convidado) endereço da página; 0.0.0.0 só dentro do QEMU (o gsd-tela decide)")
    a = ap.parse_args(argv)
    if a.convidado:
        return modo_convidado(a)

    arch = arquitetura()
    qemu = "qemu-system-aarch64" if arch == "arm64" else "qemu-system-x86_64"
    for prog in (qemu, "qemu-img"):
        if not shutil.which(prog):
            pacote = "qemu-system-aarch64-headless qemu-utils" if arch == "arm64" else "qemu-system-x86 qemu-utils"
            raise SystemExit(f"falta o {prog}. No Termux: pkg install {pacote}")

    iso = None
    if not a.sem_iso:
        iso = atualizar_iso(arch, a.atualizar) if a.atualizar else achar_iso(arch, a.iso)
        if not iso and a.baixar:
            iso = baixar_iso(arch, os.getcwd())
        if not iso and not os.path.exists(a.disco):
            raise SystemExit(f"não achei a gsd-{arch}.iso. Use --iso CAMINHO ou --baixar")

    os.makedirs(os.path.dirname(os.path.abspath(a.disco)), exist_ok=True)
    livre = shutil.disk_usage(os.path.dirname(os.path.abspath(a.disco))).free
    if livre < 2 * 1024 * MB:
        sem_espaco(f"(o disco virtual precisa de pelo menos 2.0 GB livres, livre {humano(livre)})")
    if not os.path.exists(a.disco):
        subprocess.run(["qemu-img", "create", "-f", "qcow2", a.disco, f"{a.tamanho_disco}G"],
                       check=True, stdout=subprocess.DEVNULL)

    qmp_porta, opt_porta = porta_livre(), porta_livre()
    kvm = tem_kvm()
    cmd = comando_qemu(arch, iso, a.disco, a.mem, a.cpus, qmp_porta, opt_porta,
                       firmware=achar_firmware_arm64() if arch == "arm64" else None, kvm=kvm)
    log = open(os.path.join(os.path.dirname(os.path.abspath(a.disco)), "qemu.log"), "w")
    print(f"ligando {qemu}: {a.mem} MB, {a.cpus} núcleo(s), {'KVM' if kvm else 'emulado (TCG)'}"
          f"{', ISO ' + iso if iso else ''}")
    maquina = subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT)

    tela = TelaQmp("127.0.0.1", qmp_porta, gravar=a.gravar, layout=a.teclado)
    try:
        tela.conectar()
    except (OSError, ConnectionError) as e:
        maquina.terminate()
        log.close()
        fim = open(log.name).read()[-800:]
        raise SystemExit(f"o QEMU não abriu a tela ({e}).\n{fim}")
    threading.Thread(target=tela.rodar, daemon=True).start()
    vigia = Vigia(opt_porta)
    threading.Thread(target=vigia.rodar, daemon=True).start()

    web = servidor(tela, a.porta, vigia=vigia)
    threading.Thread(target=web.serve_forever, daemon=True).start()
    url = f"http://127.0.0.1:{a.porta}/"
    print(f"tela em {url}  (Ctrl+C desliga a máquina)")
    if not a.nao_abrir:
        abrir_navegador(url)

    def desligar(*_):
        print("\ndesligando...")
        maquina.terminate()

    signal.signal(signal.SIGINT, desligar)
    signal.signal(signal.SIGTERM, desligar)
    codigo = maquina.wait()
    web.shutdown()
    log.close()
    print(f"máquina desligada (código {codigo}), {tela.quadro} frames.")
    return codigo


def modo_convidado(a):
    """/opt/gsd dentro do Gentoo: serve a tela do X na porta 8090 (o QEMU repassa para fora)."""
    try:
        placa = open("/run/gsd/placa").read().strip() or "real"
    except OSError:
        placa = "real"
    tela = TelaX(a.display, gravar=a.gravar, placa=placa)
    threading.Thread(target=tela.rodar, daemon=True).start()
    web = servidor(tela, a.porta, host=a.host)
    print(f"/opt/gsd: tela {a.display} (placa {placa}) na porta {a.porta}", flush=True)
    try:
        web.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
