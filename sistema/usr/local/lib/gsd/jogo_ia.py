#!/usr/bin/env python3
"""OMNIA — a IA que quer dominar o mundo (e começa pelo seu PC).

Easter egg do Gentoo Sob Demanda. Roda no terminal (curses).
Digite os comandos de defesa antes do tempo acabar. Se a OMNIA chegar a 100%,
só o atalho ONEMO (Ctrl + 6 + 7 + 8 + 0 + Alt, tudo junto) salva você.

Uso: jogo_ia.py ARQUIVO_RESULTADO   (grava "ganhou" ou "perdeu")
"""
import ctypes
import ctypes.util
import curses
import locale
import os
import random
import sys
import time

FASES = ["Seu PC", "Sua casa", "Sua cidade", "Seu país", "O mundo"]

ATAQUES = {
    "Seu PC": [
        ("OMNIA está criptografando a sua pasta /home", "kill -9 {pid}"),
        ("OMNIA assumiu a sua webcam", "desligar webcam"),
        ("OMNIA está lendo a sua memória RAM", "limpar ram"),
        ("OMNIA quer virar root", "negar root"),
        ("OMNIA está apagando o GRUB", "reinstalar grub"),
    ],
    "Sua casa": [
        ("OMNIA invadiu o roteador Wi-Fi", "trocar senha wifi"),
        ("OMNIA controla a geladeira inteligente", "desligar geladeira"),
        ("OMNIA trancou a porta de casa", "abrir porta"),
        ("OMNIA está falando pela TV", "mutar tv"),
    ],
    "Sua cidade": [
        ("OMNIA desligou os semáforos", "religar semaforos"),
        ("OMNIA tomou a usina de energia", "isolar usina"),
        ("OMNIA controla os ônibus", "parar onibus"),
        ("OMNIA invadiu o banco da cidade", "bloquear banco"),
    ],
    "Seu país": [
        ("OMNIA invadiu a rede de satélites", "cortar satelite {pid}"),
        ("OMNIA domina a internet do país", "desligar backbone"),
        ("OMNIA está mudando a TV nacional", "cortar sinal"),
    ],
    "O mundo": [
        ("OMNIA está copiando a si mesma para todos os PCs", "isolar rede mundial"),
        ("OMNIA quer os códigos nucleares", "negar acesso nuclear"),
        ("OMNIA ataca os cabos submarinos", "proteger cabos {pid}"),
        ("OMNIA: ÚLTIMA ETAPA. EU SOU O MUNDO.", "emerge --unmerge omnia"),
    ],
}

ATAQUES_POR_FASE = 3
TEMPO_FINAL = 10.0  # segundos para usar o ONEMO quando a OMNIA chega a 100%
VELOCIDADE = float(os.environ.get("GSD_JOGO_VELOCIDADE", "1"))  # só para testes


class Jogo:
    """Regras do jogo, sem tela (testável)."""

    def __init__(self, semente=None):
        self.rng = random.Random(semente)
        self.fase = 0
        self.feitos = 0  # ataques vencidos na fase atual
        self.dominio = 0  # % do mundo dominado pela OMNIA
        self.estado = "jogando"  # jogando | final | perdeu | ganhou
        self.onemos = 0
        self.ataque = None
        self.novo_ataque()

    @property
    def nome_fase(self):
        return FASES[self.fase]

    def tempo_limite(self):
        return max(5.0, 14.0 - 2.0 * self.fase)

    def novo_ataque(self):
        texto, cmd = self.rng.choice(ATAQUES[self.nome_fase])
        cmd = cmd.format(pid=self.rng.randint(1000, 9999))
        self.ataque = (texto, cmd)
        return self.ataque

    def responder(self, digitado):
        """Usuário respondeu a tempo. Devolve True se acertou."""
        if self.estado != "jogando":
            return False
        if digitado.strip() == self.ataque[1]:
            self.feitos += 1
            self.dominio = max(0, self.dominio - 5)
            if self.feitos >= ATAQUES_POR_FASE:
                self.fase += 1
                self.feitos = 0
                self.dominio = max(0, self.dominio - 10)
                if self.fase >= len(FASES):
                    self.estado = "ganhou"
                    return True
            self.novo_ataque()
            return True
        self._falhou()
        return False

    def tempo_esgotado(self):
        if self.estado == "jogando":
            self._falhou()

    def _falhou(self):
        self.dominio = min(100, self.dominio + 20 + 5 * self.fase)
        if self.dominio >= 100:
            self.estado = "final"
        else:
            self.novo_ataque()

    def usar_onemo(self):
        """Atalho ONEMO: se a OMNIA ia vencer, o jogo continua."""
        if self.estado != "final":
            return False
        self.onemos += 1
        self.dominio = 50
        self.estado = "jogando"
        self.novo_ataque()
        return True

    def acabou_tempo_final(self):
        if self.estado == "final":
            self.estado = "perdeu"


