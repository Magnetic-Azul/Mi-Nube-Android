package com.carlos.minube.net

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Diagnóstico de conexión: decide qué mensaje claro mostrar en lugar del error técnico del navegador. */
object Connectivity {
    const val TAILSCALE_PKG = "com.tailscale.ipn"

    enum class Estado { OK, SIN_CONFIG, SIN_INTERNET, TAILSCALE_NO_INSTALADO, TAILSCALE_APAGADO, SERVIDOR_NO_RESPONDE }

    /**
     * Redes que ve la app (VPN incluida) con sus capacidades, al día gracias a un NetworkCallback que se registra una vez
     * por proceso. Sustituye a ConnectivityManager.allNetworks, obsoleto desde Android 12.
     */
    private val redes = ConcurrentHashMap<Network, NetworkCapabilities>()
    @Volatile private var vigilandoDesde = 0L

    private fun vigilar(ctx: Context) {
        if (vigilandoDesde != 0L) return
        synchronized(this) {
            if (vigilandoDesde != 0L) return
            val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
            val todas = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            runCatching {
                cm.registerNetworkCallback(todas, object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) { redes[n] = caps }
                    override fun onLost(n: Network) { redes.remove(n) }
                })
                vigilandoDesde = SystemClock.elapsedRealtime()
            }
        }
    }

    suspend fun comprobar(ctx: Context, serverUrl: String, timeoutMs: Int = 2500): Estado = withContext(Dispatchers.IO) {
        vigilar(ctx)
        if (serverUrl.isNotBlank() && servidorResponde(serverUrl, timeoutMs)) return@withContext Estado.OK
        // Recién registrado, el sistema tarda unos milisegundos en contar qué redes hay
        while (redes.isEmpty() && vigilandoDesde != 0L && SystemClock.elapsedRealtime() - vigilandoDesde < 1500) delay(100)
        when {
            serverUrl.isBlank() -> Estado.SIN_CONFIG
            !hayInternet(ctx) -> Estado.SIN_INTERNET
            !tailscaleInstalado(ctx) -> Estado.TAILSCALE_NO_INSTALADO
            !vpnActiva(ctx) -> Estado.TAILSCALE_APAGADO
            else -> Estado.SERVIDOR_NO_RESPONDE
        }
    }

    /**
     * HEAD a la página principal con `timeoutMs` (2,5 s por defecto) para conectar y otro tanto para responder (con Tailscale recién activado
     * la conexión TCP puede abrirse y la respuesta quedarse colgada). Cualquier respuesta < 500 significa que nginx contesta.
     */
    fun servidorResponde(serverUrl: String, timeoutMs: Int = 2500): Boolean {
        var c: HttpURLConnection? = null
        return try {
            c = (URL("$serverUrl/").openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                instanceFollowRedirects = true
            }
            c.responseCode in 200..499
        } catch (e: IOException) {
            false
        } finally {
            c?.disconnect()
        }
    }

    fun tailscaleInstalado(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(TAILSCALE_PKG, 0); true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** Capacidades de las redes conocidas; si el aviso aún no ha llegado, las de la red por defecto. */
    private fun capacidades(ctx: Context): Collection<NetworkCapabilities> {
        if (redes.isNotEmpty()) return redes.values
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        return listOfNotNull(cm.activeNetwork?.let { cm.getNetworkCapabilities(it) })
    }

    /** Hay una red con Internet que no es la VPN (wifi o datos). */
    private fun hayInternet(ctx: Context): Boolean = capacidades(ctx).any {
        it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun vpnActiva(ctx: Context): Boolean = capacidades(ctx).any { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
}
