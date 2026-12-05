# Plan Probe

Plan Probe é uma bancada de inspeção de catálogo do Google Play Billing. O app
lista os aplicativos instalados que declaram a permissão
`com.android.vending.BILLING`, extrai candidatos de product IDs do APK e injeta
um cliente Billing via Frida no processo do app alvo. O Play responde com os
`ProductDetails` elegíveis para a conta, região e instalação; a tela mostra
produtos, planos base, ofertas, fases de preço e trials que a interface do app
alvo pode não exibir.

O Plan Probe não tem uma API de "listar todos os produtos": essa chamada não
existe no Play Billing. O resultado combina três fontes:

1. IDs estáticos encontrados no DEX, em `global-metadata.dat` do Unity e em
   assets de texto.
2. IDs capturados em runtime pelo hook passivo no `IInAppBillingService`.
3. IDs que você adicionar manualmente na folha do app.

A disponibilidade final é sempre a que o Google Play devolveu. O app não altera
o catálogo do Play nem cria direito de compra no servidor.

---

## Estado

- Pacote: `com.kilocode.planprobe`
- Versão: `1.0.0` (`versionCode` 10)
- Android mínimo: 8.0 (API 26), alvo API 36
- Build: `javac` + `d8` + `aapt2` + `zipalign` + `apksigner`, sem Gradle
- Host: Linux/macOS (`build.sh`) e Windows (`build.ps1`)
- Interface: UI nativa, tema escuro, radar animado, cartões, bottom sheets e
  histórico de logs. Sem AndroidX.
- Bridge: Python 3.11+, ADB e Frida (API Python ou CLI).

Build validado no Linux com Android SDK build-tools 36/37 e `android-36`. O APK
foi instalado e aberto em um Android físico (API 34) e no Waydroid (Android 13,
x86_64).

---

## Como funciona

```
┌─────────────────────────────┐        logcat REQUEST:<base64>        ┌──────────────────────────┐
│ Plan Probe (Android)        │ ────────────────────────────────────► │ planprobe-bridge.py       │
│  • lista apps com BILLING   │                                       │  • adb + root             │
│  • extrai IDs do APK        │                                       │  • frida-server           │
│  • mostra diagnóstico       │ ◄──────────────────────────────────── │  • injeta script Frida    │
│  • salva dumps e logs       │   broadcast LIVE_RESULT + JSON        │  • encaminha resultado    │
└─────────────────────────────┘                                       └────────────┬─────────────┘
                                                                                   │ attach/load
                                                                                   ▼
                                                                       ┌──────────────────────────┐
                                                                       │ app alvo (processo)      │
                                                                       │  DexClassLoader isolado  │
                                                                       │  BillingClient 6.2.1     │
                                                                       │  queryProductDetailsAsync│
                                                                       └──────────────────────────┘
```

1. O app envia a requisição pelo logcat (`REQUEST:` + JSON em base64 URL-safe).
2. O bridge lê o logcat, encontra o PID do pacote e anexa o Frida.
3. O script carrega o módulo Billing em um `DexClassLoader` isolado, conecta ao
   Play e consulta os IDs em lotes de 20 (`subs`; depois `inapp` para o que não
   retornou).
4. O resultado volta por `send()` (API Python) e/ou broadcast para o
   `LiveResultReceiver`. O app reabre e mostra a folha de planos.

O loader isolado usa o *boot class loader* como pai. Isso evita o erro clássico
`Cast from QueryProductDetailsParams$Product$Builder ... isn't possible`, que
acontece quando o script mistura as classes Billing do app alvo com as classes
do módulo injetado.

---

## Requisitos

### Dispositivo

- Android 8.0+ com depuração USB (ou ADB por rede).
- Root ativo (Magisk, KernelSU, APatch ou build depurável de emulador) para
  iniciar o `frida-server`.
- `frida-server` da mesma versão do Frida do host, na ABI do dispositivo.
- `module.apk` com o cliente Billing (o repositório gera a partir de
  `libs/classes.jar`).

O bridge tenta iniciar o `frida-server` com `su`, depois com `adb root` (comum
em emuladores) e por último direto no shell. Se o binário não estiver no
dispositivo, ele envia automaticamente um arquivo local
`host/frida-server-<abi>` ou o caminho passado em `--frida-binary`.

