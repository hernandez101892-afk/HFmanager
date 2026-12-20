# Traductor LIVE (módulo :traductor)

Subtítulos flotantes en español sobre TikTok LIVE en mandarín o inglés, en el
celular, sin Termux y sin pagar suscripción: usa tu token de Hugging Face
(el mismo de HFManager) contra Inference Providers.

## Cómo se usa
1. Instala el APK `TraductorLIVE-release` (se compila junto con HFManager).
2. Pega tu token de Hugging Face. Ojo: el token necesita el permiso
   «Make calls to Inference Providers» (en huggingface.co/settings/tokens).
   Si tu token actual solo sirve para subir archivos, crea uno nuevo con ese
   permiso y úsalo aquí.
3. Elige idioma del LIVE: Automático, Mandarín o Inglés.
4. Toca «Activar subtítulos», acepta «Mostrar sobre otras apps» y el permiso
   de captura (Android dice «compartir pantalla», pero solo se usa el audio).
5. Abre TikTok, entra al LIVE y los subtítulos aparecen abajo en español.
6. Para parar: vuelve a la app y toca «Detener».

## Cómo funciona
- Captura el audio que reproduce el celular (AudioPlaybackCapture, Android 10+).
- Cada ~6 segundos manda el pedazo (WAV 16 kHz) a Whisper
  (`openai/whisper-large-v3-turbo`) vía
  `https://router.huggingface.co/hf-inference/models/...`
  (el host viejo `api-inference.huggingface.co` ya fue retirado).
- El texto se traduce con `facebook/nllb-200-distilled-600M`
  (`src_lang` zho_Hans/eng_Latn → `tgt_lang` spa_Latn); si falla, respaldo
  `Helsinki-NLP/opus-mt-zh-es` u `opus-mt-en-es`.
- Si una traducción tarda, el siguiente pedazo se salta para no atrasarse.
- Pedazos en silencio no se mandan.

## Retraso esperado
Unos 8–15 segundos detrás del LIVE (6 s de pedazo + transcripción +
traducción). La primera petición puede tardar más si el modelo está cargando
(503, se reintenta solo una vez).

## Costo
Sin suscripción, pero Inference Providers consume los créditos gratis
mensuales de tu cuenta HF; si se acaban, la API responde error y los
subtítulos se detienen hasta el siguiente mes. No se cobra nada sin método
de pago registrado.

## Integración al repo HFmanager
- Agregar `include(":traductor")` en `settings.gradle.kts`.
- Copiar la carpeta `traductor/` a la raíz del repo.
- Reemplazar `.github/workflows/android-release.yml` por la versión incluida
  (compila `:app` y `:traductor`, sube dos artefactos).
- Misma llave de firma que HFManager (secretos KEYSTORE_* ya existentes).
