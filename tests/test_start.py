"""Testes do start.py: layout do teclado, PNG, comando do QEMU e o cliente VNC (servidor falso)."""
import os
import socket
import struct
import sys
import threading
import time
import unittest
import zlib

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import start  # noqa: E402


class TesteTeclado(unittest.TestCase):
    def test_abnt2(self):
        br = start.mapa_layout("br")
        self.assertEqual(br[":"], [(0x35, True)])      # Shift + tecla do ;
        self.assertEqual(br["#"], [(0x04, True)])      # Shift + 3
        self.assertEqual(br["ç"], [(0x27, False)])
        self.assertEqual(br["/"], [(0x73, False)])     # tecla extra do ABNT2
        self.assertEqual(br["ã"], [(0x28, False), (0x1E, False)])  # ~ morta + a
        self.assertEqual(br["Á"], [(0x1A, False), (0x1E, True)])   # ´ morta + Shift+a
        self.assertEqual(br["~"], [(0x28, False), (0x39, False)])  # acento sozinho: morta + espaço

    def test_us(self):
        us = start.mapa_layout("us")
        self.assertEqual(us[":"], [(0x27, True)])
        self.assertEqual(us["\\"], [(0x2B, False)])
        self.assertNotIn("ç", us)

    def test_keysym(self):
        self.assertEqual(start.keysym("a"), 0x61)
        self.assertEqual(start.keysym("ç"), 0xE7)
        self.assertEqual(start.keysym("€"), 0x010020AC)


class TestePng(unittest.TestCase):
    def test_png_valido(self):
        w, h = 3, 2
        rgbx = bytes([10, 20, 30, 0] * (w * h))
        dados = start.png(w, h, rgbx)
        self.assertTrue(dados.startswith(b"\x89PNG\r\n\x1a\n"))
        i = dados.index(b"IDAT")
        n = struct.unpack(">I", dados[i - 4:i])[0]
        cru = zlib.decompress(dados[i + 4:i + 4 + n])
        self.assertEqual(cru, (b"\x00" + bytes([10, 20, 30] * w)) * h)


class TesteComando(unittest.TestCase):
    def test_arm64(self):
        c = " ".join(start.comando_qemu("arm64", "/i.iso", "/d.qcow2", 2048, 3, 12, firmware="/fw.fd"))
        for parte in ("qemu-system-aarch64", "-M virt", "-bios /fw.fd", "-m 2048M", "-smp 3",
                      "file=/i.iso", "scsi-cd,drive=cd,bootindex=1", "usb-tablet", "-vnc 127.0.0.1:12"):
            self.assertIn(parte, c)
        self.assertNotIn(" -k ", c)

    def test_amd64_kvm_sem_iso(self):
        c = " ".join(start.comando_qemu("amd64", None, "/d.qcow2", 1024, 1, 10, kvm=True))
        self.assertIn("qemu-system-x86_64", c)
        self.assertIn("-accel kvm", c)
        self.assertNotIn("cdrom", c)

    def test_memoria(self):
        m = start.memoria_mb()
        self.assertTrue(1024 <= m <= 4096 and m % 256 == 0)


class TesteAtualizarIso(unittest.TestCase):
    def test_so_baixa_quando_a_release_muda(self):
        import tempfile
        pasta = tempfile.mkdtemp()
        baixadas = []
        indice = {"versao": "1", "isos": [{"arch": "amd64", "nome": "gsd-amd64.iso", "sha256": "a" * 64}]}

        def falso_baixar(arch, p, ind=None):
            baixadas.append(ind["isos"][0]["sha256"])
            destino = os.path.join(p, "gsd-amd64.iso")
            open(destino, "w").write("iso")
            open(destino + ".sha256-local", "w").write(ind["isos"][0]["sha256"] + "\n")
            return destino

        orig = (start.ler_indice, start.baixar_iso)
        start.ler_indice, start.baixar_iso = (lambda: indice), falso_baixar
        try:
            start.atualizar_iso("amd64", pasta)          # 1ª vez: baixa
            start.atualizar_iso("amd64", pasta)          # igual: não baixa
            indice["isos"][0]["sha256"] = "b" * 64       # release nova
            start.atualizar_iso("amd64", pasta)          # baixa de novo
            start.ler_indice = lambda: (_ for _ in ()).throw(OSError("sem rede"))
            self.assertTrue(start.atualizar_iso("amd64", pasta).endswith("gsd-amd64.iso"))  # sem rede: usa a local
        finally:
            start.ler_indice, start.baixar_iso = orig
        self.assertEqual(baixadas, ["a" * 64, "b" * 64])


class VncFalso(threading.Thread):
    """Servidor RFB mínimo: 4x2, manda um frame Raw e guarda o que o cliente envia."""

    def __init__(self):
        super().__init__(daemon=True)
        self.srv = socket.socket()
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(1)
        self.porta = self.srv.getsockname()[1]
        self.recebido = bytearray()

    def run(self):
        c, _ = self.srv.accept()
        c.sendall(b"RFB 003.008\n")
        c.recv(12)
        c.sendall(b"\x01\x01")                   # 1 tipo de segurança: None
        c.recv(1)
        c.sendall(struct.pack(">I", 0))          # ok
        c.recv(1)                                # ClientInit
        c.sendall(struct.pack(">HH", 4, 2) + bytes(16) + struct.pack(">I", 5) + b"falso")
        time.sleep(0.2)
        pixels = bytes([255, 0, 0, 0] * 8)
        c.sendall(struct.pack(">BxH", 0, 2)
                  + struct.pack(">HHHHi", 0, 0, 0, 0, -258)   # aceita teclas físicas
                  + struct.pack(">HHHHi", 0, 0, 4, 2, 0) + pixels)
        c.settimeout(2)
        try:
            while True:
                d = c.recv(4096)
                if not d:
                    break
                self.recebido += d
        except OSError:
            pass


class TesteVnc(unittest.TestCase):
    def test_frame_e_entrada(self):
        srv = VncFalso()
        srv.start()
        t = start.Tela("127.0.0.1", srv.porta, layout="br")
        t.conectar(espera=5)
        threading.Thread(target=t.rodar, daemon=True).start()
        q, dados = t.esperar_quadro(0, 5)
        self.assertEqual(q, 1)
        self.assertEqual((t.largura, t.altura), (4, 2))
        self.assertTrue(t.ext)
        self.assertEqual(bytes(t.fb[:4]), bytes([255, 0, 0, 0]))
        self.assertTrue(dados.startswith(b"\x89PNG"))
        t.evento({"t": "ponteiro", "x": 3, "y": 1, "b": 1})
        t.evento({"t": "texto", "v": ":"})
        time.sleep(0.5)
        r = bytes(srv.recebido)
        self.assertIn(struct.pack(">BBHH", 5, 1, 3, 1), r)                  # toque
        self.assertIn(struct.pack(">BBHII", 255, 0, 1, 0xFFE1, 0x2A), r)    # Shift apertado
        self.assertIn(struct.pack(">BBHII", 255, 0, 1, ord(":"), 0x35), r)  # tecla do ; (ABNT2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
