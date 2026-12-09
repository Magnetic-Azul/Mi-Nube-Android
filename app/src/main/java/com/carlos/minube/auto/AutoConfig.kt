package com.carlos.minube.auto

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import androidx.core.net.toUri

/**
 * Ajustes de la subida automática (SharedPreferences «auto») y lo que ya se subió.
 *
 * La subida corre en segundo plano, cuando la web no está abierta, así que necesita poder entrar sola: por eso, y SOLO
 * si la persona activa la función, se guarda su contraseña cifrada con una clave del Keystore de Android (no sale del
 * móvil ni se puede copiar; allowBackup=false). Al desactivar la función se borra.
 */
object AutoConfig {
    private const val PREFS = "auto"
    private const val ALIAS = "minube_subida_auto"
    const val DESTINO_POR_DEFECTO = "Fotos del móvil"
    const val HORA_POR_DEFECTO = 3 * 60

    data class Ajustes(
        val activo: Boolean,
        val usuario: String,          // usuario de Quantum (carlos / mama / papa)
        val nombre: String,           // «Carlos», «Mamá», «Papá»
        val carpetas: List<Uri>,      // carpetas del móvil (árboles de SAF con permiso persistente)
        val destino: String,          // carpeta dentro de la unidad, sin barra inicial: «Fotos del móvil»
        val soloWifi: Boolean,
        val soloCargando: Boolean,
        val hora: Int,                // minutos desde medianoche (3:00 → 180)
    )

    /** detalle: qué encontró la última revisión («12 fotos y vídeos en la carpeta, 3 por subir»). */
    data class Estado(val ultimaRevision: Long, val ultimaSubida: Long, val total: Int, val error: String, val detalle: String, val comprobada: Long)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun leer(ctx: Context): Ajustes {
        val p = prefs(ctx)
        return Ajustes(
            activo = p.getBoolean("activo", false),
            usuario = p.getString("usuario", "") ?: "",
            nombre = p.getString("nombre", "") ?: "",
            // «carpeta» es de la versión con una sola carpeta
            carpetas = (p.getString("carpetas", null) ?: p.getString("carpeta", null).orEmpty())
                .lines().filter { it.isNotBlank() }.map { it.toUri() },
            destino = p.getString("destino", DESTINO_POR_DEFECTO) ?: DESTINO_POR_DEFECTO,
            soloWifi = p.getBoolean("solo_wifi", true),
            soloCargando = p.getBoolean("solo_cargando", false),
            hora = p.getInt("hora", HORA_POR_DEFECTO),
        )
    }

    fun guardar(ctx: Context, a: Ajustes) = prefs(ctx).edit {
        putBoolean("activo", a.activo)
        putString("usuario", a.usuario)
        putString("nombre", a.nombre)
        putString("carpetas", a.carpetas.joinToString("\n"))
        remove("carpeta")
        putString("destino", a.destino)
        putBoolean("solo_wifi", a.soloWifi)
        putBoolean("solo_cargando", a.soloCargando)
        remove("diario")                    // de cuando existía «cada 15 minutos»: ahora siempre es una vez al día
        putInt("hora", a.hora)
    }

    fun estado(ctx: Context): Estado {
        val p = prefs(ctx)
        return Estado(p.getLong("revision", 0), p.getLong("subida", 0), p.getInt("total", 0), p.getString("error", "") ?: "", p.getString("detalle", "") ?: "", p.getLong("comprobada", 0))
    }

    /** comprobada = se comparó con lo que hay de verdad en la nube (no solo con la lista local). */
    fun anotar(ctx: Context, subidos: Int = 0, error: String = "", detalle: String? = null, comprobada: Boolean = false) = prefs(ctx).edit {
        if (detalle != null) putString("detalle", detalle)
        if (comprobada) putLong("comprobada", System.currentTimeMillis())
        val ahora = System.currentTimeMillis()
        putLong("revision", ahora)
        if (subidos > 0) {
            putLong("subida", ahora)
            putInt("total", prefs(ctx).getInt("total", 0) + subidos)
        }
        putString("error", error)
    }

