package com.carlos.minube.auto

import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.animation.ValueAnimator
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.carlos.minube.BuildConfig
import com.carlos.minube.R
import com.carlos.minube.share.UploadWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Calendar
import android.os.Build

/**
 * Ajustes de la subida automática. Mientras está activada no se puede cambiar la persona ni el destino (así nunca se
 * sube con la contraseña de una persona a la carpeta de otra); las carpetas del móvil y el horario sí.
 * Sigue el tema claro/oscuro de Mi Nube (lo que la web avisó con MiNubeAndroid.tema), no el del sistema.
 */
class AutoActivity : ComponentActivity() {

    /** Las mismas personas que CONFIG.spaces de la web. */
    private data class Persona(val usuario: String, val nombre: String)
    private val personas = listOf(Persona("carlos", "Carlos"), Persona("mama", "Mamá"), Persona("papa", "Papá"))

    private lateinit var activo: Switch
    private lateinit var estado: TextView
    private lateinit var grupoPersona: RadioGroup
    private lateinit var listaCarpetas: LinearLayout
    private lateinit var sinCarpetas: TextView
    private lateinit var anadir: Button
    private lateinit var destino: EditText
    private lateinit var destinoNota: TextView
    private lateinit var wifi: CheckBox
    private lateinit var cargando: CheckBox
    private lateinit var existentesGrupo: View
    private lateinit var soloNuevas: RadioButton
    private lateinit var botonHora: Button
    private lateinit var ahora: Button
    private lateinit var estadoCaja: View
    private lateinit var barra: ProgressBar
    private lateinit var datos: TextView

    private val carpetas = mutableListOf<Uri>()
    private var hora = AutoConfig.HORA_POR_DEFECTO
    private var pintando = false

    /** Lo que está haciendo la subida ahora mismo (de WorkManager): en marcha, esperando a empezar y su progreso. */
    private var enMarcha = false
    private var esperando = false
    private var progreso: Data = Data.EMPTY

