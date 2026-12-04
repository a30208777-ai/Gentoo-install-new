"""GitHub falso (device flow + Codespaces) para testar o GitHubCliente do app. Uso: github_falso.py PORTA"""
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs

# um Codespace antigo em outra branch (sem .devcontainer): o app tem que ignorar
estado = {"consultas": 0, "vistas": 0, "codespaces": [
    {"name": "velho-outra-branch", "state": "Available", "created_at": "2026-12-05T09:00:00Z",
     "git_status": {"ref": "branch-sem-devcontainer"}, "devcontainer_path": None},
    {"name": "velho-main", "state": "Shutdown", "created_at": "2026-12-04T09:00:00Z",
     "git_status": {"ref": "main", "has_uncommitted_changes": True}, "devcontainer_path": None}]}
TOKEN = "gho_falso123"


def achar(nome):
    return next(c for c in estado["codespaces"] if c["name"] == nome)


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def resp(self, codigo, obj):
        b = json.dumps(obj).encode()
        self.send_response(codigo)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def autorizado(self):
        return self.headers.get("Authorization") == f"Bearer {TOKEN}"

    def do_POST(self):
        corpo = self.rfile.read(int(self.headers.get("Content-Length", 0) or 0)).decode()
        if self.path == "/login/device/code":
            f = parse_qs(corpo)
            if f.get("scope") != ["codespace"] or f.get("client_id") != ["Ov23teste"]:
                return self.resp(400, {"error": "bad"})
            return self.resp(200, {"device_code": "dc1", "user_code": "ABCD-1234",
                                   "verification_uri": "https://github.com/login/device",
                                   "interval": 1, "expires_in": 60})
        if self.path == "/login/oauth/access_token":
            f = parse_qs(corpo)
            if f.get("grant_type") != ["urn:ietf:params:oauth:grant-type:device_code"]:
                return self.resp(200, {"error": "unsupported_grant_type"})
            estado["consultas"] += 1
            if estado["consultas"] < 2:
                return self.resp(200, {"error": "authorization_pending"})
            return self.resp(200, {"access_token": TOKEN, "token_type": "bearer", "scope": "codespace"})
        if not self.autorizado():
            return self.resp(401, {"message": "Bad credentials"})
        if self.path == "/repos/a30208777-ai/Gentoo-install-new/codespaces":
            d = json.loads(corpo)
            assert d["ref"] == "main" and d["machine"] == "basicLinux32gb"
            cs = {"name": "gsd-abc123", "state": "Provisioning", "created_at": "2026-12-04T10:00:00Z",
                  "git_status": {"ref": "main"}, "devcontainer_path": d.get("devcontainer_path"),
                  "machine": {"name": "basicLinux32gb", "display_name": "2 cores"}}
            estado["codespaces"].append(cs)
            return self.resp(201, cs)
        if self.path.endswith("/start"):
            cs = achar(self.path.split("/")[3])
            cs["state"] = "Starting"
            return self.resp(200, cs)
        if self.path.endswith("/stop"):
            cs = achar(self.path.split("/")[3])
            cs["state"] = "Shutdown"
            return self.resp(202, cs)
        self.resp(404, {"message": "Not Found"})

    def do_DELETE(self):
        if not self.autorizado():
            return self.resp(401, {"message": "Bad credentials"})
        nome = self.path.split("/")[3]
        estado["codespaces"] = [c for c in estado["codespaces"] if c["name"] != nome]
        self.send_response(202)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        if not self.autorizado():
            return self.resp(401, {"message": "Bad credentials"})
        if self.path == "/user":
            return self.resp(200, {"login": "arthur-teste"})
        if self.path.startswith("/repos/a30208777-ai/Gentoo-install-new/codespaces"):
            return self.resp(200, {"total_count": len(estado["codespaces"]), "codespaces": estado["codespaces"]})
        if self.path.startswith("/user/codespaces/"):
            cs = achar(self.path.split("/")[3])
            estado["vistas"] += 1
            if cs["state"] in ("Provisioning", "Starting") and estado["vistas"] >= 2:
                cs["state"] = "Available"
            return self.resp(200, cs)
        self.resp(404, {"message": "Not Found"})


ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
