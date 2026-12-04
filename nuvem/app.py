"""gsd-nuvem — guarda o disco virtual do Gentoo Sob Demanda de cada usuário no Supabase.

Uma pasta por usuário no bucket privado "discos": discos/<usuario>/v<versao>/parte-0001 ...
O APK fala só com esta API (com o token do usuário); a chave service role do Supabase
fica só aqui, nas variáveis de ambiente do Render.

Variáveis de ambiente:
  SUPABASE_URL               https://<ref>.supabase.co
  SUPABASE_SERVICE_ROLE_KEY  chave service role (secreta)
  GSD_TOKENS                 "usuario:token[,usuario2:token2]"  (token com 20+ caracteres)
  GSD_COTA_MB                espaço total que os discos podem usar (padrão 950, o grátis tem 1 GB)
"""
import hmac
import os
import re
from datetime import datetime, timezone

import requests
from flask import Flask, g, jsonify, request

MB = 1024 * 1024
PARTE_MAX = 50 * MB
BUCKET = "discos"
USUARIO_RE = re.compile(r"^[a-z0-9_-]{1,32}$")


def humano(b):
    u = ["B", "KB", "MB", "GB", "TB"]
    v, i = float(b), 0
    while v >= 1024 and i < len(u) - 1:
        v /= 1024
        i += 1
    return f"{int(b)} B" if i == 0 else f"{v:.1f} {u[i]}"


def ler_tokens(texto):
    tokens = {}
    for item in filter(None, (t.strip() for t in (texto or "").split(","))):
        usuario, _, token = item.partition(":")
        if USUARIO_RE.match(usuario) and len(token) >= 20:
            tokens[usuario] = token
    return tokens


class Supabase:
    """Acesso ao Storage e à tabela public.discos com a chave service role."""

    def __init__(self, url, chave):
        self.url = url.rstrip("/")
        self.h = {"apikey": chave, "Authorization": f"Bearer {chave}"}
        self.s = requests.Session()

    def _ok(self, r):
        if r.status_code >= 400:
            raise RuntimeError(f"Supabase {r.status_code}: {r.text[:300]}")
        return r

    # --- tabela ---
    def manifesto(self, usuario):
        r = self._ok(self.s.get(f"{self.url}/rest/v1/discos", headers=self.h,
                                params={"usuario": f"eq.{usuario}", "select": "*"}, timeout=30))
        linhas = r.json()
        return linhas[0] if linhas else None

    def uso_total(self, exceto=None):
        r = self._ok(self.s.get(f"{self.url}/rest/v1/discos", headers=self.h,
                                params={"select": "usuario,tamanho"}, timeout=30))
        return sum(l["tamanho"] for l in r.json() if l["usuario"] != exceto)

    def salvar_manifesto(self, m):
        h = dict(self.h, Prefer="resolution=merge-duplicates,return=minimal")
        self._ok(self.s.post(f"{self.url}/rest/v1/discos", headers=h, json=m, timeout=30))

    def apagar_manifesto(self, usuario):
        self._ok(self.s.delete(f"{self.url}/rest/v1/discos", headers=self.h,
                               params={"usuario": f"eq.{usuario}"}, timeout=30))

    # --- storage ---
    def enviar(self, caminho, dados):
        h = dict(self.h, **{"x-upsert": "true", "Content-Type": "application/octet-stream"})
        self._ok(self.s.post(f"{self.url}/storage/v1/object/{BUCKET}/{caminho}", headers=h,
                             data=dados, timeout=300))

    def listar(self, prefixo):
        r = self._ok(self.s.post(f"{self.url}/storage/v1/object/list/{BUCKET}", headers=self.h,
                                 json={"prefix": prefixo, "limit": 1000}, timeout=30))
        return [o["name"] for o in r.json() if o.get("id")]

    def apagar(self, caminhos):
        for i in range(0, len(caminhos), 100):
            self._ok(self.s.delete(f"{self.url}/storage/v1/object/{BUCKET}", headers=self.h,
                                   json={"prefixes": caminhos[i:i + 100]}, timeout=60))

    def url_assinada(self, caminho, segundos=6 * 3600):
        r = self._ok(self.s.post(f"{self.url}/storage/v1/object/sign/{BUCKET}/{caminho}",
                                 headers=self.h, json={"expiresIn": segundos}, timeout=30))
        return f"{self.url}/storage/v1{r.json()['signedURL']}"