### Host

- JDK 17+ (`javac`, `jar`, `keytool`).
- Android SDK com `build-tools` e `platforms/android-36` (ou 34/35).
- Python 3.11+.
- `adb` no `PATH`.
- Frida: `pip install -r host/requirements.txt` (API Python) ou apenas
  `frida-tools` para o modo CLI.

---

## Build

### Linux / macOS

```bash
./build.sh
# ou, para instalar no dispositivo conectado:
./build.sh install
```

Saídas:

- `build/plan-probe.apk` — app assinado com a debug keystore.
- `build/module.apk` — módulo Billing enviado pelo bridge.

### Windows

```powershell
.\build.ps1
# instalar:
.\build.ps1 -Install
```

Se o PowerShell bloquear o script:

```powershell
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

O script detecta `ANDROID_HOME`, `ANDROID_SDK_ROOT` ou
`%LOCALAPPDATA%\Android\Sdk`. Para escolher outra build-tools:

```powershell
$env:BT_VERSION = "36.0.0"
.\build.ps1
```

### Somente o módulo

```bash
./tools/build-module.sh
```

```powershell
.\tools\build-module.ps1
```

O módulo é um APK sem manifesto, contendo apenas `classes.dex`, carregado pelo
`DexClassLoader` do Frida. Ele não é instalado no sistema.

---

## Instalação e primeiro uso

```bash
adb install -r build/plan-probe.apk
adb shell am start -n com.kilocode.planprobe/.ScannerActivity
```

O cartão **Root & Frida** mostra, em tempo real:

- **Root**: `CONCEDIDO`, `SU PRESENTE`, `AUSENTE` ou `INDEFINIDO`, com o
  gerenciador detectado (Magisk/KernelSU/APatch).
- **Frida**: `ONLINE`, `PARADO` ou `AUSENTE`, com processo, porta e caminho.
- **Dispositivo**: fabricante/modelo, Android, API, ABI e se é físico ou
  emulador (Waydroid, AVD, Genymotion, BlueStacks, Redroid, LDPlayer, etc.).
- **Apps carregados**: quantidade de apps com Billing e barra proporcional ao
  total de apps visíveis.

Toque no cartão para abrir o diagnóstico completo. Ali você pode testar root
(`su -c id`), iniciar o `frida-server`, copiar o relatório e abrir o histórico de
logs.

### Conceder root

Em Magisk/KernelSU/APatch, aprove o pedido do Plan Probe. Se o cartão ainda
mostrar `AUSENTE`, confira se o gerenciador está ativo e se a política de root
não está restringindo apps recém-instalados. O botão **Testar root** dispara o
pedido novamente.

### Iniciar o bridge

Com o dispositivo conectado:

```bash
# checar tudo antes de abrir o app
python3 host/planprobe-bridge.py --device auto --probe

