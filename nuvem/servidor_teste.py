"""Sobe a gsd-nuvem com um Supabase falso em memória (para testar o cliente do APK).

Uso: python servidor_teste.py PORTA COTA_MB TOKEN
"""
import sys

from flask import Response

from app import MB, criar_app
from test_app import Falso

porta, cota, token = int(sys.argv[1]), int(sys.argv[2]), sys.argv[3]


class FalsoComUrl(Falso):
    def url_assinada(self, c, segundos=0):
        return f"http://127.0.0.1:{porta}/_obj/{c}"


banco = FalsoComUrl()
app = criar_app(banco=banco, tokens={"arthur": token}, cota=cota * MB)


@app.get("/_obj/<path:c>", endpoint="publico_obj")  # sem token, como a URL assinada
def objeto(c):
    return Response(banco.objetos[c], mimetype="application/octet-stream")


if __name__ == "__main__":
    app.run("127.0.0.1", porta)
