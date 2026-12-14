"""Servidor VNC (RFB) falso para testar o visualizador do app.

Uso: vnc_falso.py PORTA ARQUIVO_RECEBIDO
Manda uma tela 4x2 vermelha (e aceita teclas físicas -258); grava em ARQUIVO tudo o que o cliente envia.
"""
import socket
import struct
import sys
import time

porta, arquivo = int(sys.argv[1]), sys.argv[2]
srv = socket.socket()
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", porta))
srv.listen(1)
c, _ = srv.accept()
c.sendall(b"RFB 003.008\n")
c.recv(12)
c.sendall(b"\x01\x01")
c.recv(1)
c.sendall(struct.pack(">I", 0))
c.recv(1)
c.sendall(struct.pack(">HH", 4, 2) + bytes(16) + struct.pack(">I", 5) + b"falso")
time.sleep(0.2)
c.sendall(struct.pack(">BxH", 0, 2) + struct.pack(">HHHHi", 0, 0, 0, 0, -258)
          + struct.pack(">HHHHi", 0, 0, 4, 2, 0) + bytes([255, 0, 0, 0] * 8))
with open(arquivo, "wb") as f:
    while True:
        d = c.recv(4096)
        if not d:
            break
        f.write(d)
        f.flush()
