"""Testes do start.py: layout do teclado, PNG, comando do QEMU e o cliente VNC (servidor falso)."""
import json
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
        c = " ".join(start.comando_qemu("arm64", "/i.iso", "/d.qcow2", 2048, 3, 4444, 8091, firmware="/fw.fd"))
        for parte in ("qemu-system-aarch64", "-M virt", "-bios /fw.fd", "-m 2048M", "-smp 3",
                      "file=/i.iso", "scsi-cd,drive=cd,bootindex=1", "usb-tablet", "-device ramfb",
                      "-qmp tcp:127.0.0.1:4444,server=on,wait=off", "hostfwd=tcp:127.0.0.1:8091-:8090",
                      "-display none"):
            self.assertIn(parte, c)
        for nao in (" -k ", "-vnc", "virtio-gpu"):
            self.assertNotIn(nao, c)

    def test_amd64_kvm_sem_iso(self):
        c = " ".join(start.comando_qemu("amd64", None, "/d.qcow2", 1024, 1, 4444, 8091, kvm=True))
        self.assertIn("qemu-system-x86_64", c)
        self.assertIn("-accel kvm", c)
        self.assertNotIn("cdrom", c)

    def test_memoria(self):
        m = start.memoria_mb()
        self.assertTrue(1024 <= m <= 4096 and m % 256 == 0)


class TestePlanejar(unittest.TestCase):
    def test_foco_primeiro(self):
        dano = [(1000, 700, 10, 10), (100, 100, 10, 10), (500, 400, 10, 10)]
        r = start.planejar(dano, 1280, 800, foco=(105, 105))
        self.assertEqual(r[0], (100, 100, 10, 10))   # a janela onde o usuário mexe vai primeiro
        self.assertEqual(r[-1], (1000, 700, 10, 10))

    def test_muitos_pedacos_viram_um(self):
        dano = [(x, 10, 4, 4) for x in range(0, 400, 10)]
        self.assertEqual(start.planejar(dano, 1280, 800, (0, 0)), [(0, 10, 394, 4)])

    def test_quase_tudo_vira_tela_inteira(self):
        self.assertEqual(start.planejar([(0, 0, 1280, 700)], 1280, 800, (0, 0)), [(0, 0, 1280, 800)])

    def test_corta_fora_da_tela_e_vazio(self):
        self.assertEqual(start.planejar([(1270, 790, 50, 50)], 1280, 800, (0, 0)), [(1270, 790, 10, 10)])
        self.assertEqual(start.planejar([], 1280, 800, (0, 0)), [])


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


class QmpFalso(threading.Thread):
    """QMP mínimo do QEMU: "screendump" escreve um PPM 4x2 no arquivo/FIFO pedido e
    "input-send-event" guarda os eventos (toque/teclado)."""

    def __init__(self, cor=(255, 0, 0)):
        super().__init__(daemon=True)
        self.srv = socket.socket()
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(1)
        self.porta = self.srv.getsockname()[1]
        self.cor = cor
        self.eventos = []

    def run(self):
        c, _ = self.srv.accept()
        f = c.makefile("rwb")
        f.write(b'{"QMP": {"version": {}, "capabilities": []}}\n')
        f.flush()
        for linha in f:
            cmd = json.loads(linha)
            nome = cmd["execute"]
            if nome == "screendump":
                with open(cmd["arguments"]["filename"], "wb") as s:
                    s.write(b"P6\n4 2\n255\n" + bytes(self.cor) * 8)
            elif nome == "input-send-event":
                self.eventos += cmd["arguments"]["events"]
            f.write(b'{"event": "RESET"}\n')  # eventos soltos no meio: o cliente ignora
            f.write(b'{"return": {}}\n')
            f.flush()


def ligar_qmp(cor=(255, 0, 0)):
    srv = QmpFalso(cor)
    srv.start()
    t = start.TelaQmp("127.0.0.1", srv.porta, layout="br")
    t.conectar(espera=5)
    threading.Thread(target=t.rodar, daemon=True).start()
    return srv, t


