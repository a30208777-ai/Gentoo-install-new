"""Roda o jogo de verdade (curses num terminal falso + X virtual) e confere o fim."""
import ctypes
import ctypes.util
import os
import pty
import select
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

R = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
JOGO = os.path.join(R, "sistema", "usr", "local", "lib", "gsd", "jogo_ia.py")


def rodar(apertar_onemo, display):
    res = tempfile.mktemp()
    env = dict(os.environ, GSD_JOGO_VELOCIDADE="20", TERM="xterm", LANG="C.UTF-8",
               LINES="30", COLUMNS="100", DISPLAY=display)
    pid, fd = pty.fork()
    if pid == 0:
        os.execve(sys.executable, [sys.executable, JOGO, res], env)
    tela, onemo_feito, ini = b"", False, time.time()
    while time.time() - ini < 60:
        r, _, _ = select.select([fd], [], [], 0.1)
        if r:
            try:
                tela += os.read(fd, 65536)
            except OSError:
                break
        if apertar_onemo and not onemo_feito and "100% DO SEU PC".encode() in tela:
            apertar_onemo(True)
            time.sleep(0.4)
            apertar_onemo(False)
            onemo_feito = True
        if os.waitpid(pid, os.WNOHANG)[0]:
            break
    with open(res) as f:
        resultado = f.read().strip()
    os.unlink(res)
    return resultado, tela.decode("utf-8", "replace")


class TesteJogoNaTela(unittest.TestCase):
    def test_sem_onemo_perde(self):
        resultado, tela = rodar(None, ":0-inexistente")
        self.assertIn("OMNIA", tela)
        self.assertIn("100% DO SEU PC", tela)
        self.assertEqual(resultado, "perdeu")

    @unittest.skipUnless(shutil.which("Xvfb") and ctypes.util.find_library("Xtst"), "sem Xvfb")
    def test_com_onemo_continua(self):
        xvfb = subprocess.Popen(["Xvfb", ":78", "-nolisten", "tcp"], stderr=subprocess.DEVNULL)
        try:
            time.sleep(1.5)
            x = ctypes.cdll.LoadLibrary(ctypes.util.find_library("X11"))
            t = ctypes.cdll.LoadLibrary(ctypes.util.find_library("Xtst"))
            x.XOpenDisplay.restype = ctypes.c_void_p
            x.XOpenDisplay.argtypes = [ctypes.c_char_p]
            x.XStringToKeysym.restype = ctypes.c_ulong
            x.XStringToKeysym.argtypes = [ctypes.c_char_p]
            x.XKeysymToKeycode.restype = ctypes.c_ubyte
            x.XKeysymToKeycode.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
            x.XFlush.argtypes = [ctypes.c_void_p]
            t.XTestFakeKeyEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint, ctypes.c_int, ctypes.c_ulong]
            d = x.XOpenDisplay(b":78")

            def onemo(apertar):
                for n in ["Control_L", "Alt_L", "6", "7", "8", "0"]:
                    c = x.XKeysymToKeycode(d, x.XStringToKeysym(n.encode()))
                    t.XTestFakeKeyEvent(d, c, 1 if apertar else 0, 0)
                x.XFlush(d)

            resultado, tela = rodar(onemo, ":78")
            self.assertIn("O jogo continua", tela)
            # depois de continuar, sem defender, a OMNIA chega a 100% de novo e ele perde
            self.assertEqual(resultado, "perdeu")
            self.assertGreaterEqual(tela.count("100% DO SEU PC"), 2)
        finally:
            xvfb.terminate()


if __name__ == "__main__":
    unittest.main(verbosity=2)