    private val elegirCarpeta = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) anadirCarpeta(uri)
    }

    /** El tema de la app manda sobre el del sistema: se fuerza el modo noche de esta pantalla. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        val tema = base.getSharedPreferences("minube", MODE_PRIVATE).getString("tema", "")
        if (tema == "dark" || tema == "light") {
            val cfg = Configuration()
            cfg.uiMode = (base.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (tema == "dark") Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            applyOverrideConfiguration(cfg)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.entra_derecha, R.anim.aparta_izquierda)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.vuelve_izquierda, R.anim.sale_derecha)
        }
        setContentView(R.layout.activity_auto)
        // Iconos de las barras del sistema: oscuros en tema claro y claros en tema oscuro
        val oscuro = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply { isAppearanceLightStatusBars = !oscuro; isAppearanceLightNavigationBars = !oscuro }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.autoRaiz)) { v, i ->
            val b = i.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        findViewById<View>(R.id.autoVolver).setOnClickListener { finish() }

        activo = findViewById(R.id.autoActivo)
        estado = findViewById(R.id.autoEstado)
        grupoPersona = findViewById(R.id.autoPersona)
        listaCarpetas = findViewById(R.id.autoCarpetas)
        sinCarpetas = findViewById(R.id.autoSinCarpetas)
        anadir = findViewById(R.id.autoElegir)
        destino = findViewById(R.id.autoDestino)
        destinoNota = findViewById(R.id.autoDestinoNota)
        wifi = findViewById(R.id.autoWifi)
        cargando = findViewById(R.id.autoCargando)
        existentesGrupo = findViewById(R.id.autoExistentesGrupo)
        soloNuevas = findViewById(R.id.autoSoloNuevas)
        botonHora = findViewById(R.id.autoHora)
        ahora = findViewById(R.id.autoAhora)
        estadoCaja = findViewById(R.id.autoEstadoCaja)
        barra = findViewById(R.id.autoBarra)
        datos = findViewById(R.id.autoEstadoDatos)

        personas.forEach { p ->
            grupoPersona.addView(RadioButton(this).apply {
                id = View.generateViewId()
                tag = p.usuario
                text = p.nombre
                textSize = 17f
                minHeight = dp(48)
                setTextColor(getColorStateList(R.color.ajustes_opcion_texto))
            }, RadioGroup.LayoutParams(0, RadioGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        val a = AutoConfig.leer(this)
        carpetas += a.carpetas
        hora = a.hora
        val usuario = a.usuario.ifEmpty { getSharedPreferences("minube", MODE_PRIVATE).getString("persona", "") ?: "" }
        marcarPersona(usuario.ifEmpty { personas[0].usuario })
        destino.setText(a.destino)
        wifi.isChecked = a.soloWifi
        cargando.isChecked = a.soloCargando

        activo.setOnCheckedChangeListener { _, on -> if (!pintando) { if (on) activar() else desactivar() } }
        anadir.setOnClickListener { elegirCarpeta.launch(carpetaInicial()) }
        val alCambiarHorario = { if (!pintando) { guardarAjustes(); AutoUploadWorker.programar(this); pintar() } }
        wifi.setOnCheckedChangeListener { _, _ -> alCambiarHorario() }
        cargando.setOnCheckedChangeListener { _, _ -> alCambiarHorario() }
        botonHora.setOnClickListener { elegirHora() }
        grupoPersona.setOnCheckedChangeListener { _, _ -> if (!pintando) guardarAjustes() }
        ahora.setOnClickListener {
            AutoUploadWorker.subirAhora(this)
            esperando = true                                  // respuesta inmediata; WorkManager lo confirma enseguida
            pintar()
        }

        // El recuadro de estado sigue la subida en tiempo real (el worker publica su progreso cada ~0,4 s)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WorkManager.getInstance(this@AutoActivity).getWorkInfosByTagFlow(AutoUploadWorker.TAG).collect { lista ->
                    val enCurso = lista.firstOrNull { it.state == WorkInfo.State.RUNNING }
                    val espera = enCurso == null && lista.any { AutoUploadWorker.TAG_AHORA in it.tags && it.state == WorkInfo.State.ENQUEUED }
                    val cambia = (enCurso != null) != enMarcha || espera != esperando
                    enMarcha = enCurso != null
                    esperando = espera
                    progreso = enCurso?.progress ?: Data.EMPTY
                    if (cambia) pintar() else pintarEstado()
                }
            }
        }
        pintar()
        if (savedInstanceState == null && ValueAnimator.areAnimatorsEnabled()) {
            entradaEscalonada(findViewById(R.id.autoContenido))
        }
    }

    /** Los bloques aparecen uno tras otro mientras la pantalla entra, como las versiones en «Notas de versión». */
    private fun entradaEscalonada(contenido: LinearLayout) {
        val curva = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        var orden = 0
        for (i in 0 until contenido.childCount) {
            val v = contenido.getChildAt(i)
            if (v.visibility != View.VISIBLE) continue
            v.alpha = 0f
            v.translationY = dp(12).toFloat()
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(90L + minOf(orden++, 6) * 50L)
                .setDuration(440)
                .setInterpolator(curva)
                .start()
        }
    }

    override fun onResume() {
        super.onResume()
        pintar()
    }

    override fun onPause() {
        if (!AutoConfig.leer(this).activo) guardarAjustes()
        super.onPause()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun personaElegida(): Persona {
        val u = grupoPersona.findViewById<RadioButton>(grupoPersona.checkedRadioButtonId)?.tag as? String
        return personas.firstOrNull { it.usuario == u } ?: personas[0]
    }

    private fun marcarPersona(usuario: String) {
        for (i in 0 until grupoPersona.childCount) {
            val b = grupoPersona.getChildAt(i) as RadioButton
            b.isChecked = b.tag == usuario
        }
    }

    private fun guardarAjustes(activoAhora: Boolean = AutoConfig.leer(this).activo) {
        val p = personaElegida()
        AutoConfig.guardar(
            this,
            AutoConfig.Ajustes(
                activo = activoAhora,
                usuario = p.usuario,
                nombre = p.nombre,
                carpetas = carpetas.toList(),
                destino = AutoConfig.limpiarDestino(destino.text.toString()),
                soloWifi = wifi.isChecked,
                soloCargando = cargando.isChecked,
                hora = hora,
            )
        )
    }

    // ---------- carpetas ----------

    /** Abre el selector en DCIM/Camera, que es donde la cámara guarda las fotos casi siempre. */
    private fun carpetaInicial(): Uri? = runCatching {
        DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:DCIM/Camera")
    }.getOrNull()

    private fun anadirCarpeta(uri: Uri) {
        if (carpetas.any { AutoUploadWorker.rutaVisible(it) == AutoUploadWorker.rutaVisible(uri) }) {
            toast(getString(R.string.auto_carpeta_repetida)); return
        }
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            .onFailure { toast(getString(R.string.auto_carpeta_fallo)); return }
        carpetas += uri
        guardarAjustes()
        pintar()
        // Con la subida ya activada, se pregunta qué hacer con lo que ya hay en la carpeta nueva
        val a = AutoConfig.leer(this)
        if (!a.activo) return
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) {
                runCatching { AutoUploadWorker.escanearUna(this@AutoActivity, uri, "x").size }.getOrDefault(0)
            }
            if (n == 0 || isFinishing) return@launch
            AlertDialog.Builder(this@AutoActivity)
                .setTitle(R.string.auto_carpeta_nueva_titulo)
                .setMessage(resources.getQuantityString(R.plurals.auto_carpeta_nueva_msg, n, AutoUploadWorker.rutaVisible(uri), n))
                .setPositiveButton(R.string.auto_subir_tambien, null)
                .setNegativeButton(R.string.auto_solo_nuevos) { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        runCatching { AutoUploadWorker.omitirExistentes(this@AutoActivity, a.usuario, listOf(uri), a.carpetas) }
                    }
                }
                .show()
        }
    }

    private fun quitarCarpeta(uri: Uri) {
        carpetas.remove(uri)
        runCatching { contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        guardarAjustes()
        pintar()
    }

    private fun pintarCarpetas(dest: String) {
        listaCarpetas.removeAllViews()
        sinCarpetas.visibility = if (carpetas.isEmpty()) View.VISIBLE else View.GONE
        val subs = AutoUploadWorker.subcarpetas(carpetas)
        carpetas.forEachIndexed { i, uri ->
            val fila = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
            }
            val textos = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textos.addView(TextView(this).apply {
                text = AutoUploadWorker.rutaVisible(uri)
                textSize = 16f
                setTextColor(getColor(R.color.ajustes_texto))
            })
            textos.addView(TextView(this).apply {
                text = getString(R.string.auto_destino_sub, dest, subs[i])
                textSize = 13f
                setTextColor(getColor(R.color.ajustes_suave))
            })
            fila.addView(textos, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            fila.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.auto_quitar)
                isAllCaps = false
                textSize = 15f
                setTextColor(getColorStateList(R.color.ajustes_borde_texto))
                setOnClickListener { quitarCarpeta(uri) }
            })
            listaCarpetas.addView(fila)
        }
    }

    // ---------- horario ----------

    private fun textoHora(min: Int): String {
        val c = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, min / 60); set(Calendar.MINUTE, min % 60) }
        return DateFormat.getTimeFormat(this).format(c.time)
    }

    private fun elegirHora() {
        TimePickerDialog(this, { _, h, m ->
            hora = h * 60 + m
            guardarAjustes()
            AutoUploadWorker.programar(this)
            pintar()
        }, hora / 60, hora % 60, DateFormat.is24HourFormat(this)).show()
    }

    /** «hoy a las 03:00» / «mañana a las 03:00». */
    private fun textoProxima(): String {
        val t = AutoAlarma.proxima(hora)
        val hoy = DateUtils.isToday(t)
        return getString(if (hoy) R.string.auto_hoy else R.string.auto_manana, textoHora(hora))
    }

    // ---------- pintar ----------

    private fun pintar() {
        pintando = true
        val a = AutoConfig.leer(this)
        activo.isChecked = a.activo
        for (i in 0 until grupoPersona.childCount) grupoPersona.getChildAt(i).isEnabled = !a.activo
        destino.isEnabled = !a.activo
        existentesGrupo.visibility = if (a.activo) View.GONE else View.VISIBLE
        ahora.isEnabled = a.activo && !enMarcha && !esperando && carpetas.isNotEmpty()
        ahora.visibility = if (a.activo) View.VISIBLE else View.GONE
        val dest = AutoConfig.limpiarDestino(destino.text.toString())
        destinoNota.text = getString(R.string.auto_destino_nota, dest)
        pintarCarpetas(dest)
        botonHora.text = getString(R.string.auto_hora, textoHora(hora))
        pintarEstado()
        pintando = false
    }

    /** Solo el recuadro de estado: se llama varias veces por segundo mientras sube. */
    private fun pintarEstado() {
        val a = AutoConfig.leer(this)
        val e = AutoConfig.estado(this)
        // Primera línea en negrita, el resto normal y el error en rojo
        val t = SpannableStringBuilder()
        fun linea(texto: String, vararg estilos: Any) {
            if (t.isNotEmpty()) t.append('\n')
            val ini = t.length
            t.append(texto)
            for (s in estilos) t.setSpan(s, ini, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val negrita = StyleSpan(Typeface.BOLD)

        if (enMarcha || esperando) {
            // ---- En tiempo real ----
            val p = progreso
            val fase = p.getString(AutoUploadWorker.P_FASE)
            val hecho = p.getInt(AutoUploadWorker.P_HECHO, 0)
            val total = p.getInt(AutoUploadWorker.P_TOTAL, 0)
            var parte: Double? = null                         // null = barra «sin fin»
            var extra = ""
            when {
                esperando -> linea(getString(R.string.auto_prog_esperando), negrita)
                fase == AutoUploadWorker.FASE_COMPROBAR && total > 0 -> {
                    linea(getString(R.string.auto_prog_comprobar, hecho, total), negrita)
                    parte = hecho.toDouble() / total
                }
                fase == AutoUploadWorker.FASE_SUBIR && total > 0 -> {
                    val bytes = p.getLong(AutoUploadWorker.P_BYTES, 0)
                    val bytesTotal = p.getLong(AutoUploadWorker.P_BYTES_TOTAL, 0)
                    val vel = p.getLong(AutoUploadWorker.P_VELOCIDAD, 0)
                    val nuevos = p.getInt(AutoUploadWorker.P_NUEVOS, 0)
                    parte = (if (bytesTotal > 0) bytes.toDouble() / bytesTotal else hecho.toDouble() / total).coerceIn(0.0, 1.0)
                    if (hecho >= total) {
                        linea(getString(R.string.auto_prog_fin), negrita)
                    } else {
                        linea(getString(R.string.auto_prog_subir, hecho + 1, total, (parte * 100).toInt()), negrita)
                        p.getString(AutoUploadWorker.P_ARCHIVO)?.takeIf { it.isNotEmpty() }?.let { linea(it) }
                    }
                    val trozos = ArrayList<String>()
                    if (bytesTotal > 0) trozos += getString(R.string.auto_prog_bytes, Formatter.formatShortFileSize(this, bytes), Formatter.formatShortFileSize(this, bytesTotal))
                    if (vel > 0) {
                        trozos += getString(R.string.auto_prog_velocidad, Formatter.formatShortFileSize(this, vel))
                        if (bytesTotal > bytes && hecho < total) trozos += AutoUploadWorker.textoQueda(this, (bytesTotal - bytes) / vel)
                    }
                    if (nuevos > 0) trozos += resources.getQuantityString(R.plurals.auto_prog_nuevos, nuevos, nuevos)
                    extra = trozos.joinToString(" · ")
                }
                fase == AutoUploadWorker.FASE_BUSCAR -> linea(getString(R.string.auto_prog_buscar), negrita)
                else -> linea(getString(R.string.auto_estado_subiendo), negrita)
            }
            barra.visibility = View.VISIBLE
            if (parte == null) {
                barra.isIndeterminate = true
            } else {
                barra.isIndeterminate = false
                barra.setProgress((parte * barra.max).toInt(), true)
            }
            datos.text = extra
            datos.visibility = if (extra.isEmpty()) View.GONE else View.VISIBLE
        } else {
            // ---- En reposo ----
            barra.visibility = View.GONE
            datos.visibility = View.GONE
            if (a.activo) {
                linea(getString(R.string.auto_estado_activa, a.nombre, a.destino), negrita)
                linea(getString(R.string.auto_estado_proxima, textoProxima()))
                if (e.detalle.isNotEmpty()) linea(e.detalle)
                if (e.ultimaRevision > 0) linea(getString(R.string.auto_estado_revision, cuando(e.ultimaRevision)))
            }
            if (a.activo || e.error.isNotEmpty()) {
                if (e.ultimaSubida > 0) linea(getString(R.string.auto_estado_subida, cuando(e.ultimaSubida), e.total))
                if (e.error.isNotEmpty()) linea("⚠ " + e.error, ForegroundColorSpan(getColor(R.color.ajustes_aviso)), StyleSpan(Typeface.BOLD))
            }
        }
        estado.text = t
        estadoCaja.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
    }



    private fun cuando(t: Long) = DateUtils.getRelativeTimeSpanString(t, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

    // ---------- activar / desactivar ----------

    private fun activar() {
        if (carpetas.isEmpty()) {
            toast(getString(R.string.auto_falta_carpeta))
            pintar()
            return
        }
        val p = personaElegida()
        val campo = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.auto_clave_hint)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val marco = FrameLayout(this).apply {
            setPadding(dp(24), dp(12), dp(24), 0)
            addView(campo)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.auto_clave_titulo, p.nombre))
            .setMessage(R.string.auto_clave_mensaje)
            .setView(marco)
            .setPositiveButton(R.string.auto_clave_si) { _, _ -> comprobarYActivar(p, campo.text.toString()) }
            .setNegativeButton(R.string.share_confirmar_no) { _, _ -> pintar() }
            .setOnCancelListener { pintar() }
            .show()
    }

    private fun comprobarYActivar(p: Persona, clave: String) {
        if (clave.isEmpty()) { pintar(); return }
        activo.isEnabled = false
        estadoCaja.visibility = View.VISIBLE
        barra.visibility = View.GONE
        datos.visibility = View.GONE
        estado.text = getString(R.string.auto_comprobando)
        val soloNuevasMarcado = soloNuevas.isChecked
        lifecycleScope.launch {
            val error: String? = withContext(Dispatchers.IO) {
                try {
                    val q = QuantumCliente(BuildConfig.SERVER_URL, UploadWorker.SOURCE_POR_DEFECTO)
                    q.entrar(p.usuario, clave)
                    q.salir()
                    null
                } catch (e: QuantumCliente.ClaveIncorrecta) {
                    getString(R.string.auto_clave_mal)
                } catch (e: QuantumCliente.DemasiadosIntentos) {
                    getString(R.string.auto_clave_espera)
                } catch (e: QuantumCliente.ErrorServidor) {
                    e.message
                } catch (e: IOException) {
                    getString(R.string.auto_sin_conexion)
                }
            }
            activo.isEnabled = true
            if (error != null) {
                toast(error)
                pintar()
                return@launch
            }
            withContext(Dispatchers.IO) {
                AutoConfig.guardarClave(this@AutoActivity, clave)
                guardarAjustes(activoAhora = true)
                AutoConfig.anotar(this@AutoActivity)
                AutoConfig.Registro.olvidar(this@AutoActivity, p.usuario, AutoConfig.OMITIDAS)
                if (soloNuevasMarcado) runCatching {
                    AutoUploadWorker.omitirExistentes(this@AutoActivity, p.usuario, carpetas.toList(), carpetas.toList())
                }
            }
            AutoUploadWorker.programar(this@AutoActivity)
            // Primera subida ya (si no, esperaría a la hora elegida); respeta «Solo con wifi» si no hay wifi ahora
            if (!soloNuevasMarcado && (!wifi.isChecked || AutoUploadWorker.hayWifi(this@AutoActivity))) AutoUploadWorker.subirAhora(this@AutoActivity)
            toast(getString(R.string.auto_activada))
            pintar()
        }
    }

    private fun desactivar() {
        AutoConfig.desactivar(this)
        AutoUploadWorker.cancelar(this)
        toast(getString(R.string.auto_desactivada))
        pintar()
    }

    /** Android 8–13 (sin overrideActivityTransition): la salida con la misma animación. */
    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.vuelve_izquierda, R.anim.sale_derecha)
        }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