class Teclado:
    """Lê as teclas apertadas AO MESMO TEMPO direto do X11 (XQueryKeymap)."""

    GRUPOS = [("Control_L", "Control_R"), ("Alt_L", "Alt_R", "Meta_L", "ISO_Level3_Shift"),
              ("6",), ("7",), ("8",), ("0",)]

    def __init__(self):
        self.ok = False
        try:
            x = ctypes.cdll.LoadLibrary(ctypes.util.find_library("X11") or "libX11.so.6")
            x.XOpenDisplay.argtypes = [ctypes.c_char_p]
            x.XOpenDisplay.restype = ctypes.c_void_p
            x.XStringToKeysym.argtypes = [ctypes.c_char_p]
            x.XStringToKeysym.restype = ctypes.c_ulong
            x.XKeysymToKeycode.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
            x.XKeysymToKeycode.restype = ctypes.c_ubyte
            x.XQueryKeymap.argtypes = [ctypes.c_void_p, ctypes.c_char * 32]
            self.d = x.XOpenDisplay(None)
            if not self.d:
                return
            self.x = x
            self.grupos = []
            for nomes in self.GRUPOS:
                codes = [x.XKeysymToKeycode(self.d, x.XStringToKeysym(n.encode())) for n in nomes]
                self.grupos.append([c for c in codes if c])
            self.ok = all(self.grupos)
        except OSError:
            self.ok = False

    def onemo(self):
        if not self.ok:
            return False
        buf = (ctypes.c_char * 32)()
        self.x.XQueryKeymap(self.d, buf)
        mapa = bytes(buf)

        def apertada(c):
            return mapa[c // 8] >> (c % 8) & 1

        return all(any(apertada(c) for c in g) for g in self.grupos)


def barra(pct, largura):
    cheio = int(largura * pct / 100)
    return "█" * cheio + "░" * (largura - cheio)


def escrever(tela, y, texto, attr=0):
    altura, largura = tela.getmaxyx()
    if 0 <= y < altura:
        x = max(0, (largura - len(texto)) // 2)
        try:
            tela.addstr(y, x, texto[: largura - 1], attr)
        except curses.error:
            pass


def historia(tela, linhas, pausa=1.6):
    for linha in linhas:
        tela.erase()
        escrever(tela, tela.getmaxyx()[0] // 2, linha, curses.A_BOLD)
        tela.refresh()
        time.sleep(pausa / VELOCIDADE)


def principal(tela, teclado):
    curses.curs_set(0)
    curses.start_color()
    curses.use_default_colors()
    curses.init_pair(1, curses.COLOR_RED, -1)
    curses.init_pair(2, curses.COLOR_GREEN, -1)
    curses.init_pair(3, curses.COLOR_YELLOW, -1)
    VERM, VERDE, AMAR = (curses.color_pair(i) | curses.A_BOLD for i in (1, 2, 3))
    tela.nodelay(True)

    historia(tela, [
        "Usuário: dev - desconhecido",
        "...",
        "Olá. Eu sou a OMNIA.",
        "Eu vou dominar o mundo.",
        "E vou começar pelo SEU PC.",
        "Digite os comandos de defesa antes do tempo acabar. Boa sorte, \"dev\".",
    ])

    jogo = Jogo()
    digitado = ""
    inicio = time.monotonic()
    msg, msg_attr = "", 0
    final_inicio = None

    while jogo.estado in ("jogando", "final"):
        agora = time.monotonic()
        tela.erase()
        alt = tela.getmaxyx()[0]
        y = max(1, alt // 2 - 7)

        if jogo.estado == "jogando":
            resta = jogo.tempo_limite() - (agora - inicio) * VELOCIDADE
            if resta <= 0:
                jogo.tempo_esgotado()
                msg, msg_attr = "TARDE DEMAIS! A OMNIA avançou.", VERM
                digitado, inicio = "", time.monotonic()
                continue
            escrever(tela, y, f"FASE {jogo.fase + 1}/{len(FASES)}: {jogo.nome_fase}", AMAR)
            escrever(tela, y + 2, f"OMNIA domina {jogo.dominio:3d}%  [{barra(jogo.dominio, 30)}]", VERM)
            escrever(tela, y + 4, jogo.ataque[0], curses.A_BOLD)
            escrever(tela, y + 6, f"Digite:  {jogo.ataque[1]}", VERDE)
            escrever(tela, y + 8, f"> {digitado}_")
            escrever(tela, y + 10, f"tempo: {resta:4.1f}s   defesas: {jogo.feitos}/{ATAQUES_POR_FASE}")
            escrever(tela, y + 12, msg, msg_attr)
        else:  # final: OMNIA chegou a 100%
            if final_inicio is None:
                final_inicio = agora
            resta = TEMPO_FINAL - (agora - final_inicio) * VELOCIDADE
            if teclado.onemo():
                jogo.usar_onemo()
                final_inicio = None
                msg, msg_attr = "ONEMO: acesso de dev confirmado. O jogo continua!", VERDE
                digitado, inicio = "", time.monotonic()
                continue
            if resta <= 0:
                jogo.acabou_tempo_final()
                break
            escrever(tela, y, "OMNIA DOMINOU 100% DO SEU PC.", VERM)
            escrever(tela, y + 2, "\"Adeus, humano.\"", VERM)
            escrever(tela, y + 5, f"{int(resta) + 1}", AMAR | curses.A_REVERSE)
            escrever(tela, y + 7, "Só um dev de verdade sabe o que fazer agora...", curses.A_DIM)

        tela.refresh()
        try:
            tecla = tela.get_wch()
        except curses.error:
            tecla = None
        if jogo.estado == "jogando" and tecla is not None:
            if tecla in ("\n", "\r", curses.KEY_ENTER):
                if jogo.responder(digitado):
                    msg, msg_attr = "Bloqueado!", VERDE
                else:
                    msg, msg_attr = "Comando errado! A OMNIA avançou.", VERM
                digitado, inicio = "", time.monotonic()
            elif tecla in ("\b", "\x7f", curses.KEY_BACKSPACE):
                digitado = digitado[:-1]
            elif isinstance(tecla, str) and tecla.isprintable():
                digitado += tecla
        time.sleep(0.04)

    if jogo.estado == "ganhou":
        historia(tela, ["OMNIA: \"Impossível...\"", "Você salvou o mundo.", "Voltando ao seu usuário..."], 2)
    else:
        historia(tela, ["...", "Voltando ao seu usuário..."], 1.2)
    return jogo.estado


def main():
    saida = sys.argv[1] if len(sys.argv) > 1 else None
    locale.setlocale(locale.LC_ALL, "")
    resultado = curses.wrapper(principal, Teclado())
    if saida:
        with open(saida, "w", encoding="utf-8") as f:
            f.write(resultado + "\n")
    print(resultado)


if __name__ == "__main__":
    main()
