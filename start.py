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
import threading
import time
import urllib.request
import webbrowser
import zlib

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


def comando_qemu(arch, iso, disco, mem, cpus, display, firmware=None, keymap=None, kvm=False):
    """Linha de comando do QEMU (testável)."""
    if arch == "arm64":
        c = ["qemu-system-aarch64", "-M", "virt", "-cpu", "host" if kvm else "max",
             "-accel", "kvm" if kvm else "tcg,thread=multi,tb-size=256", "-bios", firmware,
             "-device", "virtio-gpu-pci", "-device", "qemu-xhci", "-device", "usb-kbd"]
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
    c += ["-netdev", "user,id=rede", "-device", "virtio-net-pci,netdev=rede",
          "-vnc", f"127.0.0.1:{display}", "-monitor", "none", "-serial", "none"]
    if keymap:
        c += ["-k", keymap]
    return c


def display_livre():
    for d in range(10, 60):
        with socket.socket() as s:
            if s.connect_ex(("127.0.0.1", 5900 + d)) != 0:
                return d
    raise SystemExit("nenhuma porta VNC livre")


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


# ---------------------------------------------------------------- tela (cliente VNC/RFB)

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


class Tela:
    """Cliente VNC: guarda o framebuffer, conta os frames e manda toque/teclado."""

    def __init__(self, host, porta, gravar=None, layout="br"):
        self.host, self.porta, self.gravar = host, porta, gravar
        self.mapa = mapa_layout(layout)
        self.ext = False  # o QEMU aceitou teclas físicas (Extended Key Event)?
        self.largura = self.altura = 0
        self.fb = bytearray()
        self.quadro = 0
        self.cond = threading.Condition()
        self.png_cache = (-1, b"")
        self.envio = threading.Lock()
        self.sock = None
        self.vivo = False
        self.clientes = set()          # telas conectadas por WebSocket (cada uma com o seu "dano")
        self.foco = (0, 0)             # último toque/mouse: essa região vai primeiro
        self.fila_teclas = queue.Queue()  # bytes (evento) ou float (pausa, para atalhos)
        if gravar:
            os.makedirs(gravar, exist_ok=True)

    # --- conexão ---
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
        self.sock.settimeout(None)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        versao = self._ler(12)
        if not versao.startswith(b"RFB "):
            raise ConnectionError(f"não é um servidor VNC: {versao!r}")
        self.sock.sendall(b"RFB 003.008\n")
        n = self._ler(1)[0]
        if n == 0:
            raise ConnectionError(self._ler(struct.unpack(">I", self._ler(4))[0]).decode())
        tipos = self._ler(n)
        if 1 not in tipos:
            raise ConnectionError("o VNC pede senha (o start.py liga o QEMU sem senha, só em 127.0.0.1)")
        self.sock.sendall(b"\x01")
        if struct.unpack(">I", self._ler(4))[0] != 0:
            raise ConnectionError("VNC recusou a conexão")
        self.sock.sendall(b"\x01")  # ClientInit: compartilhado
        w, h = struct.unpack(">HH", self._ler(4))
        self._ler(16)  # formato do servidor (vamos pedir o nosso)
        self._ler(struct.unpack(">I", self._ler(4))[0])  # nome
        self._redimensionar(w, h)
        # 32 bits, R no byte 0, G no 1, B no 2 (little-endian, deslocamentos 0/8/16)
        self.sock.sendall(struct.pack(">BxxxBBBBHHHBBBxxx", 0, 32, 24, 0, 1, 255, 255, 255, 0, 8, 16))
        # Raw, CopyRect, DesktopSize (a tela muda de tamanho quando o Gentoo liga o vídeo)
        # e QEMU Extended Key Event (-258: teclas físicas)
        self.sock.sendall(struct.pack(">BxHiiii", 2, 4, 0, 1, -223, -258))
        self.vivo = True
        threading.Thread(target=self._teclas, daemon=True).start()
        self.pedir(incremental=False)

    def _ler(self, n):
        buf = bytearray()
        while len(buf) < n:
            parte = self.sock.recv(n - len(buf))
            if not parte:
                raise ConnectionError("a máquina fechou a tela")
            buf += parte
        return bytes(buf)

    def _redimensionar(self, w, h):
        with self.cond:
            self.largura, self.altura = w, h
            self.fb = bytearray(w * h * 4)
            for c in self.clientes:
                c.tudo = True

    def pedir(self, incremental=True):
        with self.envio:
            self.sock.sendall(struct.pack(">BBHHHH", 3, int(incremental), 0, 0, self.largura, self.altura))

    # --- recebendo frames ---
    def rodar(self):
        try:
            while True:
                tipo = self._ler(1)[0]
                if tipo == 0:
                    self._atualizacao()
                    self.pedir()
                elif tipo == 1:  # SetColourMapEntries (não usado em true color)
                    _, _, n = struct.unpack(">BHH", self._ler(5))
                    self._ler(n * 6)
                elif tipo == 2:  # Bell
                    pass
                elif tipo == 3:  # ServerCutText
                    self._ler(3)
                    self._ler(struct.unpack(">I", self._ler(4))[0])
                else:
                    raise ConnectionError(f"mensagem VNC desconhecida: {tipo}")
        except (ConnectionError, OSError):
            self.vivo = False
            with self.cond:
                self.cond.notify_all()

    def _atualizacao(self):
        _, n = struct.unpack(">BH", self._ler(3))
        mudou = []  # retângulos que mudaram nesta atualização
        for _ in range(n):
            x, y, w, h, enc = struct.unpack(">HHHHi", self._ler(12))
            if enc in (0, 1) and w and h:
                mudou.append((x, y, w, h))
            if enc == 0:  # Raw
                dados = self._ler(w * h * 4)
                with self.cond:
                    W = self.largura
                    for r in range(h):
                        i = ((y + r) * W + x) * 4
                        self.fb[i:i + w * 4] = dados[r * w * 4:(r + 1) * w * 4]
            elif enc == 1:  # CopyRect
                sx, sy = struct.unpack(">HH", self._ler(4))
                with self.cond:
                    W = self.largura
                    linhas = [bytes(self.fb[((sy + r) * W + sx) * 4:((sy + r) * W + sx + w) * 4]) for r in range(h)]
                    for r, l in enumerate(linhas):
                        i = ((y + r) * W + x) * 4
                        self.fb[i:i + w * 4] = l
            elif enc == -223:  # DesktopSize
                self._redimensionar(w, h)
            elif enc == -258:  # o QEMU confirmou as teclas físicas
                self.ext = True
            else:
                raise ConnectionError(f"codificação VNC inesperada: {enc}")
        with self.cond:
            self.quadro += 1
            for c in self.clientes:
                c.dano.extend(mudou)
            self.cond.notify_all()
        if self.gravar:
            q, dados = self.frame_png()
            with open(os.path.join(self.gravar, f"quadro_{q:07d}.png"), "wb") as f:
                f.write(dados)

    def recorte(self, x, y, w, h):
        """Pixels (R,G,B,X) de uma região do framebuffer (chamar com self.cond)."""
        W = self.largura
        return b"".join(bytes(self.fb[((y + r) * W + x) * 4:((y + r) * W + x + w) * 4]) for r in range(h))

    def frame_png(self):
        with self.cond:
            if self.png_cache[0] != self.quadro:
                self.png_cache = (self.quadro, png(self.largura, self.altura, self.fb))
            return self.png_cache

    def esperar_quadro(self, depois, segundos=10.0):
        with self.cond:
            self.cond.wait_for(lambda: self.quadro > depois or not self.vivo, timeout=segundos)
        return self.frame_png()

    # --- toque e teclado ---
    def ponteiro(self, x, y, botoes):
        x = max(0, min(self.largura - 1, int(x)))
        y = max(0, min(self.altura - 1, int(y)))
        self.foco = (x, y)
        with self.envio:
            self.sock.sendall(struct.pack(">BBHH", 5, botoes, x, y))

    def _teclas(self):
        """Manda as teclas da fila no ritmo que a máquina aguenta."""
        try:
            while True:
                item = self.fila_teclas.get()
                if isinstance(item, float):
                    time.sleep(item)
                    continue
                with self.envio:
                    self.sock.sendall(item)
                time.sleep(INTERVALO_TECLA)
        except OSError:
            pass

    def tecla(self, sym, apertada):
        self.fila_teclas.put(struct.pack(">BBxxI", 4, int(apertada), sym))

    def fisica(self, code, apertada, sym=0):
        self.fila_teclas.put(struct.pack(">BBHII", 255, 0, int(apertada), sym, code))

    def nome(self, k, apertada):
        """Uma tecla pelo nome (Control, Enter, 'a'...), apertando ou soltando, sem Shift automático."""
        if self.ext and (k in XT or (len(k) == 1 and k.lower() in self.mapa)):
            code = XT.get(k) or self.mapa[k.lower()][-1][0]
            self.fisica(code, apertada, TECLAS.get(k) or (keysym(k) if len(k) == 1 else 0))
            return True
        sym = TECLAS.get(k) or (keysym(k) if len(k) == 1 else None)
        if sym is None:
            return False
        self.tecla(sym, apertada)
        return True

    def digitar(self, ch):
        """Um caractere completo: aperta Shift / tecla morta quando o layout pede."""
        if ch == "\n":
            ch = "Enter"
        if self.ext and (ch in XT or ch in self.mapa):
            passos = [(XT[ch], False)] if ch in XT else self.mapa[ch]
            sym = TECLAS.get(ch) or (keysym(ch) if len(ch) == 1 else 0)
            for code, shift in passos:
                if shift:
                    self.fisica(XT["Shift"], True, TECLAS["Shift"])
                self.fisica(code, True, sym)
                self.fisica(code, False, sym)
                if shift:
                    self.fisica(XT["Shift"], False, TECLAS["Shift"])
            return
        sym = TECLAS.get(ch) or (keysym(ch) if len(ch) == 1 else None)
        if sym is not None:
            self.tecla(sym, True)
            self.tecla(sym, False)

    def evento(self, e):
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
            # segura todas as teclas juntas e solta depois (ex.: ONEMO = Ctrl+6+7+8+0+Alt)
            for k in e["k"]:
                self.nome(k, True)
            self.fila_teclas.put(float(e.get("segurar", 0.4)))  # segura (na fila, depois de apertar)
            for k in reversed(e["k"]):
                self.nome(k, False)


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
 canvas{max-width:100%;max-height:100%;image-rendering:auto;background:#000}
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
</style></head><body>
<div id="tela"><canvas id="c" width="640" height="480"></canvas></div>
<div id="info">ligando...</div>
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
function manda(evs){
  if(ws&&ws.readyState===1){ws.send(JSON.stringify(evs));return;}
  fetch('/entrada',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(evs)});
}
function contar(q){ // um "quadro" = um lote de regiões (ou o tique de 1 s): nunca 0 fps
  quadro=q; n++;
  const dt=performance.now()-t0;
  if(dt>=1000){info.textContent=`${W}×${H} · ${Math.max(1,Math.round(n*1000/dt))} fps · quadro ${quadro}`;t0=performance.now();n=0;}
}
// ---- quadros empurrados pelo servidor (WebSocket): só as regiões que mudaram ----
function conectar(){
  ws=new WebSocket((location.protocol==='https:'?'wss://':'ws://')+location.host+'/ws');
  ws.binaryType='arraybuffer';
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
  ws.onclose=()=>{ws=null;falhasWs++;
    if(falhasWs>=3){info.textContent='sem WebSocket: modo pedindo quadro a quadro';frames();return;}
    info.textContent='reconectando...';setTimeout(conectar,1000);};
}
// ---- modo antigo (se o WebSocket não passar por algum proxy) ----
async function frames(){
  for(;;){
    try{
      const r=await fetch('/frame?depois='+quadro,{cache:'no-store'});
      if(r.status==204){info.textContent='máquina desligada';await new Promise(s=>setTimeout(s,1000));continue;}
      const q=+r.headers.get('X-Quadro');
      const img=await createImageBitmap(await r.blob());
      if(c.width!=img.width||c.height!=img.height){c.width=W=img.width;c.height=H=img.height;}
      g.drawImage(img,0,0); contar(q);
    }catch(e){info.textContent='reconectando...';await new Promise(s=>setTimeout(s,1000));}
  }
}
// ---- modos: normal (tela + controle), tv (só a tela) e controle (celular vira touchpad) ----
const modo=new URLSearchParams(location.search).get('modo')||'';
if(modo)document.body.classList.add(modo);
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
  async function tamanho(){try{const e=await (await fetch('/estado',{cache:'no-store'})).json();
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
</script></body></html>
"""


def servidor(tela, porta):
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

        def do_GET(self):
            caminho, _, consulta = self.path.partition("?")
            if caminho == "/ws":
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
            elif caminho == "/estado":
                corpo = json.dumps({"quadro": tela.quadro, "largura": tela.largura,
                                    "altura": tela.altura, "vivo": tela.vivo}).encode()
                self.responder(200, "application/json", corpo)
            else:
                self.responder(404, "text/plain", b"nao encontrado")

        def do_POST(self):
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

    s = http.server.ThreadingHTTPServer(("127.0.0.1", porta), Pedido)  # só no próprio aparelho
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
    a = ap.parse_args(argv)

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

    display = display_livre()
    kvm = tem_kvm()
    cmd = comando_qemu(arch, iso, a.disco, a.mem, a.cpus, display,
                       firmware=achar_firmware_arm64() if arch == "arm64" else None,
                       kvm=kvm)  # sem -k: com -k o QEMU ignora a tecla física e usa só o símbolo
    log = open(os.path.join(os.path.dirname(os.path.abspath(a.disco)), "qemu.log"), "w")
    print(f"ligando {qemu}: {a.mem} MB, {a.cpus} núcleo(s), {'KVM' if kvm else 'emulado (TCG)'}"
          f"{', ISO ' + iso if iso else ''}")
    maquina = subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT)

    tela = Tela("127.0.0.1", 5900 + display, gravar=a.gravar, layout=a.teclado)
    try:
        tela.conectar()
    except (OSError, ConnectionError) as e:
        maquina.terminate()
        log.close()
        fim = open(log.name).read()[-800:]
        raise SystemExit(f"o QEMU não abriu a tela ({e}).\n{fim}")
    threading.Thread(target=tela.rodar, daemon=True).start()

    web = servidor(tela, a.porta)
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


if __name__ == "__main__":
    sys.exit(main())
