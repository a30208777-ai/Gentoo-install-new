"""Testes da gsd-nuvem com um Supabase falso em memória."""
import pytest

from app import MB, criar_app, ler_tokens

TOKEN = "t" * 24
OUTRO = "o" * 24
SHA = "a" * 64


class Falso:
    def __init__(self):
        self.linhas, self.objetos = {}, {}

    def manifesto(self, u):
        return self.linhas.get(u)

    def uso_total(self, exceto=None):
        return sum(l["tamanho"] for u, l in self.linhas.items() if u != exceto)

    def salvar_manifesto(self, m):
        self.linhas[m["usuario"]] = m

    def apagar_manifesto(self, u):
        self.linhas.pop(u, None)

    def enviar(self, c, d):
        self.objetos[c] = d

    def listar(self, prefixo):
        return [c[len(prefixo):] for c in self.objetos if c.startswith(prefixo) and "/" not in c[len(prefixo):]]

    def apagar(self, cs):
        for c in cs:
            self.objetos.pop(c, None)

    def url_assinada(self, c, segundos=0):
        return "https://falso/" + c


@pytest.fixture
def cli():
    banco = Falso()
    app = criar_app(banco=banco, tokens={"arthur": TOKEN, "outro": OUTRO}, cota=100 * MB)
    c = app.test_client()
    c.banco = banco
    return c


def h(t=TOKEN):
    return {"Authorization": f"Bearer {t}"}


def enviar_disco(cli, tamanho, partes=2, t=TOKEN, **extra):
    r = cli.post("/disco/novo", json=dict(tamanho=tamanho, partes=partes, sha256=SHA, **extra), headers=h(t))
    if r.status_code != 200:
        return r
    v = r.json["versao"]
    for n in range(1, partes + 1):
        assert cli.put(f"/disco/v{v}/parte/{n}", data=b"x" * 10, headers=h(t)).status_code == 200
    return cli.post(f"/disco/v{v}/concluir", json=dict(tamanho=tamanho, partes=partes, sha256=SHA), headers=h(t))


def test_tokens():
    assert ler_tokens("arthur:" + TOKEN + ", Mau:" + TOKEN + ",curto:abc") == {"arthur": TOKEN}


def test_saude_sem_token(cli):
    assert cli.get("/saude").json["ok"] is True


def test_sem_token_recusa(cli):
    assert cli.get("/disco").status_code == 401
    assert cli.get("/disco", headers=h("errado" * 5)).status_code == 401


def test_fluxo_completo_e_pasta_por_usuario(cli):
    assert cli.get("/disco", headers=h()).json["existe"] is False
    assert enviar_disco(cli, 30 * MB).status_code == 200
    assert set(cli.banco.objetos) == {"arthur/v1/parte-0001", "arthur/v1/parte-0002"}
    r = cli.get("/disco/urls", headers=h())
    assert r.json["partes"] == ["https://falso/arthur/v1/parte-0001", "https://falso/arthur/v1/parte-0002"]
    # o outro usuário não vê o disco do arthur
    assert cli.get("/disco", headers=h(OUTRO)).json["existe"] is False
    assert cli.get("/disco/urls", headers=h(OUTRO)).status_code == 404


def test_nova_versao_apaga_a_antiga(cli):
    enviar_disco(cli, 30 * MB)
    assert enviar_disco(cli, 40 * MB).status_code == 200
    assert set(cli.banco.objetos) == {"arthur/v2/parte-0001", "arthur/v2/parte-0002"}
    assert cli.get("/disco", headers=h()).json["disco"]["versao"] == 2


def test_faltando_parte_nao_conclui(cli):
    v = cli.post("/disco/novo", json=dict(tamanho=MB, partes=2, sha256=SHA), headers=h()).json["versao"]
    cli.put(f"/disco/v{v}/parte/1", data=b"x", headers=h())
    r = cli.post(f"/disco/v{v}/concluir", json=dict(tamanho=MB, partes=2, sha256=SHA), headers=h())
    assert r.status_code == 409 and r.json["faltam"] == [2]


def test_sem_espaco(cli):
    r = enviar_disco(cli, 200 * MB, partes=5)
    assert r.status_code == 507
    assert r.json["erro"] == "sem_espaco"
    assert r.json["detalhe"] == "(precisa 200.0 MB, livre 100.0 MB)"


def test_nao_cabe_junto_com_o_antigo_mas_pode_substituir(cli):
    enviar_disco(cli, 60 * MB, partes=2)
    r = enviar_disco(cli, 70 * MB, partes=2)
    assert r.status_code == 507 and r.json["cabe_sem_o_antigo"] is True
    assert enviar_disco(cli, 70 * MB, partes=2, substituir=True).status_code == 200
    assert cli.get("/disco", headers=h()).json["disco"]["tamanho"] == 70 * MB


def test_cota_conta_os_outros_usuarios(cli):
    enviar_disco(cli, 80 * MB, partes=2, t=OUTRO)
    r = enviar_disco(cli, 30 * MB)
    assert r.status_code == 507 and r.json["cabe_sem_o_antigo"] is False


def test_parte_grande_demais(cli):
    v = cli.post("/disco/novo", json=dict(tamanho=MB, partes=1, sha256=SHA), headers=h()).json["versao"]
    assert cli.put(f"/disco/v{v}/parte/1", data=b"x" * (52 * MB), headers=h()).status_code == 413


def test_manifesto_invalido(cli):
    assert cli.post("/disco/novo", json=dict(tamanho=MB, partes=1, sha256="xyz"), headers=h()).status_code == 400
    assert cli.post("/disco/novo", json=dict(tamanho=200 * MB, partes=1, sha256=SHA), headers=h()).status_code == 400


def test_apagar(cli):
    enviar_disco(cli, 30 * MB)
    assert cli.delete("/disco", headers=h()).status_code == 200
    assert cli.banco.objetos == {} and cli.banco.linhas == {}
