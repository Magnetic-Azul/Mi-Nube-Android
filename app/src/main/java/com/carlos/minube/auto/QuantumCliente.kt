package com.carlos.minube.auto

import com.carlos.minube.net.Quantum
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** Cliente mínimo de Quantum para la subida automática: las mismas rutas que realApi (ver net/Quantum.kt). */
class QuantumCliente(server: String, private val source: String) {
    private val server = server.trimEnd('/')
    private var token = ""

    class ClaveIncorrecta : Exception()
    class DemasiadosIntentos : Exception()
    class ErrorServidor(val code: Int, msg: String) : Exception(msg)

    /** Lanza ClaveIncorrecta, DemasiadosIntentos, ErrorServidor o IOException (sin conexión). */
    fun entrar(usuario: String, clave: String) {
        val c = abrir(Quantum.urlLogin(server, usuario))
        try {
            c.setRequestProperty("X-Password", Quantum.enc(clave))   // como la web: encodeURIComponent(p)
            c.setFixedLengthStreamingMode(0)
            c.outputStream.close()
            when (val code = c.responseCode) {
                in 200..299 -> token = Quantum.limpiarToken(c.inputStream.bufferedReader().use { it.readText() })
                401, 403 -> throw ClaveIncorrecta()
                429 -> throw DemasiadosIntentos()
                else -> throw ErrorServidor(code, "El servidor respondió con un error ($code).")
            }
            if (token.isEmpty()) throw ErrorServidor(0, "El servidor no devolvió la sesión.")
        } finally {
            c.disconnect()
        }
    }

    fun salir() {
        if (token.isEmpty()) return
        runCatching {
            val c = abrir(Quantum.urlLogout(server))
            try { c.setFixedLengthStreamingMode(0); c.outputStream.close(); c.responseCode } finally { c.disconnect() }
        }
        token = ""
    }

    /** Crea la carpeta (409 = ya existía, vale). */
    fun crearCarpeta(ruta: String): Int {
        val code = enviar(Quantum.urlCrearCarpeta(server, source, ruta), null, 0, null)
        if (code !in 200..299 && code != 409) comprobar(code, "No se pudo crear la carpeta «$ruta»")
        return code
    }

    /** Nombre → tamaño de los archivos de una carpeta del servidor (la carpeta debe existir). */
    fun listar(ruta: String): Map<String, Long> {
        val c = abrir(Quantum.urlListar(server, source, ruta), "GET")
        try {
            val code = c.responseCode
            if (code !in 200..299) {
                runCatching { c.errorStream?.use { it.readBytes() } }
                comprobar(code, "No se pudo leer la carpeta «$ruta» de la nube")
            }
            val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val archivos = json.optJSONArray("files") ?: return emptyMap()
            val mapa = HashMap<String, Long>(archivos.length() * 2)
            for (i in 0 until archivos.length()) {
                val f = archivos.optJSONObject(i) ?: continue
                val nombre = f.optString("name").takeIf { it.isNotEmpty() } ?: continue
                mapa[nombre] = f.optLong("size", -1)
            }
            return mapa
        } finally {
            c.disconnect()
        }
    }

    /**
     * Sube por streaming. Devuelve true si se subió y false si ya existía un archivo con ese nombre (409).
     * sobrescribir = true solo para reemplazar una subida que quedó a medias.
     */
    fun subir(ruta: String, datos: InputStream, tam: Long, tipo: String, sobrescribir: Boolean = false): Boolean {
        val code = enviar(Quantum.urlSubir(server, source, ruta, sobrescribir), datos, tam, tipo)
        if (code in 200..299) return true
        if (code == 409) return false
        comprobar(code, "Error al subir «${ruta.substringAfterLast('/')}»")
        return false
    }

    private fun comprobar(code: Int, msg: String): Nothing = when (code) {
        401 -> throw ClaveIncorrecta()
        403 -> throw ErrorServidor(code, "No tienes permiso para guardar en esa carpeta.")
        413 -> throw ErrorServidor(code, "Hay un archivo demasiado grande para el servidor.")
        507 -> throw ErrorServidor(code, "No queda espacio en tu carpeta.")
        in 500..599 -> throw IOException("servidor $code")
        else -> throw ErrorServidor(code, "$msg ($code).")
    }

    private fun abrir(url: String, metodo: String = "POST"): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = metodo
            connectTimeout = 15_000
            readTimeout = 120_000
            doOutput = metodo == "POST"
            useCaches = false
            if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
        }

    private fun enviar(url: String, datos: InputStream?, tam: Long, tipo: String?): Int {
        val c = abrir(url)
        try {
            if (datos == null) {
                c.setFixedLengthStreamingMode(0)
                c.outputStream.close()
            } else {
                c.setRequestProperty("Content-Type", tipo ?: "application/octet-stream")
                if (tam > 0) c.setFixedLengthStreamingMode(tam) else c.setChunkedStreamingMode(64 * 1024)
                c.outputStream.use { out -> datos.copyTo(out, 64 * 1024) }
            }
            val code = c.responseCode
            runCatching { (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } }
            return code
        } finally {
            c.disconnect()
        }
    }
}
