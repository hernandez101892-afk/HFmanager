# JNI de whisper.cpp: los nombres de WhisperLib y sus métodos nativos son
# el contrato con cpp/jni.c; si R8 los ofusca, la app truena al cargar.
-keep class com.tuusuario.traductorlive.WhisperLib { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
# ML Kit Translate trae sus propias reglas de consumidor; nada extra aquí.