    /** Desactiva y borra la contraseña. La lista de lo ya subido se conserva: al reactivar no se repite nada. */
    fun desactivar(ctx: Context, error: String = "") {
        prefs(ctx).edit {
            putBoolean("activo", false)
            remove("clave")
            putString("error", error)
        }
    }

    /** Ruta en el servidor: «/Fotos del móvil». Cada tramo se limpia como los nombres de archivo. */
    fun limpiarDestino(s: String): String =
        s.split('/').map { it.trim() }.filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { com.carlos.minube.web.Downloads.sanear(it) }
            .joinToString("/")
            .ifBlank { DESTINO_POR_DEFECTO }

    // ---------- contraseña cifrada (AES-GCM con clave del Keystore) ----------

    fun guardarClave(ctx: Context, clave: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, llave())
        val cifrado = c.doFinal(clave.toByteArray(Charsets.UTF_8))
        val v = b64(c.iv) + ":" + b64(cifrado)
        prefs(ctx).edit { putString("clave", v) }
    }

    /** null si no hay contraseña guardada o ya no se puede descifrar (p. ej. tras restaurar el móvil). */
    fun leerClave(ctx: Context): String? = runCatching {
        val v = prefs(ctx).getString("clave", null) ?: return null
        val (iv, cifrado) = v.split(':', limit = 2).map { Base64.decode(it, Base64.NO_WRAP) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, llave(), GCMParameterSpec(128, iv))
        String(c.doFinal(cifrado), Charsets.UTF_8)
    }.getOrNull()

    private fun llave(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return g.generateKey()
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    // ---------- registro de lo ya subido ----------

    /** Lo que se comprobó que está en la nube. Es solo una caché: cada cierto tiempo se vuelve a mirar la nube. */
    const val EN_LA_NUBE = "subida-auto.txt"

    /** Lo que había en la carpeta al activar con «Subir solo las nuevas»: eso no se sube nunca. */
    const val OMITIDAS = "subida-auto-omitidas.txt"

    /**
     * Una línea por archivo: «usuario|id del documento|tamaño». Si cambia la persona se vuelve a subir todo a su carpeta;
     * si el archivo cambia de tamaño (lo editaste) se considera nuevo.
     */
    class Registro(ctx: Context, private val usuario: String, archivo: String) {
        private val f = File(ctx.filesDir, archivo)
        private val hechos: MutableSet<String> =
            if (f.exists()) f.readLines().filter { it.startsWith("$usuario|") }.toHashSet() else HashSet()

        companion object {
            /** Borra las líneas de una persona en un registro. */
            fun olvidar(ctx: Context, usuario: String, archivo: String) {
                val f = File(ctx.filesDir, archivo)
                if (!f.exists()) return
                val resto = f.readLines().filter { it.isNotBlank() && !it.startsWith("$usuario|") }
                f.writeText(if (resto.isEmpty()) "" else resto.joinToString("\n", postfix = "\n"))
            }
        }

        fun clave(docId: String, tam: Long) = "$usuario|$docId|$tam"
        fun contiene(k: String) = k in hechos

        @Synchronized
        fun anadir(claves: Collection<String>) {
            val nuevas = claves.filter { hechos.add(it) }
            if (nuevas.isNotEmpty()) f.appendText(nuevas.joinToString("\n", postfix = "\n"))
        }

        /** Deja como registro de esta persona exactamente estas claves (lo borrado de la nube sale de la lista). */
        @Synchronized
        fun fijar(claves: Collection<String>) {
            val otros = if (f.exists()) f.readLines().filter { it.isNotBlank() && !it.startsWith("$usuario|") } else emptyList()
            hechos.clear()
            hechos.addAll(claves)
            val todo = otros + hechos
            f.writeText(if (todo.isEmpty()) "" else todo.joinToString("\n", postfix = "\n"))
        }
    }
}
