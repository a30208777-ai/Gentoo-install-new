# Gentoo Sob Demanda (GSD)

Sistema operacional live que **só instala o Gentoo mais recente** e vai instalando
(binário oficial quando existe, compilando quando não) **conforme o usuário usa**.

## Linux mod (a ISO que o APK e a Release usam a partir da 2026.12.15)

A ISO liga um **Linux mod**: Debian mínimo (13 "trixie") ao vivo, com uma área de trabalho
**leve** (LXDE: openbox + lxpanel + pcmanfm). O Gentoo **não liga no boot**.

| Onde | O quê |
|---|---|
| `/` | o Linux mod (Debian) |
| `/linux-mod` | todos os arquivos do GSD: botões, `/opt/gsd` (`/opt/gsd` aponta para `/linux-mod/gsd`), dados |
| `/GENTOO` | o Gentoo sob demanda |

Botões (na área de trabalho e na barra):

- **Instalar o Gentoo**: instala o Gentoo num disco e o computador **passa a ligar nele**.
  No APK só existe um disco (o de dados): o Linux mod avisa, reinicia sem usar o disco e a instalação abre sozinha.
- **Gentoo sob demanda**: baixa o stage3 mais recente (assinatura conferida) para `/GENTOO`
  **sem mexer no boot**. Os arquivos ficam guardados lá; o **CMD** passa a usar o Gentoo.
- **Navegador (Firefox)**, **CMD** (terminal; entra no Gentoo com `[GENTOO]` no prompt, `exit` volta),
  **Configurações** (teclado, idioma, fuso, internet, tela, aparência, placa de vídeo, programas, disco)
  e **Internet** (estado da conexão + redes do NetworkManager).

**Disco de dados:** na máquina virtual (APK/start.py), um disco **totalmente vazio** é formatado
sozinho (`GSD-DADOS`); num PC nada é formatado sem o rótulo. Nele ficam, valendo nos 2 sistemas:
a **pasta do usuário** (`/home`), as **configurações** (idioma, fuso, teclado, redes) e a
**lista de programas instalados** (os do Debian voltam sozinhos a cada boot; os do Gentoo ficam em `/GENTOO`).

**Placa de vídeo:** o `gsd-placa` escreve a placa no `xorg.conf.d` (virtio-gpu > outra placa DRM >
framebuffer > placa falsa), porque o X sozinho podia escolher a ramfb e a tela ficava onde ninguém vê.

Gerar: `sudo ./linux-mod/construir-iso.sh [pasta]` (Debian/Ubuntu com `debootstrap`; ~12 min, ISO de ~550 MB).
No GitHub: workflow **Gerar ISO do Linux mod**.

## Como funciona (ISO antiga do Gentoo live, `iso/`)

1. **Dá boot pelo pendrive** → área de trabalho XFCE leve (Gentoo live).
2. **A instalação abre sozinha** (e fica o ícone "Instalar o Gentoo" na área de trabalho):
   escolhe o disco, usuário e senha. O GSD baixa o **stage3 mais recente** do espelho oficial,
   confere a assinatura do Gentoo e instala só a base (kernel, XFCE, rede, GRUB). OpenRC + binpkgs oficiais.
3. **No Gentoo instalado**, a instalação sob demanda fica **sempre ligada**: qualquer programa
   que você tentar abrir e ainda não existe é instalado na hora e depois abre:
   - no terminal (`gimp`, `htop`, `git`...),
   - pelo Alt+F2 (caixa "Executar programa"),
   - pelos ícones do menu (Firefox, LibreOffice, GIMP, VLC, Thunderbird, VS Code).
4. **Sem espaço?** Abre a tela:
   - **Assunto:** SEM ESPAÇO
   - **Conteúdo:** ESTOU SEM ESPAÇO PARA COLOCAR O GENTOO {e}
     (`{e}` vira o detalhe, ex.: "(precisa 2.1 GB, livre 500 MB em /)").
     Textos e limites em `sistema/etc/gsd/gsd.conf`.
