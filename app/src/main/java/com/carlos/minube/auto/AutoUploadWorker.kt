package com.carlos.minube.auto

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.provider.DocumentsContract.Document
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.carlos.minube.BuildConfig
import com.carlos.minube.Notifs
import com.carlos.minube.R
import com.carlos.minube.share.UploadWorker
import com.carlos.minube.web.Downloads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Subida automática de las carpetas elegidas del móvil a /<destino>/<nombre de cada carpeta>/ en la unidad de la persona.
 *
 * Cuándo: una vez al día, a la hora elegida (AutoAlarma), o al pulsar «Subir ahora».
 * Qué: la NUBE manda. Se sube todo lo que está en el móvil y no está en la nube, así que si borras algo de la nube y
 * sigue en el móvil, se vuelve a subir. Solo se omite lo que había al activar con «Subir solo las nuevas».
 * Lo que ya se vio en la nube se guarda como caché, pero en cada subida (diaria o «Subir ahora») se vuelve a comprobar.
 * Nunca borra nada, ni en el móvil ni en la nube.
 */
class AutoUploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        private const val PERIODICO = "subida-auto"   // la de «cada 15 min» de versiones anteriores: solo se cancela
        private const val AHORA = "subida-auto-ahora"
        private const val DIARIO = "subida-diaria"
        const val TAG = "subida-auto"
        private const val K_MODO = "modo"
        private const val MODO_AHORA = "ahora"
        private const val MODO_DIARIO = "diario"
        private const val PROFUNDIDAD = 4
        private val mutex = Mutex()      // nunca dos subidas a la vez
        const val TAG_AHORA = "subida-auto-ahora"

        // Progreso en tiempo real (setProgress) que pinta AutoActivity
        const val P_FASE = "fase"
        const val P_HECHO = "hecho"
        const val P_TOTAL = "total"
        const val P_ARCHIVO = "archivo"
        const val P_BYTES = "bytes"
        const val P_BYTES_TOTAL = "bytesTotal"
        const val P_VELOCIDAD = "velocidad"   // bytes/s, media desde que empezó a subir
        const val P_NUEVOS = "nuevos"         // los que ya se han subido en esta vuelta
        const val FASE_BUSCAR = "buscar"
        const val FASE_COMPROBAR = "comprobar"
        const val FASE_SUBIR = "subir"

        /** Deja programado lo que toque según los ajustes (se llama al cambiarlos, al abrir la app y al reiniciar el móvil). */
        fun programar(ctx: Context) {
            val a = AutoConfig.leer(ctx)
            val wm = WorkManager.getInstance(ctx)
            if (!a.activo) { cancelar(ctx); return }
            wm.cancelUniqueWork(PERIODICO)
            AutoAlarma.programar(ctx, a.hora)
        }

        /** «Subir ahora»: lo pide la persona, así que no espera a la wifi ni al cargador y mira siempre la nube. */
        fun subirAhora(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<AutoUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(K_MODO to MODO_AHORA))
                .addTag(TAG)
                .addTag(TAG_AHORA)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(AHORA, ExistingWorkPolicy.KEEP, req)
        }

        /** La subida del día (la lanza AutoAlarma a la hora elegida). Si falta la wifi o la conexión, se reintenta. */
        fun encolarDiaria(ctx: Context) {
            val a = AutoConfig.leer(ctx)
            if (!a.activo) return
            val b = OneTimeWorkRequestBuilder<AutoUploadWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresCharging(a.soloCargando)
                        .build()
                )
                .setInputData(workDataOf(K_MODO to MODO_DIARIO))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .addTag(TAG)
            // «Urgente» para que arranque a su hora aunque el móvil esté en reposo (no se puede pedir junto con «cargando»)
            if (!a.soloCargando) b.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(ctx).enqueueUniqueWork(DIARIO, ExistingWorkPolicy.KEEP, b.build())
        }

        fun cancelar(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            wm.cancelUniqueWork(PERIODICO)
            wm.cancelUniqueWork(AHORA)
            wm.cancelUniqueWork(DIARIO)
            AutoAlarma.cancelar(ctx)
        }

        /** Tiempo que falta, en palabras («quedan unos 3 min»). */
        fun textoQueda(ctx: Context, seg: Long): String = when {
            seg < 60 -> ctx.getString(R.string.auto_prog_queda_poco)
            seg < 3600 -> ctx.getString(R.string.auto_prog_queda_min, ((seg + 59) / 60).toInt())
            else -> ctx.getString(R.string.auto_prog_queda_h, (seg / 3600).toInt(), ((seg % 3600) / 60).toInt())
        }

        /** Con Tailscale la red activa es la VPN: se busca si debajo hay una wifi. */
        fun hayWifi(ctx: Context): Boolean {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
            if (!cm.isActiveNetworkMetered) return true
            @Suppress("DEPRECATION")
            return cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.let {
                    (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                } == true
            }
        }

        /** «primary:DCIM/Camera» → «DCIM/Camera». */
        fun rutaVisible(u: Uri): String =
            runCatching { DocumentsContract.getTreeDocumentId(u).substringAfter(':').ifEmpty { "/" } }.getOrDefault(u.toString())

        /** Subcarpeta de la nube para cada carpeta del móvil: su último nombre («Camera», «WhatsApp Images»), sin repetir. */
        fun subcarpetas(carpetas: List<Uri>): List<String> {
            val usados = HashSet<String>()
            return carpetas.map { u ->
                val base = Downloads.sanear(rutaVisible(u).trimEnd('/').substringAfterLast('/').ifBlank { "Móvil" })
                var n = base
                var k = 2
                while (!usados.add(n.lowercase())) n = "$base (${k++})"
                n
            }
        }

        /** Fotos y vídeos de las carpetas (y sus subcarpetas), del más antiguo al más nuevo. */
        fun escanear(ctx: Context, carpetas: List<Uri>): List<Medio> {
            val lista = ArrayList<Medio>()
            for ((arbol, sub) in carpetas.zip(subcarpetas(carpetas))) lista += escanearUna(ctx, arbol, sub)
            return lista.sortedBy { it.fecha }
        }

        fun escanearUna(ctx: Context, arbol: Uri, sub: String): List<Medio> {
            val lista = ArrayList<Medio>()
            val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
            fun recorrer(docId: String, rel: String, nivel: Int) {
                val hijos = DocumentsContract.buildChildDocumentsUriUsingTree(arbol, docId)
                ctx.contentResolver.query(hijos, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val nombre = c.getString(1) ?: continue
                        if (nombre.startsWith(".")) continue          // .thumbnails, .Statuses, .trashed-…, .pending-…
                        val tipo = c.getString(2).orEmpty()
                        if (tipo == Document.MIME_TYPE_DIR) {
                            if (nivel < PROFUNDIDAD) recorrer(id, "$rel/$nombre", nivel + 1)
                        } else if (tipo.startsWith("image/") || tipo.startsWith("video/")) {
                            lista += Medio(arbol, id, nombre, rel, tipo, if (c.isNull(3)) -1 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4))
                        }
                    }
                }
            }
            recorrer(DocumentsContract.getTreeDocumentId(arbol), sub, 0)
            return lista
        }

        /** «Subir solo las nuevas»: lo que hay ahora en estas carpetas no se sube nunca. */
        fun omitirExistentes(ctx: Context, usuario: String, carpetas: List<Uri>, todas: List<Uri>) {
            val reg = AutoConfig.Registro(ctx, usuario, AutoConfig.OMITIDAS)
            val subs = subcarpetas(todas)
            val claves = carpetas.flatMap { u ->
                val i = todas.indexOf(u)
                if (i < 0) emptyList() else escanearUna(ctx, u, subs[i]).map { reg.clave(it.id, it.tam) }
            }
            reg.anadir(claves)
        }
    }

    /** rel = ruta dentro del destino de la nube («Camera», «WhatsApp Images/Sent»). */
    data class Medio(val arbol: Uri, val id: String, val nombre: String, val rel: String, val tipo: String, val tam: Long, val fecha: Long)

    private val ctx get() = applicationContext
    private var ultimaNotif = 0L

    /** Lo que se va haciendo; un reloj lo publica cada ~0,4 s mientras el hilo de subida está ocupado. */
    private class Progreso {
        @Volatile var fase = FASE_BUSCAR
        @Volatile var hecho = 0
        @Volatile var total = 0
        @Volatile var archivo = ""
        val bytes = AtomicLong()
        @Volatile var bytesTotal = 0L
        @Volatile var inicioSubida = 0L
        @Volatile var nuevos = 0
    }
    private val prog = Progreso()

    private val muestras = ArrayDeque<Pair<Long, Long>>()   // (instante, bytes) de los últimos ~10 s

    private suspend fun publicar() {
        val p = prog
        val b = p.bytes.get()
        // Velocidad de los últimos 10 s (la media desde el principio se engaña con los archivos pequeños del inicio)
        var vel = 0L
        if (p.inicioSubida > 0) synchronized(muestras) {
            val t = SystemClock.elapsedRealtime()
            muestras.addLast(t to b)
            while (muestras.size > 2 && t - muestras.first().first > 10_000) muestras.removeFirst()
            val (t0, b0) = muestras.first()
            if (t - t0 >= 3_000 && b > b0) vel = (b - b0) * 1000 / (t - t0)
        }
        if (p.fase == FASE_SUBIR && p.total > 0 && p.hecho < p.total) notificar(p.hecho, p.total, b, p.bytesTotal, vel)
        setProgress(
            workDataOf(
                P_FASE to p.fase, P_HECHO to p.hecho, P_TOTAL to p.total, P_ARCHIVO to p.archivo,
                P_BYTES to b, P_BYTES_TOTAL to p.bytesTotal, P_NUEVOS to p.nuevos,
                P_VELOCIDAD to vel,
            )
        )
    }

    /** Cuenta los bytes que salen hacia el servidor. */
    private class Contador(entrada: InputStream, private val bytes: AtomicLong) : FilterInputStream(entrada) {
        override fun read(): Int = super.read().also { if (it >= 0) bytes.incrementAndGet() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytes.addAndGet(it.toLong()) }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = info(0, 1)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val a = AutoConfig.leer(ctx)
        if (!a.activo || a.carpetas.isEmpty() || a.usuario.isEmpty()) return@withContext Result.success()
        val modo = inputData.getString(K_MODO).orEmpty()
        val forzado = modo == MODO_AHORA
        val diario = modo == MODO_DIARIO
        if (!forzado && a.soloWifi && !hayWifi(ctx)) {
            AutoConfig.anotar(ctx, error = ctx.getString(R.string.auto_esperando_wifi))
            // La diaria no se pierde: se reintenta (5 min, 10, 20… hasta unas horas) hasta que haya wifi
            return@withContext if (diario && runAttemptCount < 10) Result.retry() else Result.success()
        }
        if (!mutex.tryLock()) return@withContext if (diario) Result.retry() else Result.success()
        try {
            val revisar = forzado || diario
            coroutineScope {
                val reloj = launch { while (true) { runCatching { publicar() }; delay(400) } }
                try { ejecutar(a, revisar, diario) } finally { reloj.cancel() }
            }
        } catch (e: Exception) {
            // Cualquier fallo inesperado se ve en la pantalla de ajustes
            AutoConfig.anotar(ctx, error = ctx.getString(R.string.auto_fallo_raro, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")))
            quitarProgreso()
            Result.success()
        } finally {
            mutex.unlock()
        }
    }

    private fun detalle(total: Int, faltan: Int) = ctx.resources.getQuantityString(R.plurals.auto_detalle, total, total, faltan)

    private suspend fun ejecutar(a: AutoConfig.Ajustes, revisarNube: Boolean, diario: Boolean): Result {
        val medios = try {
            escanear(ctx, a.carpetas)
        } catch (e: SecurityException) {
            return parar(ctx.getString(R.string.auto_sin_permiso_carpeta))
        } catch (e: Exception) {
            AutoConfig.anotar(ctx, error = ctx.getString(R.string.auto_fallo_leer))
            return Result.success()
        }
        val omitidas = AutoConfig.Registro(ctx, a.usuario, AutoConfig.OMITIDAS)
        val nube = AutoConfig.Registro(ctx, a.usuario, AutoConfig.EN_LA_NUBE)
        val candidatos = medios.filter { !omitidas.contiene(omitidas.clave(it.id, it.tam)) }
        val nuevos = candidatos.count { !nube.contiene(nube.clave(it.id, it.tam)) }
        if (candidatos.isEmpty() || (nuevos == 0 && !revisarNube)) {
            AutoConfig.anotar(ctx, detalle = detalle(medios.size, nuevos))
            return Result.success()
        }

        val clave = AutoConfig.leerClave(ctx) ?: return parar(ctx.getString(R.string.auto_falta_clave))
        val q = QuantumCliente(BuildConfig.SERVER_URL, UploadWorker.SOURCE_POR_DEFECTO)
        var subidos = 0
        try {
            q.entrar(a.usuario, clave)

            // 1) Qué hay de verdad en la nube (una consulta por carpeta)
            val destino = "/" + AutoConfig.limpiarDestino(a.destino)
            val creadas = HashSet<String>()
            fun asegurar(ruta: String) {
                var acum = ""
                for (tramo in ruta.trim('/').split('/')) {
                    acum += "/$tramo"
                    if (creadas.add(acum)) q.crearCarpeta("$acum/")
                }
            }
            fun dirDe(m: Medio) = destino + "/" + m.rel.split('/').filter { it.isNotEmpty() }.joinToString("/") { Downloads.sanear(it) }
            val listados = HashMap<String, Map<String, Long>>()
            val faltan = ArrayList<Pair<Medio, Boolean>>()    // (archivo, sobrescribir una subida a medias)
            val presentes = ArrayList<String>()
            prog.fase = FASE_COMPROBAR
            prog.total = candidatos.size
            for ((i, m) in candidatos.withIndex()) {
                prog.hecho = i
                val dir = dirDe(m)
                val enNube = listados.getOrPut(dir) { asegurar(dir); q.listar(dir) }[Downloads.sanear(m.nombre)]
                when {
                    enNube == null -> faltan += m to false
                    m.tam > 0 && enNube in 0 until m.tam -> faltan += m to true
                    else -> presentes += nube.clave(m.id, m.tam)
                }
            }
            nube.fijar(presentes)                             // lo borrado de la nube deja de contar como subido
            AutoConfig.anotar(ctx, detalle = detalle(medios.size, faltan.size), comprobada = true)
            if (faltan.isEmpty()) { q.salir(); return Result.success() }

            // 2) Subir lo que falta
            Notifs.crearCanales(ctx)
            try { setForeground(info(0, faltan.size)) } catch (_: Exception) { /* sigue sin primer plano */ }
            prog.total = faltan.size
            prog.hecho = 0
            prog.bytesTotal = faltan.sumOf { maxOf(it.first.tam, 0L) }
            prog.bytes.set(0)
            prog.inicioSubida = SystemClock.elapsedRealtime()
            prog.fase = FASE_SUBIR
            var base = 0L                                     // bytes de los archivos ya terminados
            for ((i, par) in faltan.withIndex()) {
                if (isStopped) break                          // Android pidió parar: lo que falta, en la siguiente vuelta
                val (m, sobrescribir) = par
                prog.hecho = i
                prog.archivo = m.nombre
                val ini = base
                prog.bytes.set(ini)
                base += maxOf(m.tam, 0L)
                val ruta = "${dirDe(m)}/${Downloads.sanear(m.nombre)}"
                val uri = DocumentsContract.buildDocumentUriUsingTree(m.arbol, m.id)
                val nuevo = try {
                    subirUno(q, uri, ruta, m, sobrescribir)
                } catch (e: QuantumCliente.ClaveIncorrecta) {
                    q.entrar(a.usuario, clave)                // la sesión caducó a mitad: se entra otra vez
                    prog.bytes.set(ini)
                    subirUno(q, uri, ruta, m, sobrescribir)
                } ?: continue                                 // el archivo desapareció del móvil
                nube.anadir(listOf(nube.clave(m.id, m.tam)))  // 409 = ya estaba en la nube: también cuenta
                if (nuevo) subidos++
                prog.nuevos = subidos
            }
            prog.hecho = faltan.size
            prog.bytes.set(base)
            runCatching { publicar() }
            q.salir()
            val quedan = candidatos.count { !nube.contiene(nube.clave(it.id, it.tam)) }
            AutoConfig.anotar(ctx, subidos, detalle = detalle(medios.size, quedan))
            quitarProgreso()
            if (subidos > 0) resultado(ctx.resources.getQuantityString(R.plurals.auto_subidos, subidos, subidos, AutoConfig.limpiarDestino(a.destino)))
            return Result.success()
        } catch (e: QuantumCliente.ClaveIncorrecta) {
            quitarProgreso()
            return parar(ctx.getString(R.string.auto_clave_cambiada, a.nombre.ifEmpty { a.usuario }))
        } catch (e: QuantumCliente.DemasiadosIntentos) {
            terminarConError(subidos, ctx.getString(R.string.auto_clave_espera))
            return if (diario && runAttemptCount < 6) Result.retry() else Result.success()
        } catch (e: QuantumCliente.ErrorServidor) {
            terminarConError(subidos, e.message ?: "Error del servidor.")
            if (e.code == 507 || e.code == 403) resultado(ctx.getString(R.string.auto_error, e.message))
            return Result.success()
        } catch (e: IOException) {
            terminarConError(subidos, ctx.getString(R.string.auto_sin_conexion))
            return if (runAttemptCount < (if (diario) 8 else 3)) Result.retry() else Result.success()
        }
    }

    /** true = subido, false = ya existía, null = ya no está en el móvil. */
    private fun subirUno(q: QuantumCliente, uri: Uri, ruta: String, m: Medio, sobrescribir: Boolean): Boolean? {
        val entrada = try { ctx.contentResolver.openInputStream(uri) } catch (e: java.io.FileNotFoundException) { null } ?: return null
        return Contador(entrada, prog.bytes).use { q.subir(ruta, it, m.tam, m.tipo, sobrescribir) }
    }

    private fun terminarConError(subidos: Int, msg: String) {
        quitarProgreso()
        AutoConfig.anotar(ctx, subidos, msg)
    }

    /** Error que no se arregla solo: se desactiva la función y se avisa. */
    private fun parar(msg: String): Result {
        AutoConfig.desactivar(ctx, msg)
        cancelar(ctx)
        resultado(msg)
        return Result.failure()
    }

    // ---------- notificaciones ----------

    private fun abrirAjustes(): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, AutoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** «12 de 23 · 6,0 MB de 23 MB · 306 kB/s», con «quedan unos 2 min» arriba y la barra según los megas. */
    private fun notificacion(i: Int, total: Int, bytes: Long = 0, bytesTotal: Long = 0, vel: Long = 0): android.app.Notification {
        val partes = arrayListOf(ctx.getString(R.string.auto_notif_progreso, minOf(i + 1, total), total))
        if (bytesTotal > 0) partes += ctx.getString(R.string.auto_prog_bytes, Formatter.formatShortFileSize(ctx, bytes), Formatter.formatShortFileSize(ctx, bytesTotal))
        if (vel > 0) partes += ctx.getString(R.string.auto_prog_velocidad, Formatter.formatShortFileSize(ctx, vel))
        val b = NotificationCompat.Builder(ctx, Notifs.CANAL_SUBIDAS)
            .setSmallIcon(R.drawable.ic_stat_nube)
            .setContentTitle(ctx.getString(R.string.auto_notif_titulo))
            .setContentText(partes.joinToString(" · "))
            .setContentIntent(abrirAjustes())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
        if (bytesTotal > 0) b.setProgress(1000, (bytes * 1000 / bytesTotal).toInt().coerceIn(0, 1000), false)
        else b.setProgress(total, i, false)
        if (vel > 0 && bytesTotal > bytes) b.setSubText(textoQueda(ctx, (bytesTotal - bytes) / vel))
        return b.build()
    }

    /** Como mucho una vez por segundo (Android ignora las notificaciones que se actualizan más deprisa). */
    private fun notificar(i: Int, total: Int, bytes: Long, bytesTotal: Long, vel: Long) {
        val t = SystemClock.elapsedRealtime()
        if (t - ultimaNotif < 1000) return
        ultimaNotif = t
        synchronized(cerrojoNotif) {
            if (prog.fase == FASE_SUBIR) Notifs.mostrar(ctx, Notifs.ID_AUTO_PROGRESO, notificacion(i, total, bytes, bytesTotal, vel))
        }
    }

    private val cerrojoNotif = Any()

    /** Quita la notificación de progreso; el reloj ya no la vuelve a poner (fase vacía). */
    private fun quitarProgreso() = synchronized(cerrojoNotif) {
        prog.fase = ""
        NotificationManagerCompat.from(ctx).cancel(Notifs.ID_AUTO_PROGRESO)
    }

    private fun info(i: Int, total: Int): ForegroundInfo {
        Notifs.crearCanales(ctx)
        val n = notificacion(i, total)
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(Notifs.ID_AUTO_PROGRESO, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(Notifs.ID_AUTO_PROGRESO, n)
    }

    private fun resultado(texto: String) {
        Notifs.mostrar(
            ctx, Notifs.ID_AUTO_RESULTADO,
            NotificationCompat.Builder(ctx, Notifs.CANAL_SUBIDAS)
                .setSmallIcon(R.drawable.ic_stat_nube)
                .setContentTitle(ctx.getString(R.string.auto_titulo))
                .setContentText(texto)
                .setStyle(NotificationCompat.BigTextStyle().bigText(texto))
                .setContentIntent(abrirAjustes())
                .setAutoCancel(true)
                .setSilent(true)
                .build()
        )
    }
}
