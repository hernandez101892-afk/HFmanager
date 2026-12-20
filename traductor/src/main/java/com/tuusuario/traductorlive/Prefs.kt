package com.tuusuario.traductorlive

import android.content.Context

object Prefs {
    private const val NAME = "traductor_live"

    // "auto", "zh" o "en": idioma del LIVE. La salida siempre es español.
    // Ya no hay token ni Space: Whisper corre en el celular, sin cuotas.
    fun idioma(c: Context): String =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString("idioma", "auto") ?: "auto"

    fun saveIdioma(c: Context, v: String) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString("idioma", v).apply()
}