class TesteQmp(unittest.TestCase):
    def test_print_pelo_fifo_e_entrada(self):
        srv, t = ligar_qmp()
        self.assertTrue(t.fifo)
        q, dados = t.esperar_quadro(0, 5)
        self.assertGreaterEqual(q, 1)
        self.assertEqual((t.largura, t.altura), (4, 2))
        self.assertEqual(bytes(t.fb[:4]), bytes([255, 0, 0, 0]))
        self.assertTrue(dados.startswith(b"\x89PNG"))
        t.evento({"t": "ponteiro", "x": 3, "y": 1, "b": 1})
        t.evento({"t": "texto", "v": ":"})
        time.sleep(0.6)
        ev = srv.eventos
        self.assertIn({"type": "abs", "data": {"axis": "x", "value": 0x7FFF}}, ev)
        self.assertIn({"type": "btn", "data": {"down": True, "button": "left"}}, ev)
        teclas = [(e["data"]["key"]["data"], e["data"]["down"]) for e in ev if e["type"] == "key"]
        self.assertEqual(teclas, [(0x2A, True), (0x35, True), (0x35, False), (0x2A, False)])  # Shift+; (ABNT2)


class TesteFormatos(unittest.TestCase):
    def test_ppm(self):
        w, h, rgbx = start.ler_ppm(b"P6\n# comentario\n2 1\n255\n" + bytes([1, 2, 3, 4, 5, 6]))
        self.assertEqual((w, h, bytes(rgbx)), (2, 1, bytes([1, 2, 3, 0, 4, 5, 6, 0])))

    def xwd(self, ordem, pixels, w=2, h=1, sobra=0):
        cab = [100 + 4, 7, 2, 24, w, h, 0, ordem, 32, ordem, 32, 32, w * 4 + sobra, 4,
               0xFF0000, 0xFF00, 0xFF, 8, 256, 0, w, h, 0, 0, 0]
        linhas = b"".join(pixels[y * w * 4:(y + 1) * w * 4] + bytes(sobra) for y in range(h))
        return struct.pack(">25I", *cab) + b"gsd\0" + linhas

    def test_xwd_lsb(self):  # o X do Gentoo (x86/ARM): BGRX na memória
        d = self.xwd(0, bytes([3, 2, 1, 0, 30, 20, 10, 0]))
        self.assertEqual(start.ler_xwd(d), (2, 1, bytearray([1, 2, 3, 0, 10, 20, 30, 0])))

    def test_xwd_msb_com_sobra_na_linha(self):
        d = self.xwd(1, bytes([0, 1, 2, 3] * 4), h=2, sobra=8)
        w, h, rgbx = start.ler_xwd(d)
        self.assertEqual((w, h, bytes(rgbx)), (2, 2, bytes([1, 2, 3, 0]) * 4))

    def test_xwd_24_bits_guardado_em_4_bytes(self):  # a virtio-gpu: diz 24 bits, guarda 4 bytes
        d = bytearray(self.xwd(0, bytes([3, 2, 1, 0] * 4), h=2))
        struct.pack_into(">I", d, 44, 24)
        w, h, rgbx = start.ler_xwd(bytes(d))
        self.assertEqual((w, h, bytes(rgbx)), (2, 2, bytes([1, 2, 3, 0]) * 4))

    def test_xwd_24_bits_de_3_bytes(self):
        d = bytearray(self.xwd(0, bytes([3, 2, 1] * 4), h=2))
        struct.pack_into(">I", d, 44, 24)
        struct.pack_into(">I", d, 48, 6)
        w, h, rgbx = start.ler_xwd(bytes(d))
        self.assertEqual((w, h, bytes(rgbx)), (2, 2, bytes([1, 2, 3, 0]) * 4))


class TesteVigia(unittest.TestCase):
    def test_troca_na_hora_e_explica(self):
        v = start.Vigia(1)
        v.registrar(False)
        self.assertEqual(v.modo, "iniciando")           # ainda ligando: não é queda
        v.registrar(True)
        self.assertEqual(v.estado()["fonte"], "g")
        v.placa = "falsa"
        for _ in range(3):
            v.registrar(False)
        e = v.estado()
        self.assertEqual((e["modo"], e["fonte"]), ("recuperacao", ""))
        self.assertIn("não está mais respondendo nem a placa de vídeo falsa", e["aviso"])
        self.assertIn("versão de recuperação", e["aviso"])
        n = e["aviso_id"]
        v.registrar(True)
        self.assertEqual(v.modo, "normal")
        self.assertEqual(v.aviso_id, n + 1)


