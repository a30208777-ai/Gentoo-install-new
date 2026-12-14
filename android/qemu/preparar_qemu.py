#!/usr/bin/env python3
"""Prepara o QEMU de um Termux já instalado (arm64) para ir dentro do APK.

O QEMU vem do Termux oficial: o preparar.sh instala os pacotes com o próprio `pkg`
dentro da imagem Docker oficial (termux/termux-docker) e passa a pasta usr/ para cá.

- pega qemu-system-aarch64 e qemu-img + as bibliotecas .so que eles usam
- renomeia tudo para lib*.so (o Android só extrai e deixa executar arquivos assim em jniLibs)
  e corrige SONAME/NEEDED com o patchelf
- copia o firmware UEFI (edk2) para assets/qemu
- confere que toda dependência (NEEDED) é atendida pelo pacote ou pelo próprio Android

Uso: preparar_qemu.py PREFIXO_TERMUX PASTA_SAIDA [VERSOES.txt]
     (cria PASTA_SAIDA/jniLibs/arm64-v8a e PASTA_SAIDA/assets/qemu)
Precisa de: python3, patchelf, readelf.
"""
import os
import re
import shutil
import subprocess
import sys

BINARIOS = {"qemu-system-aarch64": "libqemu_system_aarch64.so", "qemu-img": "libqemu_img.so"}
# bibliotecas que o próprio Android fornece
SISTEMA = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so", "libEGL.so",
           "libGLESv2.so", "libvulkan.so", "libnativewindow.so", "libmediandk.so", "libOpenSLES.so"}
FIRMWARE = ["edk2-aarch64-code.fd", "edk2-arm-vars.fd", "efi-virtio.rom"]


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
    if len(sys.argv) not in (3, 4):
        raise SystemExit(__doc__)
    usr = os.path.abspath(sys.argv[1])
    saida = os.path.abspath(sys.argv[2])
    versoes = open(sys.argv[3]).read().splitlines() if len(sys.argv) == 4 else []
    libs_dir = os.path.join(saida, "jniLibs", "arm64-v8a")
    fw_dir = os.path.join(saida, "assets", "qemu")
    for d in (libs_dir, fw_dir):
        shutil.rmtree(d, ignore_errors=True)
        os.makedirs(d)
    for b in BINARIOS:
        if not os.path.isfile(os.path.join(usr, "bin", b)):
            raise SystemExit(f"{b} não está em {usr}/bin (o pkg install funcionou?)")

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

    # mapas de teclado: a tela VNC do QEMU não liga sem keymaps/en-us
    km = os.path.join(share, "keymaps")
    if not os.path.isfile(os.path.join(km, "en-us")):
        raise SystemExit(f"keymaps/en-us não encontrado em {share}")
    shutil.copytree(km, os.path.join(fw_dir, "keymaps"))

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
