"""QMP mínimo do QEMU para os testes do app: "screendump" escreve um PPM 4x2 (de uma cor) no
arquivo/FIFO pedido e "input-send-event" anota os eventos (um JSON por linha) num arquivo.
Uso: python3 qmp_falso.py PORTA ARQUIVO_DE_EVENTOS [R G B]"""
import json
import socket
import sys

porta, saida = int(sys.argv[1]), sys.argv[2]
cor = bytes(int(v) for v in sys.argv[3:6]) if len(sys.argv) >= 6 else bytes((255, 0, 0))
srv = socket.socket()
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", porta))
srv.listen(1)
c, _ = srv.accept()
f = c.makefile("rwb")
f.write(b'{"QMP": {"version": {}, "capabilities": []}}\n')
f.flush()
for linha in f:
    cmd = json.loads(linha)
    if cmd["execute"] == "screendump":
        with open(cmd["arguments"]["filename"], "wb") as s:
            s.write(b"P6\n4 2\n255\n" + cor * 8)
    elif cmd["execute"] == "input-send-event":
        with open(saida, "a") as s:
            for e in cmd["arguments"]["events"]:
                s.write(json.dumps(e, sort_keys=True) + "\n")
    f.write(b'{"event": "RESET"}\n{"return": {}}\n')  # um evento solto no meio: o app ignora
    f.flush()