def abrir_ws(porta, caminho="/ws"):
    import base64
    s = socket.create_connection(("127.0.0.1", porta))
    chave = base64.b64encode(os.urandom(16)).decode()
    s.sendall((f"GET {caminho} HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
               f"Sec-WebSocket-Key: {chave}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
    f = s.makefile("rb")
    resp = b""
    while not resp.endswith(b"\r\n\r\n"):
        resp += f.read(1)

    def ler():
        cab = f.read(2)
        n = cab[1] & 0x7F
        if n == 126:
            n = struct.unpack(">H", f.read(2))[0]
        elif n == 127:
            n = struct.unpack(">Q", f.read(8))[0]
        return f.read(n)

    def mandar(evs):
        dados = json.dumps(evs).encode()
        mascara = os.urandom(4)
        s.sendall(struct.pack(">BB", 0x81, 0x80 | len(dados)) + mascara
                  + bytes(b ^ mascara[i % 4] for i, b in enumerate(dados)))

    return s, resp, chave, ler, mandar


class TesteWebSocket(unittest.TestCase):
    """Página + QMP falso: a tela chega sozinha (sem pedir), e há tique sem mudança."""

    def test_empurra_quadros_tique_e_entrada(self):
        srv, t = ligar_qmp()
        t.esperar_quadro(0, 5)
        web = start.servidor(t, 0)
        threading.Thread(target=web.serve_forever, daemon=True).start()
        s, resp, chave, ler, mandar = abrir_ws(web.server_address[1])
        self.assertIn(b"101", resp.split(b"\r\n")[0])
        self.assertIn(start.ws_aceitar(chave).encode(), resp)
        m = ler()  # 1ª mensagem: a tela inteira, sem ter pedido
        tipo, ultimo, x, y, w, h, W, H, q = struct.unpack(">BBHHHHHHI", m[:18])
        self.assertEqual((tipo, ultimo, x, y, w, h, W, H), (1, 1, 0, 0, 4, 2, 4, 2))
        self.assertTrue(m[18:].startswith(b"\x89PNG"))
        t0 = time.monotonic()
        m = ler()  # nada mudou: depois de ~1 s chega um "tique" (nunca 0 fps)
        self.assertEqual(m[0], 3)
        self.assertGreater(time.monotonic() - t0, 0.5)
        mandar([{"t": "ponteiro", "x": 2, "y": 1, "b": 1}])
        time.sleep(0.5)
        self.assertIn({"type": "btn", "data": {"down": True, "button": "left"}}, srv.eventos)
        s.close()
        web.shutdown()


class TesteRepasse(unittest.TestCase):
    """/g/... vai para o /opt dentro do Gentoo (aqui: outro servidor da página com tela verde)."""

    def test_estado_e_websocket_pelo_opt(self):
        srv_opt, t_opt = ligar_qmp((0, 255, 0))      # faz o papel do /opt/gsd (versão normal)
        t_opt.esperar_quadro(0, 5)
        opt = start.servidor(t_opt, 0)
        threading.Thread(target=opt.serve_forever, daemon=True).start()
        srv_rec, t_rec = ligar_qmp((255, 0, 0))      # recuperação: print do QEMU
        t_rec.esperar_quadro(0, 5)
        vigia = start.Vigia(opt.server_address[1])
        vigia.checar()
        web = start.servidor(t_rec, 0, vigia=vigia)
        threading.Thread(target=web.serve_forever, daemon=True).start()
        porta = web.server_address[1]
        import urllib.request
        e = json.load(urllib.request.urlopen(f"http://127.0.0.1:{porta}/estado"))
        self.assertEqual((e["modo"], e["fonte"]), ("normal", "g"))
        e = json.load(urllib.request.urlopen(f"http://127.0.0.1:{porta}/g/estado"))
        self.assertEqual((e["largura"], e["altura"]), (4, 2))
        pedido = urllib.request.Request(f"http://127.0.0.1:{porta}/g/entrada", method="POST",
                                        data=json.dumps([{"t": "ponteiro", "x": 1, "y": 1, "b": 0}]).encode())
        urllib.request.urlopen(pedido).read()
        s, resp, chave, ler, mandar = abrir_ws(porta, "/g/ws")
        self.assertIn(b"101", resp.split(b"\r\n")[0])
        self.assertIn(start.ws_aceitar(chave).encode(), resp)
        m = ler()
        self.assertEqual(m[0], 1)
        mandar([{"t": "ponteiro", "x": 3, "y": 1, "b": 1}])
        time.sleep(0.5)
        self.assertIn({"type": "btn", "data": {"down": True, "button": "left"}}, srv_opt.eventos)
        self.assertNotIn({"type": "btn", "data": {"down": True, "button": "left"}}, srv_rec.eventos)
        s.close()
        # o /opt cai: depois de 3 falhas a página é mandada para a recuperação
        opt.shutdown()
        opt.server_close()
        for _ in range(3):
            vigia.checar()
        e = json.load(urllib.request.urlopen(f"http://127.0.0.1:{porta}/estado"))
        self.assertEqual((e["modo"], e["fonte"]), ("recuperacao", ""))
        web.shutdown()


if __name__ == "__main__":
    unittest.main(verbosity=2)
