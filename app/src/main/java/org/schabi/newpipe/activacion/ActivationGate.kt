package org.schabi.newpipe.activacion

// ============================================================
// VYBRA YouTube (NewPipe) — Puerta de activación por código
// Mismo sistema que VYBRA música y VYBRA TV: Supabase,
// RPC validar_codigo_app con p_app = 'yt', código de 8 dígitos
// del mismo panel. Sin dependencias nuevas: HttpURLConnection
// + org.json, que ya vienen con Android.
//
// - ActivationActivity es la pantalla inicial (LAUNCHER).
// - GateKeeper revalida cada 60 s: si el código vence o se da
//   de baja desde el panel, frena el reproductor y vuelve a la
//   pantalla de activación. Corte absoluto, igual que VYBRA.
// ============================================================

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

private const val SUPABASE_URL = "https://kvthbonhaamxmfqmeemi.supabase.co"
private const val SUPABASE_ANON_KEY = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6Imt2dGhib25oYWFteG1mcW1lZW1pIiwicm9sZSI6ImFub24iLCJpYXQiOjE3OTY2MTQ3MzIsImV4cCI6MjExMjE5MDczMn0.KG6LqYx2YyLzoscX0pWrCy4I9Roi2UpaLVE_jmBF2PE"
private const val PREFS = "activacion"
private const val KEY_CODIGO = "codigo_guardado"
private const val APP_ID = "yt"
private const val SERVICIO_REPRODUCTOR = "org.schabi.newpipe.player.PlayerService"
private const val MAIN_ACTIVITY = "org.schabi.newpipe.MainActivity"
private const val REVALIDAR_CADA_MS = 60_000L

private val executor = Executors.newSingleThreadExecutor()

private fun deviceId(context: Context): String =
    Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "sin-id"

/** Nombre legible del equipo para el panel: marca, modelo y Android. */
private fun deviceNombre(): String {
    val marca = android.os.Build.MANUFACTURER?.trim().orEmpty()
    val modelo = android.os.Build.MODEL?.trim().orEmpty()
    val base = when {
        modelo.isEmpty() -> marca
        marca.isEmpty() || modelo.startsWith(marca, ignoreCase = true) -> modelo
        else -> "$marca $modelo"
    }.replaceFirstChar { it.uppercase() }
    val android = android.os.Build.VERSION.RELEASE?.trim().orEmpty()
    return if (android.isEmpty()) base else "$base · Android $android"
}

/** Devuelve: ok | no_existe | vencido | desactivado | otro_dispositivo | sin_conexion */
private fun validarCodigo(context: Context, codigo: String): String {
    return try {
        val url = URL("$SUPABASE_URL/rest/v1/rpc/validar_codigo_app")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("apikey", SUPABASE_ANON_KEY)
            setRequestProperty("Authorization", "Bearer $SUPABASE_ANON_KEY")
        }
        val body = JSONObject()
            .put("p_codigo", codigo)
            .put("p_device", deviceId(context))
            .put("p_app", APP_ID)
            .put("p_nombre", deviceNombre())
            .toString()
        conn.outputStream.use { it.write(body.toByteArray()) }
        if (conn.responseCode !in 200..299) return "sin_conexion"
        conn.inputStream.bufferedReader().readText().trim().trim('"')
    } catch (e: Exception) {
        "sin_conexion"
    }
}

private fun mensajePara(resultado: String): String = when (resultado) {
    "no_existe" -> "Ese código no existe. Revisá que esté bien escrito."
    "vencido" -> "Tu código venció. Contactanos para renovarlo."
    "desactivado" -> "Este código está desactivado. Contactanos."
    "otro_dispositivo" -> "Este código ya se usa en otro celular."
    else -> "No se pudo validar. Revisá tu conexión e intentá de nuevo."
}

private fun esRechazo(r: String): Boolean =
    r == "vencido" || r == "desactivado" || r == "otro_dispositivo" || r == "no_existe"

