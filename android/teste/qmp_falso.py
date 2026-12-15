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
pausada = False
jobs = []
for linha in f:
    cmd = json.loads(linha)
    placa = cmd.get("arguments", {}).get("device")
    if cmd["execute"] == "screendump" and placa not in (None, "gpu"):  # essa placa não existe
        f.write(json.dumps({"error": {"class": "GenericError", "desc": "no device"}}).encode() + b"\n")
        f.flush()
        continue
    if cmd["execute"] == "screendump" and placa == "gpu":  # virtio-gpu ainda desligada: só a frase no meio
        with open(cmd["arguments"]["filename"], "wb") as s:
            s.write(b"P6\n4 2\n255\n" + b"\0\0\0" * 5 + b"\x80\x80\x80" + b"\0\0\0" * 2)
    elif cmd["execute"] == "screendump":
        with open(cmd["arguments"]["filename"], "wb") as s:
            s.write(b"P6\n4 2\n255\n" + cor * 8)
    elif cmd["execute"] == "input-send-event":
        with open(saida, "a") as s:
            for e in cmd["arguments"]["events"]:
                s.write(json.dumps(e, sort_keys=True) + "\n")
    ret = {}
    a = cmd.get("arguments", {})
    if cmd["execute"] in ("snapshot-save", "snapshot-delete"):  # passo salvo: um "trabalho" que termina na hora
        jobs.append({"id": a["job-id"], "type": cmd["execute"], "status": "concluded"})
        if a.get("tag") == "gsd-falha":
            jobs[-1]["error"] = "disco cheio"
        with open(saida, "a") as s:
            s.write(json.dumps({"op": cmd["execute"], "tag": a.get("tag"), "devices": a.get("devices"),
                                "vmstate": a.get("vmstate")}, sort_keys=True) + "\n")
    elif cmd["execute"] == "query-jobs":
        ret = jobs
    elif cmd["execute"] == "job-dismiss":
        jobs[:] = [j for j in jobs if j["id"] != a["id"]]
    elif cmd["execute"] == "quit":
        with open(saida, "a") as s:
            s.write("quit\n")
    elif cmd["execute"] == "migrate":  # "hibernação": grava o estado no arquivo e pausa
        with open(cmd["arguments"]["uri"][len("file:"):], "wb") as s:
            s.write(b"estado-da-maquina")
        pausada = True
    elif cmd["execute"] == "query-migrate":
        ret = {"status": "completed"}
    elif cmd["execute"] == "query-status":
        ret = {"running": not pausada, "status": "postmigrate" if pausada else "running"}
    elif cmd["execute"] == "system_reset":
        with open(saida, "a") as s:
            s.write("system_reset\n")
    elif cmd["execute"] == "cont":
        pausada = False
        with open(saida, "a") as s:
            s.write("cont\n")
    f.write(b'{"event": "RESET"}\n' + json.dumps({"return": ret}).encode() + b"\n")  # evento solto: o app ignora
    f.flush()