# executar
python3 host/planprobe-bridge.py --device auto
```

`--device auto` escolhe o primeiro dispositivo online, preferindo USB. Para
Waydroid:

```bash
adb connect 192.168.240.112:5555
python3 host/planprobe-bridge.py --device 192.168.240.112:5555
```

Outros emuladores:

- **AVD**: o emulador já aparece no `adb devices`; use `--device auto`.
- **Genymotion**: habilite ADB e use `--device <serial>`.
- **BlueStacks / LDPlayer / MuMu**: habilite depuração ADB nas preferências e
  conecte em `127.0.0.1:<porta>`.
- **Redroid**: `adb connect <ip>:5555`.
- **Celular físico**: USB com depuração autorizada; o bridge usa `su` para
  iniciar o `frida-server`.

O bridge também aceita:

```text
--out-dir DIR        salva cada resultado em JSON no host
--log-file ARQUIVO   grava o log do bridge
--timeout SEGUNDOS   timeout por consulta (padrão 90)
--module APK         módulo Billing alternativo
--frida-binary PATH  frida-server local para enviar ao dispositivo
--verbose            log detalhado
--list-devices       lista dispositivos ADB
--no-connect         não tenta adb connect em IPs
```

### Baixar o frida-server certo

```bash
python3 tools/fetch-frida-server.py --device auto
```

O script lê a ABI do dispositivo, baixa o asset oficial
`frida-server-<versão>-android-<arch>.xz` do GitHub e grava
`host/frida-server-<abi>`. O bridge envia esse arquivo na próxima execução.

---

## Usando o app

1. O app abre já no filtro **Billing**.
2. Use a busca para filtrar por nome ou pacote.
3. Filtros:
   - **Billing**: somente apps que declaram a permissão de Billing.
   - **Todos**: todos os apps com launcher ou Billing.
   - **Salvos**: pacotes com dump salvo.
4. Toque em um app. O Plan Probe lê o APK na hora (ou usa o cache
   `pacote@versionCode`) e abre a folha.
5. Revise os IDs estáticos. Ative **Captura passiva** para pescar IDs que o app
   consulta em runtime. Ative **Incluir compras únicas (inapp)** para tentar os
   IDs não retornados como assinatura.
6. Toque em **Consultar ao vivo**. O app alvo é aberto, o bridge injeta e o
   Plan Probe volta com o resultado.
7. Na folha de planos:
   - produtos, IDs, tipo (`subs`/`inapp`) e descrição;
   - ofertas com `basePlanId`, `offerId`, tags e fases de preço;
   - selo **TRIAL** quando a primeira fase é gratuita e a seguinte é paga;
   - **Abrir** inicia o checkout normal do Google Play para aquela oferta;
   - **Consultar capturados** reexecuta a consulta com os IDs que o app alvo
     emitiu em runtime, fechando o ciclo da captura passiva;
   - **copiar resumo** e **copiar json**;
   - detalhes técnicos com IDs capturados e sem retorno.

Dumps ficam em `SharedPreferences` (`live-results`), um por pacote. O botão
**Salvos** lista, reabre e limpa. Um toque longo em qualquer linha copia o nome
do pacote.

### Logs

O histórico fica em `files/planprobe.log`, com limite de 256 KiB e 600 linhas.
Eventos registrados: início, varredura, cache, requisições, resultados,
diagnóstico, root/Frida e erros do receiver. O diagnóstico permite copiar o
relatório completo com o log anexado.

---

## Estratégia de descoberta de IDs

O scanner é conservador para não inundar o Play com lixo:

- Lê `classes*.dex` (até 64 MiB por entrada), `global-metadata.dat` do Unity e
  assets de texto pequenos.
- Pontua candidatos por separadores, termos de produto (`sub`, `plan`, `pro`,
  `trial`, `monthly`, `annual`, ...), tokens numéricos e origem em asset.
- Rejeita termos claramente internos (`activity`, `billing`, `response`,
  `confirmation`, `execution`, ...), versões e pacotes de framework.
- Injeta os IDs conhecidos do Google One quando o pacote é
  `com.google.android.apps.subscriptions.red`.
- No runtime, o hook passivo observa `BinderProxy.transact` no
  `IInAppBillingService` e construtores de `JSONObject`, capturando IDs que o
  app consulta ou recebe do servidor.

Se um app monta IDs por remote config ou ofusca tudo, adicione os IDs
manualmente. A consulta aceita até 100 IDs por vez.

---

## Diagnóstico e root

Estados de root:

| Estado | Significado |
| --- | --- |
| `CONCEDIDO` | `su -c id` retornou `uid=0` |
| `SU PRESENTE` | binário `su` ou build depurável, mas sem confirmação |
| `AUSENTE` | nenhum `su` acessível; se houver gerenciador, ele está instalado mas não concedeu root |
| `INDEFINIDO` | a checagem não concluiu |

Estados de Frida:

| Estado | Significado |
| --- | --- |
| `ONLINE` | processo `frida-server` ativo e/ou porta 27042/27043 aberta |
| `PARADO` | binário existe, serviço não iniciou |
| `AUSENTE` | binário não encontrado |
| `INDEFINIDO` | checagem incompleta |

O app tenta portas 27042 e 27043 em `127.0.0.1`. O bridge encaminha
`tcp:27043 -> tcp:27042` via ADB.

---

## Solução de problemas

**`Cast from QueryProductDetailsParams$Product$Builder ... isn't possible`**

