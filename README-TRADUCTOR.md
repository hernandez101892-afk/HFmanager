# Traductor LIVE (módulo :traductor) — versión 2.0

Subtítulos flotantes en español sobre TikTok LIVE en mandarín o inglés.
**Whisper corre en el celular**: gratis, sin cuotas, sin cuentas y sin
internet después de la primera descarga. Sin Termux y sin pagar.

## Cómo se usa
1. Instala el APK `TraductorLIVE-release` (se compila junto con HFManager).
2. Toca «Descargar Whisper en el celular»: baja el modelo base multilingüe
   (57 MB) y el modelo de español de ML Kit (~30 MB), una sola vez.
   La descarga de Whisper se reanuda si se corta y se verifica con SHA-256.
3. Elige idioma del LIVE: Automático, Mandarín o Inglés.
4. Toca «Activar subtítulos», acepta «Mostrar sobre otras apps» y el permiso
   de captura (Android dice «compartir pantalla», pero solo se usa el audio).
5. Abre TikTok y entra al LIVE. La mascota burbuja muestra el subtítulo y
   también avisa si no se escucha audio, si solo hay música o si está
   traduciendo. Arrastra la mascota; toca para pausar o cerrar.

## Cómo funciona
- Captura el audio que reproduce el celular (AudioPlaybackCapture, Android 10+),
  en pedazos de 6 segundos, 16 kHz mono.
- **Puerta anti-música** (`PuertaEspectral.kt`): atenúa el sonido sostenido
  (la música de fondo) y deja las palabras, con normalización de volumen.
- **Whisper base en el equipo** (whisper.cpp v1.9.6 compilado con JNI/CMake,
  modelo `ggml-base-q5_1.bin`, 59,707,625 bytes) traduce la voz a inglés.
  El código de whisper.cpp no va en el repo: el workflow de GitHub Actions
  lo clona en la versión fijada antes de compilar.
- **ML Kit Translate offline** pasa el inglés a español en el equipo; si
  falla, se muestra el inglés.
- Si un pedazo tarda, el siguiente se salta para no acumular retraso.
- Ya no se usa el Space de Hugging Face ni tokens: la cuota ZeroGPU se
  agotaba y dejaba de traducir.
