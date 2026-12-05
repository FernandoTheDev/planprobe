# Plan Probe

O Plan Probe lista apps instalados que declaram Google Play Billing. Ao tocar
num app, ele inicia o app alvo e pede ao bridge Frida no host para carregar a
biblioteca Billing 6.2.1 no processo alvo, consultar os IDs de produto e devolver
os `ProductDetails` ao Plan Probe. A consulta é somente leitura: não abre fluxo
de compra.

O resultado ao vivo inclui produto, plano base, oferta, tags, fases de preço e
indica trial quando a resposta do Play contém uma primeira fase grátis seguida
de uma fase paga. A disponibilidade é a que o Play devolveu para aquela conta,
região e instalação.

## Build e instalação

Requisitos: JDK e Android SDK com `build-tools` e `platforms/android-36`.

```bash
./build.sh
adb install -r build/plan-probe.apk
adb shell am start -n com.kilocode.planprobe/.ScannerActivity
```

## Consulta ao vivo

O Android não permite que um app comum injete código em outro processo. O app
usa um bridge no host com Frida; o Waydroid precisa ter `frida-server` executável
em `/data/local/tmp/frida-server`, root via `su`, e o módulo Billing em
`/data/local/tmp/module.apk`.

Inicie o bridge no host antes de selecionar um app:

```bash
python3 host/planprobe-bridge.py --device 192.168.240.112:5555
```

O bridge encontra e inicia `frida-server`, encaminha a porta 27043 e aguarda
seleções da tela. No app, toque em um app com Billing. O Plan Probe extrai IDs
candidatos do DEX, abre o alvo, consulta os IDs pelo processo dele e retorna à
tela com os resultados.

O Play Billing não tem uma chamada para enumerar todos os IDs de produto de um
app. O scanner envia candidatos encontrados no APK; se o app monta IDs em runtime
ou os busca remotamente, edite a lista de IDs na tela antes de tocar em
**Consultar planos e ofertas ao vivo**. Para Google One, a lista inicial também
inclui os IDs que o exemplo em `~/google/google-trial-tool` consulta.

O bridge não chama `launchBillingFlow()` e não confirma compras.
