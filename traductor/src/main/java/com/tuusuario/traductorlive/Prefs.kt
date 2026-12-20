package com.tuusuario.traductorlive

import android.content.Context

object Prefs {
    private const val NAME = "traductor_live"
    const val SPACE_DEFAULT = "https://hachetv-traductorlive.hf.space"

    fun token(c: Context): String =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString("hf_token", "") ?: ""
    fun saveToken(c: Context, v: String) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString("hf_token", v.trim()).apply()

    // URL base del Space Gradio gratis (configurable por si cambia el subdominio).
    fun spaceUrl(c: Context): String =
        (c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString("space_url", SPACE_DEFAULT)
            ?: SPACE_DEFAULT).trim().trimEnd('/')
    fun saveSpaceUrl(c: Context, v: String) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString("space_url", v.trim().trimEnd('/')).apply()

    // "auto", "zh" o "en"
    fun idioma(c: Context): String =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).getString("idioma", "auto") ?: "auto"
    fun saveIdioma(c: Context, v: String) =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putString("idioma", v).apply()
}