def criar_app(banco=None, tokens=None, cota=None):
    app = Flask(__name__)
    app.config["MAX_CONTENT_LENGTH"] = PARTE_MAX + MB
    if banco is None:
        banco = Supabase(os.environ["SUPABASE_URL"], os.environ["SUPABASE_SERVICE_ROLE_KEY"])
    if tokens is None:
        tokens = ler_tokens(os.environ.get("GSD_TOKENS"))
    if cota is None:
        cota = int(os.environ.get("GSD_COTA_MB", "950")) * MB

    def pasta(versao=None):
        return f"{g.usuario}/" if versao is None else f"{g.usuario}/v{versao}/"

    def nome_parte(versao, n):
        return f"{pasta(versao)}parte-{n:04d}"

    @app.before_request
    def autenticar():
        if request.endpoint in ("saude", None) or str(request.endpoint).startswith("publico_"):
            return None
        token = request.headers.get("Authorization", "").removeprefix("Bearer ").strip()
        for usuario, t in tokens.items():
            if token and hmac.compare_digest(token, t):
                g.usuario = usuario
                return None
        return jsonify(erro="token inválido"), 401

    @app.errorhandler(413)
    def grande_demais(_):
        return jsonify(erro="parte maior que 50 MB"), 413

    @app.errorhandler(RuntimeError)
    def erro_supabase(e):
        return jsonify(erro=str(e)), 502

    @app.get("/")
    @app.get("/saude")
    def saude():
        return jsonify(ok=True, servico="gsd-nuvem")

    @app.get("/disco")
    def ver_disco():
        m = banco.manifesto(g.usuario)
        livre = cota - banco.uso_total()
        return jsonify(usuario=g.usuario, existe=bool(m and m["partes"]), disco=m,
                       cota=cota, livre=max(0, livre))

    @app.post("/disco/novo")
    def novo():
        d = request.get_json(force=True, silent=True) or {}
        try:
            tamanho, partes = int(d["tamanho"]), int(d["partes"])
            sha = str(d["sha256"]).lower()
        except (KeyError, TypeError, ValueError):
            return jsonify(erro="mande tamanho, partes e sha256"), 400
        if not re.fullmatch(r"[0-9a-f]{64}", sha) or partes < 1 or tamanho < 1 \
                or tamanho > partes * PARTE_MAX:
            return jsonify(erro="manifesto inválido"), 400

        atual = banco.manifesto(g.usuario)
        dos_outros = banco.uso_total(exceto=g.usuario)
        meu = atual["tamanho"] if atual else 0
        livre = cota - dos_outros - meu  # o disco antigo continua lá até o novo terminar
        if tamanho > livre:
            sem_o_antigo = cota - dos_outros
            if d.get("substituir") and tamanho <= sem_o_antigo:
                apagar_tudo()
            else:
                return jsonify(erro="sem_espaco",
                               detalhe=f"(precisa {humano(tamanho)}, livre {humano(max(0, livre))})",
                               cabe_sem_o_antigo=bool(atual) and tamanho <= sem_o_antigo), 507
        versao = (atual["versao"] if atual else 0) + 1
        return jsonify(versao=versao, partes=partes)

    @app.put("/disco/v<int:versao>/parte/<int:n>")
    def enviar_parte(versao, n):
        dados = request.get_data(cache=False)
        if not dados:
            return jsonify(erro="parte vazia"), 400
        if n < 1 or n > 9999:
            return jsonify(erro="número de parte inválido"), 400
        banco.enviar(nome_parte(versao, n), dados)
        return jsonify(ok=True, parte=n, tamanho=len(dados))

    @app.post("/disco/v<int:versao>/concluir")
    def concluir(versao):
        d = request.get_json(force=True, silent=True) or {}
        try:
            tamanho, partes, sha = int(d["tamanho"]), int(d["partes"]), str(d["sha256"]).lower()
        except (KeyError, TypeError, ValueError):
            return jsonify(erro="mande tamanho, partes e sha256"), 400
        nomes = set(banco.listar(pasta(versao)))
        faltam = [n for n in range(1, partes + 1) if f"parte-{n:04d}" not in nomes]
        if faltam:
            return jsonify(erro="faltam partes", faltam=faltam), 409
        antigo = banco.manifesto(g.usuario)
        banco.salvar_manifesto({"usuario": g.usuario, "versao": versao, "tamanho": tamanho,
                                "partes": partes, "sha256": sha,
                                "atualizado_em": datetime.now(timezone.utc).isoformat()})
        # apaga as outras versões (a antiga e restos de envios que não terminaram)
        lixo = []
        for v in {antigo["versao"]} if antigo else set():
            if v != versao:
                lixo += [f"{pasta(v)}{n}" for n in banco.listar(pasta(v))]
        if lixo:
            banco.apagar(lixo)
        return jsonify(ok=True, versao=versao)

    @app.get("/disco/urls")
    def urls():
        m = banco.manifesto(g.usuario)
        if not m or not m["partes"]:
            return jsonify(erro="nenhum disco salvo"), 404
        return jsonify(disco=m, partes=[banco.url_assinada(nome_parte(m["versao"], n))
                                        for n in range(1, m["partes"] + 1)])

    def apagar_tudo():
        m = banco.manifesto(g.usuario)
        if m:
            for v in range(1, m["versao"] + 2):
                nomes = banco.listar(pasta(v))
                if nomes:
                    banco.apagar([f"{pasta(v)}{n}" for n in nomes])
            banco.apagar_manifesto(g.usuario)

    @app.delete("/disco")
    def apagar_disco():
        apagar_tudo()
        return jsonify(ok=True)

    return app


if os.environ.get("SUPABASE_URL") and os.environ.get("SUPABASE_SERVICE_ROLE_KEY"):
    app = criar_app()
else:  # sem configuração: sobe só para dizer o que falta
    app = Flask(__name__)

    @app.get("/")
    @app.get("/saude")
    def falta_config():
        return jsonify(ok=False, erro="configure SUPABASE_URL, SUPABASE_SERVICE_ROLE_KEY e GSD_TOKENS no Render"), 503
