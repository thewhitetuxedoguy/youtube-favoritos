# YouTube Favoritos

App Android (Kotlin + Compose) para acompanhar canais favoritos do YouTube, com player próprio.
Os links dos vídeos vêm do [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor), com o
[yt-dlp](https://github.com/yt-dlp/yt-dlp) de reserva.

## Atualização automática

- Todo dia o GitHub Actions (`.github/workflows/compilar.yml`) olha se saiu versão nova do NewPipeExtractor.
  Se saiu, muda `app/versao.properties`, compila o APK assinado e publica uma Release.
  Se não compilar, abre uma issue e não publica nada.
- Quando chega na `main` um `versionName` novo em `app/versao.properties`, ele compila e publica também.
- O app instalado procura a última Release uma vez por dia (Wi-Fi), confere se o APK tem a mesma
  assinatura e se instala sozinho. Dá para desligar em Configurações > Sistema > Atualização do app.

## Assinatura

A chave fica fora do repositório. No GitHub ela está nos segredos do Actions:
`YTFAV_KEYSTORE_B64` (arquivo .jks em base64), `YTFAV_STORE_PASSWORD`, `YTFAV_KEY_ALIAS`,
`YTFAV_KEY_PASSWORD`. O workflow confere se o APK saiu com o certificado certo.
Para compilar em casa, deixe `assinatura/keystore.properties` e o `.jks` numa pasta `assinatura/`
ao lado da pasta do projeto, crie `local.properties` com `sdk.dir=...` e rode `gradle assembleRelease`
(Gradle 8.14, JDK 17+, Android SDK 36).

## Licença

GPL-3.0, a mesma do NewPipeExtractor. Ícones desenhados para este app.