/** Frena el servicio de reproducción (y su notificación). */
private fun cortarReproduccion(context: Context) {
    try {
        val intent = Intent().setClassName(context, SERVICIO_REPRODUCTOR)
        context.stopService(intent)
    } catch (e: Exception) {
        // Sin freno posible: se cierra el proceso; al reabrir pide el código.
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}

/** Revalidación en vivo mientras la app está en uso. */
object GateKeeper {
    private var iniciado = false
    private val handler = Handler(Looper.getMainLooper())

    fun iniciar(app: Application) {
        if (iniciado) return
        iniciado = true
        val tick = object : Runnable {
            override fun run() {
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val guardado = prefs.getString(KEY_CODIGO, null)
                if (!guardado.isNullOrBlank()) {
                    executor.execute {
                        val r = validarCodigo(app, guardado)
                        if (esRechazo(r)) {
                            prefs.edit().remove(KEY_CODIGO).apply()
                            cortarReproduccion(app)
                            val intent = Intent().setClassName(app, "org.schabi.newpipe.activacion.ActivationActivity")
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                            app.startActivity(intent)
                        }
                    }
                }
                handler.postDelayed(this, REVALIDAR_CADA_MS)
            }
        }
        handler.postDelayed(tick, REVALIDAR_CADA_MS)
    }
}

class ActivationActivity : AppCompatActivity() {

    private lateinit var input: EditText
    private lateinit var errorView: TextView
    private lateinit var boton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        construirUi()

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val guardado = prefs.getString(KEY_CODIGO, null)
        if (!guardado.isNullOrBlank()) {
            mostrarCargando(true)
            executor.execute {
                val r = validarCodigo(this, guardado)
                runOnUiThread {
                    if (r == "ok" || r == "sin_conexion") {
                        entrar()
                    } else {
                        prefs.edit().remove(KEY_CODIGO).apply()
                        mostrarCargando(false)
                        errorView.text = mensajePara(r)
                    }
                }
            }
        }
    }

    private fun entrar() {
        GateKeeper.iniciar(application)
        val intent = Intent().setClassName(this, MAIN_ACTIVITY)
        startActivity(intent)
        finish()
    }

    private fun mostrarCargando(cargando: Boolean) {
        boton.isEnabled = !cargando
        boton.text = if (cargando) "Validando…" else "INGRESAR"
        input.isEnabled = !cargando
    }

    private fun intentar() {
        val codigo = input.text.toString().trim()
        if (codigo.length != 8) {
            errorView.text = "El código tiene 8 dígitos: completalo para ingresar."
            return
        }
        mostrarCargando(true)
        errorView.text = ""
        executor.execute {
            val r = validarCodigo(this, codigo)
            runOnUiThread {
                mostrarCargando(false)
                if (r == "ok") {
                    getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY_CODIGO, codigo).apply()
                    entrar()
                } else {
                    errorView.text = mensajePara(r)
                }
            }
        }
    }

    private fun construirUi() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(px(28), px(40), px(28), px(40))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(10, 6, 24), Color.rgb(46, 10, 82), Color.rgb(10, 6, 24))
            )
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val titulo = TextView(this).apply {
            text = "VYBRA TUBE"
            setTextColor(Color.WHITE)
            textSize = 32f
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        root.addView(titulo)

        val subtitulo = TextView(this).apply {
            text = "Ingresá tu código de acceso de 8 dígitos."
            setTextColor(Color.rgb(230, 220, 255))
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, px(10), 0, px(26))
        }
        root.addView(subtitulo)

        input = EditText(this).apply {
            hint = "Código de 8 dígitos"
            setHintTextColor(Color.rgb(150, 135, 190))
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(36, 18, 67))
                cornerRadius = px(12).toFloat()
                setStroke(px(2), Color.rgb(123, 31, 224))
            }
            setPadding(px(16), px(14), px(16), px(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(input)

        errorView = TextView(this).apply {
            setTextColor(Color.rgb(255, 179, 179))
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, px(14), 0, 0)
            minHeight = px(24)
        }
        root.addView(errorView)

        boton = Button(this).apply {
            text = "INGRESAR"
            setTextColor(Color.WHITE)
            textSize = 17f
            background = GradientDrawable().apply {
                setColor(Color.rgb(123, 31, 224))
                cornerRadius = px(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(18) }
            setOnClickListener { intentar() }
        }
        root.addView(boton)

        setContentView(root)
    }
}
