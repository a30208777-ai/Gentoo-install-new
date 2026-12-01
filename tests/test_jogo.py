"""Testes do jogo da OMNIA (regras + detecção do atalho ONEMO num X virtual)."""
import ctypes
import ctypes.util
import os
import shutil
import subprocess
import sys
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "sistema", "usr", "local", "lib", "gsd"))
import jogo_ia  # noqa: E402
from jogo_ia import ATAQUES_POR_FASE, FASES, Jogo  # noqa: E402


def perder_ate_final(j):
    while j.estado == "jogando":
        j.tempo_esgotado()


class TesteRegras(unittest.TestCase):
    def test_comeca_pelo_seu_pc(self):
        j = Jogo(1)
        self.assertEqual(j.nome_fase, "Seu PC")
        self.assertEqual(j.estado, "jogando")

    def test_acertar_tudo_ganha(self):
        j = Jogo(2)
        while j.estado == "jogando":
            self.assertTrue(j.responder(j.ataque[1]))
        self.assertEqual(j.estado, "ganhou")
        self.assertEqual(j.fase, len(FASES))

    def test_errar_aumenta_dominio(self):
        j = Jogo(3)
        j.responder("comando errado")
        self.assertGreater(j.dominio, 0)

    def test_sem_onemo_morre(self):
        j = Jogo(4)
        perder_ate_final(j)
        self.assertEqual(j.estado, "final")
        self.assertEqual(j.dominio, 100)
        j.acabou_tempo_final()
        self.assertEqual(j.estado, "perdeu")

    def test_onemo_faz_o_jogo_continuar(self):
        j = Jogo(5)
        perder_ate_final(j)
        self.assertTrue(j.usar_onemo())
        self.assertEqual(j.estado, "jogando")
        self.assertEqual(j.dominio, 50)
        # pode usar de novo na próxima vez
        perder_ate_final(j)
        self.assertTrue(j.usar_onemo())
        self.assertEqual(j.onemos, 2)

    def test_onemo_fora_do_final_nao_faz_nada(self):
        j = Jogo(6)
        self.assertFalse(j.usar_onemo())
        self.assertEqual(j.dominio, 0)

    def test_fase_avanca(self):
        j = Jogo(7)
        for _ in range(ATAQUES_POR_FASE):
            j.responder(j.ataque[1])
        self.assertEqual(j.nome_fase, "Sua casa")


@unittest.skipUnless(shutil.which("Xvfb") and ctypes.util.find_library("Xtst"), "sem Xvfb/XTest")
class TesteAtalhoOnemo(unittest.TestCase):
    """Aperta Ctrl+6+7+8+0+Alt de verdade num X virtual e confere a detecção."""

    @classmethod
    def setUpClass(cls):
        cls.xvfb = subprocess.Popen(["Xvfb", ":77", "-nolisten", "tcp"], stderr=subprocess.DEVNULL)
        os.environ["DISPLAY"] = ":77"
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
        cls.x, cls.t = x, t
        cls.d = x.XOpenDisplay(b":77")

    @classmethod
    def tearDownClass(cls):
        cls.xvfb.terminate()

    def teclas(self, nomes, apertar):
        for n in nomes:
            code = self.x.XKeysymToKeycode(self.d, self.x.XStringToKeysym(n.encode()))
            self.t.XTestFakeKeyEvent(self.d, code, 1 if apertar else 0, 0)
        self.x.XFlush(self.d)
        time.sleep(0.2)

    def test_onemo(self):
        tec = jogo_ia.Teclado()
        self.assertTrue(tec.ok)
        self.assertFalse(tec.onemo())
        todas = ["Control_L", "6", "7", "8", "0", "Alt_L"]
        self.teclas(todas, True)
        self.assertTrue(tec.onemo(), "Ctrl+6+7+8+0+Alt não foi detectado")
        self.teclas(["Alt_L"], False)
        self.assertFalse(tec.onemo(), "sem o Alt não pode contar")
        self.teclas(["Alt_L"], True)
        self.teclas(["7"], False)
        self.assertFalse(tec.onemo(), "sem o 7 não pode contar")
        self.teclas(todas, False)


if __name__ == "__main__":
    unittest.main(verbosity=2)
