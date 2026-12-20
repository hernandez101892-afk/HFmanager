package com.tuusuario.traductorlive

import android.content.Context

object Prefs {
    private const val NAME = "traductor_live"
    fun token(c: Context): String =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString("hf_token", "") ?: ""
    fun saveToken(c: Context, v: String) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString("hf_token", v.trim()).apply()
    // "auto", "zh" o "en"
    fun idioma(c: Context): String =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString("idioma", "auto") ?: "auto"
    fun saveIdioma(c: Context, v: String) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString("idioma", v).apply()
}
