# JNI de whisper.cpp: los nombres de WhisperLib y sus métodos nativos son
# el contrato con cpp/jni.c; si R8 los ofusca, la app truena al cargar.
-keep class com.tuusuario.traductorlive.WhisperLib { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
# ML Kit Translate: en la 2.0 con R8 tronaba con NPE interno ofuscado
# ('ti0 al.c' null en com.google.mlkit.nl.translate.internal...).
# La 2.1 compila sin minify; estas reglas quedan por si se reactiva.
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.** { *; }
-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod
