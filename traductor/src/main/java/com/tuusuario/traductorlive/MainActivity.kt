package com.tuusuario.traductorlive

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/**
 * Diseño Stitch «Neon Nocturne»: futurista oscuro casi negro azulado,
 * acentos morados/cian y mascota IA amigable.
 */
class MainActivity : Activity() {

    private lateinit var tokenField: EditText
    private lateinit var idiomaSpinner: Spinner
    private val idiomas = listOf("auto" to "Automático", "zh" to "Mandarín", "en" to "Inglés")

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun degradado(colores: IntArray, radio: Float, borde: Int? = null): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, colores).apply {
            cornerRadius = radio
            if (borde != null) setStroke(dp(2), borde)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fondo = Color.parseColor("#070812")
        val morado = Color.parseColor("#7C3AED")
        val cian = Color.parseColor("#22D3EE")
        val tarjeta = Color.parseColor("#12122B")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(fondo)
            setPadding(dp(24), dp(36), dp(24), dp(24))
        }

        // Mascota IA en círculo con degradado morado-cian.
        root.addView(TextView(this).apply {
            text = "🤖"
            textSize = 64f
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(morado, cian)
            ).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(3), cian)
            }
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(140))
        })

        root.addView(TextView(this).apply {
            text = "Traductor LIVE"
            textSize = 30f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(4))
        })

        // Chip de estado.
        root.addView(TextView(this).apply {
            text = "● Asistente IA listo"
            textSize = 14f
            setTextColor(cian)
            gravity = Gravity.CENTER
            background = degradado(intArrayOf(tarjeta, tarjeta), dp(20).toFloat(), cian)
            setPadding(dp(16), dp(6), dp(16), dp(6))
        })

        root.addView(TextView(this).apply {
            text = "Subtítulos en español sobre TikTok LIVE. La mascota flota como burbuja de chat: arrástrala por la pantalla y toca para pausar o cerrar. Traduce tu Space gratis de Hugging Face, sin pagar."
            textSize = 15f
            setTextColor(Color.parseColor("#C7C9E8"))
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(20))
        })

        root.addView(TextView(this).apply {
            text = "Idioma del LIVE  ·  Salida: Español"
            setTextColor(cian)
            textSize = 14f
        })
        idiomaSpinner = Spinner(this).apply {
            adapter = object : ArrayAdapter<String>(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                idiomas.map { it.second }
            ) {
                override fun getView(pos: Int, convert: View?, parent: ViewGroup): View {
                    val v = super.getView(pos, convert, parent)
                    (v as? TextView)?.setTextColor(Color.WHITE)
                    return v
                }
            }
            setSelection(idiomas.indexOfFirst { it.first == Prefs.idioma(this@MainActivity) }.coerceAtLeast(0))
            background = degradado(intArrayOf(tarjeta, tarjeta), dp(14).toFloat(), morado)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            ).apply { setMargins(0, dp(8), 0, dp(16)) }
        }
        root.addView(idiomaSpinner)

        root.addView(Button(this).apply {
            text = "Activar subtítulos"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = degradado(intArrayOf(morado, Color.parseColor("#2563EB")), dp(18).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(64)
            )
            setOnClickListener { activar() }
        })

        root.addView(Button(this).apply {
            text = "Detener"
            setTextColor(cian)
            background = degradado(intArrayOf(tarjeta, tarjeta), dp(18).toFloat(), cian)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { setMargins(0, dp(12), 0, dp(20)) }
            setOnClickListener {
                stopService(Intent(this@MainActivity, SubtitulosService::class.java))
                Toast.makeText(this@MainActivity, "Subtítulos detenidos", Toast.LENGTH_SHORT).show()
            }
        })

        root.addView(TextView(this).apply {
            text = "Token de Hugging Face (opcional)"
            setTextColor(cian)
            textSize = 14f
        })
        tokenField = EditText(this).apply {
            hint = "hf_... (solo si tu Space deja de ser público)"
            setHintTextColor(Color.parseColor("#8B8FC7"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.token(this@MainActivity))
            background = degradado(intArrayOf(tarjeta, tarjeta), dp(14).toFloat(), morado)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(8), 0, dp(16)) }
        }
        root.addView(tokenField)

        root.addView(TextView(this).apply {
            text = "Al activar te pedirá: 1) mostrar sobre otras apps y 2) capturar el audio (Android lo llama «compartir pantalla», pero solo se usa el audio). Después abre TikTok y entra al LIVE. El subtítulo tarda unos segundos."
            textSize = 13f
            setTextColor(Color.parseColor("#8B8FC7"))
            gravity = Gravity.CENTER
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(fondo)
            addView(root)
        })
    }

    private fun activar() {
        // Token opcional: el Space público no lo necesita.
        Prefs.saveToken(this, tokenField.text.toString())
        Prefs.saveIdioma(this, idiomas[idiomaSpinner.selectedItemPosition].first)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Activa «Mostrar sobre otras apps» y vuelve a tocar Activar", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), 20)
    }

    @Deprecated("API clásica, suficiente para esta app")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 20) {
            if (resultCode == RESULT_OK && data != null) {
                val intent = Intent(this, SubtitulosService::class.java).apply {
                    putExtra(SubtitulosService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(SubtitulosService.EXTRA_DATA, data)
                }
                startForegroundService(intent)
                Toast.makeText(this, "Subtítulos activados. Abre TikTok.", Toast.LENGTH_LONG).show()
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "Sin permiso de captura no se puede escuchar el LIVE", Toast.LENGTH_LONG).show()
            }
        }
    }
}
