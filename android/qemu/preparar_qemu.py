#!/usr/bin/env python3
"""Baixa o QEMU para Android (arm64) do repositório oficial do Termux e prepara para ir dentro do APK.

- resolve as dependências (Depends) a partir do índice Packages
- extrai qemu-system-aarch64 e qemu-img + todas as bibliotecas .so
- renomeia tudo para lib*.so (o Android só extrai e deixa executar arquivos assim em jniLibs)
  e corrige SONAME/NEEDED com o patchelf
- copia o firmware UEFI (edk2) para assets/qemu
- confere que toda dependência (NEEDED) é atendida pelo pacote ou pelo próprio Android

Uso: preparar_qemu.py PASTA_ANDROID   (cria PASTA/jniLibs/arm64-v8a e PASTA/assets/qemu)
Precisa de: python3, dpkg-deb, patchelf, readelf, internet.
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

REPO = os.environ.get("TERMUX_REPO", "https://packages-cf.termux.dev/apt/termux-main")
ARCH = "aarch64"
RAIZ = ["qemu-system-aarch64-headless", "qemu-utils"]
BINARIOS = {"qemu-system-aarch64": "libqemu_system_aarch64.so", "qemu-img": "libqemu_img.so"}
# pacotes que não trazem nada útil para rodar o QEMU dentro do app
IGNORAR = {"termux-tools", "termux-exec", "termux-keyring", "termux-licenses", "dash", "bash",
           "coreutils", "command-not-found", "ca-certificates", "resolv-conf", "libandroid-support-static"}
# bibliotecas que o próprio Android fornece
SISTEMA = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so", "libEGL.so",
           "libGLESv2.so", "libvulkan.so", "libnativewindow.so", "libmediandk.so", "libOpenSLES.so"}
FIRMWARE = ["edk2-aarch64-code.fd", "edk2-arm-vars.fd", "efi-virtio.rom"]


def baixar(url, destino=None):
    with urllib.request.urlopen(url, timeout=120) as r:
        dados = r.read()
    if destino:
        with open(destino, "wb") as f:
            f.write(dados)
    return dados


def indice():
    texto = baixar(f"{REPO}/dists/stable/main/binary-{ARCH}/Packages").decode()
    pacotes = {}
    for bloco in texto.split("\n\n"):
        campos = {}
        for linha in bloco.splitlines():
            m = re.match(r"^([\w-]+):\s*(.*)$", linha)
            if m:
                campos[m.group(1)] = m.group(2)
        if "Package" in campos:
            pacotes[campos["Package"]] = campos
    # "Provides" (ex.: libc++ provê libc++_shared)
    provedores = {}
    for nome, c in pacotes.items():
        for p in filter(None, (x.strip().split(" ")[0] for x in c.get("Provides", "").split(","))):
            provedores.setdefault(p, nome)
    return pacotes, provedores


def resolver(pacotes, provedores):
    vistos, fila = [], list(RAIZ)
    while fila:
        p = fila.pop(0)
        p = p if p in pacotes else provedores.get(p, p)
        if p in vistos or p in IGNORAR:
            continue
        if p not in pacotes:
            raise SystemExit(f"pacote não encontrado no índice do Termux: {p}")
        vistos.append(p)
        for dep in pacotes[p].get("Depends", "").split(","):
            alternativa = dep.split("|")[0].strip()
            nome = alternativa.split(" ")[0].split("(")[0].strip()
            if nome:
                fila.append(nome)
    return vistos


def elf(caminho):
    with open(caminho, "rb") as f:
        return f.read(4) == b"\x7fELF"


def dinamico(caminho):
    out = subprocess.run(["readelf", "-d", caminho], capture_output=True, text=True).stdout
    needed = re.findall(r"\(NEEDED\).*\[(.+?)\]", out)
    soname = re.findall(r"\(SONAME\).*\[(.+?)\]", out)
    return needed, (soname[0] if soname else None)


def nome_android(soname):
    """libfoo.so.1.2 -> libfoo_1_2.so ; libfoo-2.0.so -> libfoo-2.0.so (já serve)."""
    if re.fullmatch(r"lib[\w.+-]*\.so", soname):
        return soname
    base, _, versao = soname.partition(".so")
    base = base if base.startswith("lib") else "lib" + base
    return f"{base}_{versao.strip('.').replace('.', '_')}.so"


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    saida = os.path.abspath(sys.argv[1])
    libs_dir = os.path.join(saida, "jniLibs", "arm64-v8a")
    fw_dir = os.path.join(saida, "assets", "qemu")
    for d in (libs_dir, fw_dir):
        shutil.rmtree(d, ignore_errors=True)
        os.makedirs(d)

    pacotes, provedores = indice()
    lista = resolver(pacotes, provedores)
    print(f"{len(lista)} pacotes:", " ".join(lista))

    tmp = tempfile.mkdtemp(prefix="qemu-termux-")
    raiz = os.path.join(tmp, "raiz")
    os.makedirs(raiz)
    versoes = []
    for p in lista:
        deb = os.path.join(tmp, p + ".deb")
        baixar(f"{REPO}/{pacotes[p]['Filename']}", deb)
        subprocess.run(["dpkg-deb", "-x", deb, raiz], check=True)
        versoes.append(f"{p} {pacotes[p].get('Version', '?')}")
    usr = os.path.join(raiz, "data/data/com.termux/files/usr")

    # 1. bibliotecas: arquivos reais (sem symlink), indexados pelo SONAME
    por_soname = {}
    for dirpath, _, arquivos in os.walk(os.path.join(usr, "lib")):
        for a in arquivos:
            c = os.path.join(dirpath, a)
            if ".so" in a and not os.path.islink(c) and elf(c):
                _, soname = dinamico(c)
                por_soname.setdefault(soname or a, c)

    # 2. só o que os binários usam (fechamento transitivo)
    renomear = {}
    pendentes = [os.path.join(usr, "bin", b) for b in BINARIOS]
    usados, faltando = {}, set()
    while pendentes:
        c = pendentes.pop()
        needed, _ = dinamico(c)
        for n in needed:
            if n in SISTEMA or n in usados:
                continue
            if n in por_soname:
                usados[n] = por_soname[n]
                pendentes.append(por_soname[n])
            else:
                faltando.add(n)
    if faltando:
        raise SystemExit(f"dependências sem dono: {sorted(faltando)}")
    for soname in usados:
        renomear[soname] = nome_android(soname)
    if len(set(renomear.values())) != len(renomear):
        raise SystemExit("colisão de nomes ao renomear as bibliotecas")

    # 3. copiar, renomear e corrigir SONAME/NEEDED
    def copiar(origem, novo):
        destino = os.path.join(libs_dir, novo)
        shutil.copy2(origem, destino)
        os.chmod(destino, 0o755)
        needed, soname = dinamico(destino)
        args = []
        for n in needed:
            if n in renomear and renomear[n] != n:
                args += ["--replace-needed", n, renomear[n]]
        if args:
            subprocess.run(["patchelf", *args, destino], check=True)
        if soname and soname in renomear and renomear[soname] != soname:
            subprocess.run(["patchelf", "--set-soname", renomear[soname], destino], check=True)
        subprocess.run(["patchelf", "--remove-rpath", destino], check=True)

    for b, novo in BINARIOS.items():
        copiar(os.path.join(usr, "bin", b), novo)
    for soname, origem in usados.items():
        copiar(origem, renomear[soname])

    # 4. conferir: todo NEEDED existe no pacote ou é do sistema
    presentes = set(os.listdir(libs_dir))
    erros = []
    for a in sorted(presentes):
        for n in dinamico(os.path.join(libs_dir, a))[0]:
            if n not in presentes and n not in SISTEMA:
                erros.append(f"{a} -> {n}")
    if erros:
        raise SystemExit("NEEDED sem biblioteca:\n" + "\n".join(erros))

    # 5. firmware UEFI
    share = os.path.join(usr, "share", "qemu")
    for fw in FIRMWARE:
        achados = [os.path.join(d, f) for d, _, fs in os.walk(share) for f in fs if f in (fw, fw + ".bz2")]
        if not achados:
            raise SystemExit(f"firmware não encontrado: {fw} (em {share})")
        origem = achados[0]
        if origem.endswith(".bz2"):
            subprocess.run(["bunzip2", "-k", origem], check=True)
            origem = origem[:-4]
        shutil.copy2(origem, os.path.join(fw_dir, fw))

    with open(os.path.join(saida, "assets", "qemu", "VERSOES.txt"), "w") as f:
        f.write("QEMU e bibliotecas do repositório Termux (código-fonte: https://github.com/termux/termux-packages)\n")
        f.write("\n".join(versoes) + "\n")

    total = sum(os.path.getsize(os.path.join(libs_dir, a)) for a in presentes)
    print(f"{len(presentes)} arquivos em jniLibs ({total / 1048576:.1f} MB):")
    for a in sorted(presentes):
        print(f"  {a}  {os.path.getsize(os.path.join(libs_dir, a)) / 1048576:.1f} MB")
    print("firmware:", ", ".join(sorted(os.listdir(fw_dir))))


if __name__ == "__main__":
    main()
