package com.carlos.minube

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Entrar en una carpeta con la huella.
 *
 * La contraseña se guarda cifrada (AES-GCM) con una clave del Keystore que SOLO funciona justo después de poner el
 * dedo, y que Android destruye si se añade una huella nueva al móvil. Cada carpeta tiene su clave y es opcional.
 * La huella identifica al móvil, no a la persona: cualquier dedo registrado en él abre las carpetas guardadas.
 */
object Huella {
    private const val PREFS = "huella"
    private const val TRANSFORMACION = "AES/GCM/NoPadding"

    /** Errores que entiende la web. */
    const val CANCELADA = "cancel"       // la persona lo cerró o prefirió escribir la contraseña
    const val CAMBIADA = "cambio"        // hay huellas nuevas o la clave ya no vale: se borra lo guardado
    const val FALLO = "fallo"            // demasiados intentos, sensor ocupado…

    private var enMarcha = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun alias(id: String) = "minube_huella_$id"

    /** BiometricPrompt existe desde Android 9; además tiene que haber sensor y alguna huella (o cara segura) registrada. */
    fun disponible(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        if (Build.VERSION.SDK_INT >= 30) {
            val bm = ctx.getSystemService(BiometricManager::class.java) ?: return false
            return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        }
        if (Build.VERSION.SDK_INT == 29) {
            @Suppress("DEPRECATION")
            return ctx.getSystemService(BiometricManager::class.java)?.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS
        }
        // Android 9: si no hay ninguna huella registrada, crear la clave fallará y la web lo dirá
        return ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)
    }

    fun guardada(ctx: Context, id: String): Boolean = prefs(ctx).contains(id)

    fun olvidar(ctx: Context, id: String) {
        prefs(ctx).edit { remove(id) }
        runCatching { almacen().deleteEntry(alias(id)) }
    }

    /** Pide la huella y guarda [clave] cifrada. [fin] recibe null si fue bien, o el error. */
    fun guardar(act: Activity, id: String, clave: String, fin: (String?) -> Unit) {
        if (Build.VERSION.SDK_INT < 28 || enMarcha) return fin(FALLO)
        val cifrador = try {
            olvidar(act, id)
            Cipher.getInstance(TRANSFORMACION).apply { init(Cipher.ENCRYPT_MODE, crearLlave(id)) }
        } catch (e: Exception) {
            return fin(FALLO)
        }
        pedir(act, act.getString(R.string.huella_activar_titulo), cifrador, fin) { c ->
            val cifrado = c.doFinal(clave.toByteArray(Charsets.UTF_8))
            prefs(act).edit { putString(id, b64(c.iv) + ":" + b64(cifrado)) }
            fin(null)
        }
    }

    /** Pide la huella y devuelve la contraseña. [fin] recibe (contraseña, null) o (null, error). */
    fun leer(act: Activity, id: String, fin: (String?, String?) -> Unit) {
        if (Build.VERSION.SDK_INT < 28 || enMarcha) return fin(null, FALLO)
        val guardado = prefs(act).getString(id, null) ?: return fin(null, CAMBIADA)
        val cifrado: ByteArray
        val cifrador = try {
            val (iv, datos) = guardado.split(':', limit = 2).map { Base64.decode(it, Base64.NO_WRAP) }
            cifrado = datos
            val llave = almacen().getKey(alias(id), null) as SecretKey
            Cipher.getInstance(TRANSFORMACION).apply { init(Cipher.DECRYPT_MODE, llave, GCMParameterSpec(128, iv)) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            olvidar(act, id)
            return fin(null, CAMBIADA)
        } catch (e: Exception) {
            olvidar(act, id)
            return fin(null, CAMBIADA)
        }
        pedir(act, act.getString(R.string.huella_entrar_titulo), cifrador, { fin(null, it) }) { c ->
            fin(String(c.doFinal(cifrado), Charsets.UTF_8), null)
        }
    }

    @RequiresApi(28)
    private fun pedir(act: Activity, titulo: String, cifrador: Cipher, error: (String) -> Unit, listo: (Cipher) -> Unit) {
        val ejecutor = act.mainExecutor
        val aviso = BiometricPrompt.Builder(act)
            .setTitle(titulo)
            .setNegativeButton(act.getString(R.string.huella_usar_clave), ejecutor) { _, _ -> enMarcha = false; error(CANCELADA) }
            .apply { if (Build.VERSION.SDK_INT >= 30) setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG) }
            .build()
        enMarcha = true
        try {
            aviso.authenticate(BiometricPrompt.CryptoObject(cifrador), CancellationSignal(), ejecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) {
                        enMarcha = false
                        runCatching { listo(r.cryptoObject!!.cipher!!) }.onFailure { error(FALLO) }
                    }

                    override fun onAuthenticationError(codigo: Int, texto: CharSequence) {
                        enMarcha = false
                        val cerrado = codigo == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED || codigo == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                        error(if (cerrado) CANCELADA else FALLO)
                    }
                })
        } catch (e: Exception) {
            enMarcha = false
            error(FALLO)
        }
    }

    private fun almacen() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @RequiresApi(28)
    private fun crearLlave(id: String): SecretKey {
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(alias(id), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)          // cada uso necesita la huella
                .setInvalidatedByBiometricEnrollment(true)    // una huella nueva invalida lo guardado
                .build()
        )
        return g.generateKey()
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
}
