package com.tuusuario.traductorlive

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var tokenField: EditText
    private lateinit var idiomaSpinner: Spinner
    private val idiomas = listOf("auto" to "Automático", "zh" to "Mandarín", "en" to "Inglés")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = "Traductor LIVE"
            textSize = 28f
        })
        root.addView(TextView(this).apply {
            text = "Subtítulos flotantes en español sobre TikTok LIVE, usando tu token de Hugging Face (el mismo de HFManager). El audio se manda en pedazos de unos 6 segundos a Whisper y la traducción tarda unos segundos."
            textSize = 16f
            setPadding(0, 24, 0, 24)
        })

        root.addView(TextView(this).apply { text = "Token de Hugging Face" })
        tokenField = EditText(this).apply {
            hint = "hf_..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.token(this@MainActivity))
        }
        root.addView(tokenField)

        root.addView(TextView(this).apply {
            text = "Idioma del LIVE"
            setPadding(0, 24, 0, 0)
        })
        idiomaSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                idiomas.map { it.second }
            )
            setSelection(idiomas.indexOfFirst { it.first == Prefs.idioma(this@MainActivity) }.coerceAtLeast(0))
        }
        root.addView(idiomaSpinner)

        root.addView(Button(this).apply {
            text = "Activar subtítulos"
            setOnClickListener { activar() }
        })
        root.addView(Button(this).apply {
            text = "Detener"
            setOnClickListener {
                stopService(Intent(this@MainActivity, SubtitulosService::class.java))
                Toast.makeText(this@MainActivity, "Subtítulos detenidos", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(TextView(this).apply {
            text = "Al activar te pedirá: 1) mostrar sobre otras apps y 2) capturar el audio (Android lo llama «compartir pantalla», pero solo se usa el audio). Después abre TikTok y entra al LIVE."
            textSize = 14f
            setPadding(0, 24, 0, 0)
        })
        setContentView(root)
    }

    private fun activar() {
        val token = tokenField.text.toString().trim()
        if (token.isEmpty()) {
            Toast.makeText(this, "Pega primero tu token de Hugging Face", Toast.LENGTH_LONG).show()
            return
        }
        Prefs.saveToken(this, token)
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
