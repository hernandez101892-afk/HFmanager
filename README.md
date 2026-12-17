# HFmanager

App Android (Kotlin) para subir películas a Hugging Face (LFS) e Internet Archive,
con bot de Telegram en segundo plano, metadatos de TMDB, lista M3U y reproductor
web HacheTV (`index.html`).

## Configuración

Las credenciales se guardan solo en el teléfono, en Ajustes de la app
(preferencias cifradas): token de Hugging Face, token y chat de Telegram,
llaves de Internet Archive y llave de API de TMDB. Ninguna llave va en el código.

## Estructura

- `app/` — app Android (Compose): ajustes, monitor de subidas y servicio del bot.
- `index.html` — reproductor web HacheTV.