Corrigido no template atual: o módulo é carregado com
`Java.ClassFactory.get(loader)` e o loader usa o boot class loader como pai, de
modo que todas as classes Billing vêm do módulo, não do app. Se voltar a
aparecer, confirme que `build/module.apk` e `host/query-live.template.js` são da
mesma versão do repositório e que o bridge não está usando um template antigo.

**Nenhum produto retornado**

- O Play só devolve ofertas elegíveis para a conta/região/instalação.
- Muitos apps montam IDs em runtime: ative **Captura passiva**, navegue pela
  loja do app alvo e consulte de novo.
- Tente marcar/desmarcar **Incluir compras únicas (inapp)**.
- Confira `responseCode` e `batchErrors` no resultado; `code=3` costuma ser
  produto inexistente para aquela conta.
- O app alvo pode ter cache de catálogo; abra a tela de planos dele uma vez.

**Frida não inicia**

```bash
python3 host/planprobe-bridge.py --device <serial> --probe
adb shell su -c '/data/local/tmp/frida-server -D'
adb shell pidof frida-server
```

Verifique ABI (`getprop ro.product.cpu.abi`), permissão de execução e se o
gerenciador de root autorizou o shell. Em emuladores, `adb root` costuma
resolver.

**`frida-server` não encontrado no dispositivo**

```bash
python3 tools/fetch-frida-server.py --device auto
# ou
python3 host/planprobe-bridge.py --device auto --frida-binary /caminho/frida-server
```

**Dispositivo não aparece**

```bash
adb devices -l
adb kill-server
adb start-server
```

Em Waydroid, confirme `waydroid status` e `adb connect 192.168.240.112:5555`.

**Lista de apps vazia no Android 11+**

O app declara `QUERY_ALL_PACKAGES`. Se o sistema bloquear a visibilidade, o
filtro **Todos** também fica vazio; verifique a política do fabricante.

**Build no Windows**

- `javac`/`keytool` precisam estar no `PATH` ou em `JAVA_HOME`.
- `apksigner.bat` imprime avisos de `--enable-native-access` em JDKs novos; são
  avisos, não falha.
- Se `zipalign` não for encontrado, ajuste `BT_VERSION`.

---

## Estrutura

```
AndroidManifest.xml            manifesto, tema, ícone, permissões
build.sh                       build Linux/macOS
build.ps1                      build Windows
res/                           tema, cores e ícone adaptativo
src/com/kilocode/planprobe/
  ScannerActivity.java         tela principal, lista, folhas e resultados
  BillingScanner.java          extração de IDs do APK e cache serializável
  DeviceDiagnostics.java       root, Frida, dispositivo, iniciar serviço
  LogStore.java                log ring buffer em arquivo
  LiveResultReceiver.java      recebe o JSON do Frida/bridge
  ui/Ui.java                   tokens visuais, drawables e tipografia
  ui/ProbeLogoView.java        radar animado
  ui/Sheet.java                bottom sheet nativo com animação
host/
  planprobe-bridge.py          bridge ADB + Frida
  query-live.template.js       payload injetado no processo alvo
  requirements.txt             dependências Python
libs/classes.jar               Google Play Billing 6.2.1 (módulo)
tools/
  build-module.sh/.ps1         gera build/module.apk
  fetch-frida-server.py        baixa o frida-server da ABI do dispositivo
```

---

## Limitações técnicas

- A consulta é somente leitura; **Abrir** é o único caminho que inicia o
  checkout normal do Play.
- O resultado reflete a resposta do Play para a conta e a região no momento da
  consulta. Ofertas podem desaparecer, expirar ou exigir elegibilidade.
- O módulo Billing embutido é 6.2.1. Apps que usam recursos exclusivos de
  versões futuras podem precisar de um `libs/classes.jar` mais novo; o bridge
  aceita `--module` para testar outro módulo.
- O hook passivo depende de `BinderProxy.transact` e `JSONObject`; apps com
  transporte nativo ou criptografia própria podem não expor IDs por esse
  caminho.
- Em dispositivos sem root, o app ainda lista e analisa APKs, mas não inicia o
  `frida-server`.

[discord.gg/codenexus](discord.gg/codenexus)