5. **Easter egg (Ctrl+8 e depois #):**
   - Aparece: "MODO DESENVOLVEDOR ATIVADO. PERA... VOCÊ NÃO É UM DEV! COMO VOCÊ TEM ACESSO A ISSO? ACHO MELHOR REMOVER."
   - O PC **reinicia no usuário "dev - desconhecido"**, onde começa o jogo **OMNIA**: uma IA que quer
     dominar o mundo e começa pelo seu PC (depois sua casa, cidade, país e o mundo).
     Você digita os comandos de defesa antes do tempo acabar.
   - Se a OMNIA chegar a 100%, só o **atalho ONEMO** salva: **Ctrl + 6 + 7 + 8 + 0 + Alt** (tudo junto).
     Apertou a tempo? O jogo continua. Não apertou? Aparece
     "VOCÊ MORREU SEM USAR O ATALHO ONEMO. VOCÊ NÃO É UM DEV.", o PC reinicia,
     volta ao seu usuário e o easter egg é desligado.
   - Apertou Ctrl+8 # de novo? "Quer jogar o jogo no seu usuário?"
     **Sim** → "Tu é louco? Não posso fazer isso, senão seus dados são perdidos." /
     **Não** → "Nada acontece...". Os dois com botão OK.
   - No live (pendrive) o jogo roda sem reiniciar, porque reiniciar apagaria tudo.
   - Todos os textos ficam em `sistema/etc/gsd/gsd.conf`.

## Arquiteturas

- **amd64** (PC/notebook Intel/AMD, UEFI e BIOS) e **arm64** (UEFI). Também roda em máquina virtual.
- Celular Android: não dá boot em outro sistema; ver "Limitações".

## Baixar (Android)

Instale o **`gsd-baixador.apk`** da [última release](../../releases/latest). O app:

- vê o processador do celular (ARM64 → `gsd-arm64.iso`, x86_64 → `gsd-amd64.iso`; 32 bits → nenhuma serve),
  a memória e o espaço livre, e recomenda a ISO certa explicando o motivo;
- baixa as partes pelo gerenciador de downloads do Android (continua com o app fechado),
  junta e confere o SHA-256;
- se faltar espaço, mostra a tela **SEM ESPAÇO**;
- no fim, salva a ISO onde você quiser (Downloads, pendrive OTG...);
- liga o Gentoo dentro do próprio app (QEMU) com uma **placa de vídeo de verdade** para o Linux
  (virtio-gpu, junto da ramfb que mostra o firmware e o GRUB): a área de trabalho liga sozinha e a
  tela vem direto da placa, sem gastar o processador do Gentoo;
- se a área de trabalho não ligar 2 minutos depois do login, o app entra pela **porta serial** e
  digita os comandos que ligam (placa falsa se precisar + lightdm);
- **salva a inicialização inteira** (memória e processador emulado, como uma hibernação) depois
  que o Gentoo termina de ligar: da próxima vez ele continua dali em segundos.

As ISOs passam de 2 GB (limite de arquivo da Release do GitHub), por isso ficam em partes
de 1,9 GB com um índice `gsd-isos.json`. Código em `android/` (Java puro, sem Gradle):
`android/testar.sh` testa a escolha; `android/construir-apk.sh` monta o APK com o SDK do Android.
O workflow `publicar.yml` publica a release e o APK.

## Rodar a ISO com o start.py (Termux ou PC)

`start.py` liga a ISO no QEMU e mostra a tela no navegador do celular, com **toque** (vira mouse)
e **teclado do Android**. Sem VNC: a tela tem duas versões, e a troca entre elas é automática.

- **Normal**: o `/opt/gsd` dentro do Gentoo tira print da tela do X (da placa de vídeo de verdade
  ou de uma **placa de vídeo falsa**, o driver `dummy`, se a máquina não mostrar imagem) e manda
  para a página/TV/APK. O driver da placa falsa é travado na versão instalada (nunca atualiza).
- **Recuperação**: o próprio QEMU tira o print (QMP `screendump`). Se o `/opt` parar de
  responder, a página troca na hora e mostra o que aconteceu; dentro do Gentoo, os apps que
  estavam pesando no processador são pausados e continuam quando o `/opt` volta.

No boot, o GRUB tem um menu gráfico (↑ ↓ e Enter): Normal, Recuperação (placa de vídeo falsa)
e Modo texto. Só usa a biblioteca padrão do Python.

```sh
pkg install python qemu-system-aarch64-headless qemu-utils   # Termux
python start.py                 # acha a gsd-arm64.iso (Downloads) ou use --iso CAMINHO / --baixar
python start.py --gravar quadros  # também salva cada frame como PNG
```

- Toque = clique · arrastar = arrastar · segurar = botão direito · dois dedos = rolar.
- ⌨ abre o teclado do Android. O texto vai como teclas físicas no layout do Gentoo
  (ABNT2 por padrão; `--teclado us` para US), então `ç`, acentos, `:` e `#` saem certos.
- A barra tem Ctrl/Alt/Shift (fixam até a próxima tecla), Esc, Tab, setas, **Ctrl+8 #** e **ONEMO**.
- Usa metade da RAM (1 a 4 GB) e até 4 núcleos; disco virtual em `~/gsd/disco.qcow2`.
- A página só escuta em 127.0.0.1 (só o próprio aparelho acessa).

## Rodar no Codespace pelo app (GitHub)

No app **Baixador GSD**, parte "Codespace (GitHub)":

1. **Conectar ao GitHub**: o app mostra um código (login pelo *device flow*); você entra no GitHub,
   cola o código e autoriza o acesso a Codespaces. Precisa do **Client ID** de um OAuth App
   (github.com/settings/developers → New OAuth App → marque *Enable Device Flow*).
2. **Ligar o Gentoo no Codespace**: o app acha (ou cria) o seu Codespace deste repositório e liga.
   A cada vez que ele liga, `.devcontainer/iniciar.sh` faz `git pull`, baixa a ISO **só se a release
   mudou** (`start.py --atualizar`) e inicia o `start.py` na porta 8090.
3. A tela abre num navegador interno do app (porta **privada**: só você, logado no GitHub, acessa).

Máquina de 2 ou 4 núcleos (a de 4 gasta a cota grátis de Codespaces 2x mais rápido).

## Gerar a ISO

Num Linux (mesma arquitetura da ISO), como root, com internet e ~25 GB livres:

```sh
sudo ./iso/construir-iso.sh            # cria build/gsd-amd64.iso (ou gsd-arm64.iso)
sudo dd if=build/gsd-amd64.iso of=/dev/sdX bs=4M status=progress   # ou use o Ventoy
```

## Estrutura

| Caminho | O que é |
|---|---|
| `sistema/usr/local/sbin/gsd-instalar-base` | instala a base do Gentoo no disco (live) |
| `sistema/usr/local/bin/gsd-ondemand` | abre o programa; se faltar, instala e abre |
| `sistema/usr/local/sbin/gsd-emerge` | ajudante root: confere espaço e roda o `emerge` |
| `sistema/usr/local/bin/gsd-atalho` | easter egg do Ctrl+8 # |
| `sistema/usr/local/lib/gsd/jogo_ia.py` | o jogo da OMNIA (Python + curses, detecta o ONEMO pelo X11) |
| `sistema/usr/local/sbin/gsd-egg-root` | reinicia no usuário dev / volta ao usuário normal |
| `sistema/usr/local/bin/gsd-jogo`, `gsd-egg-sessao` | abre o jogo na sessão do dev |
| `sistema/usr/local/bin/gsd-instalar` | abre a instalação (só no live) |
| `sistema/etc/gsd/sxhkdrc` | atalhos de teclado (sxhkd) |
| `sistema/etc/gsd/cmdmap` | mapa comando → pacote (programas comuns) |
| `sistema/etc/bash/bashrc.d/gsd.sh` | gancho "comando não encontrado" do bash |
| `iso/construir-iso.sh` | gera a ISO live a partir do stage3 mais recente |
| `linux-mod/construir-iso.sh` | gera a ISO do Linux mod (Debian leve + Gentoo em `/GENTOO`) |
| `linux-mod/raiz/linux-mod/bin/` | botões e serviços do Linux mod (`gsd-sob-demanda`, `gsd-gentoo`, `gsd-cmd`, `gsd-dados`...) |
| `tests/testar.sh` | testes (rodam em qualquer Linux, sem root) |

## Testes

```sh
bash tests/testar.sh     # inclui o jogo; o teste do ONEMO usa Xvfb se existir
```

## Limitações

- A ISO ainda não foi gerada/testada em hardware real (o ambiente de desenvolvimento
  não tinha acesso ao espelho do Gentoo). Os testes cobrem a lógica com `emerge`/`doas` falsos.
- Programas sem versão binária no binhost oficial são compilados — pode demorar.
- O easter egg reinicia o PC de verdade: o que não estiver salvo nos programas abertos se perde.
- O ONEMO precisa que o teclado aceite 6 teclas juntas; teclados baratos às vezes não aceitam.
- A instalação no disco apaga o disco escolhido inteiro (sem dual boot por enquanto).
