package com.carlos.minube.auto

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Calendar

/**
 * Subida diaria a la hora elegida. Usa una alarma «inexacta pero que despierta» (setAndAllowWhileIdle): no necesita
 * el permiso de alarmas exactas y Android la dispara en ese momento o pocos minutos después.
 * Las alarmas se borran al reiniciar el móvil o al actualizar la app: por eso este receptor también escucha esos avisos
 * y vuelve a programarla. Si el móvil estaba apagado a la hora elegida, la subida se hace al encenderlo.
 */
class AutoAlarma : BroadcastReceiver() {

    companion object {
        private const val ACCION = "com.carlos.minube.SUBIDA_DIARIA"
        private const val DIA_MS = 24 * 60 * 60 * 1000L

        private fun pendiente(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
            ctx, 7, Intent(ctx, AutoAlarma::class.java).setAction(ACCION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        /** Siguiente vez que toca (hoy si aún no ha pasado la hora, si no mañana). */
        fun proxima(hora: Int, desde: Long = System.currentTimeMillis()): Long {
            val c = Calendar.getInstance().apply {
                timeInMillis = desde
                set(Calendar.HOUR_OF_DAY, hora / 60)
                set(Calendar.MINUTE, hora % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (c.timeInMillis <= desde + 30_000) c.add(Calendar.DAY_OF_YEAR, 1)
            return c.timeInMillis
        }

        fun programar(ctx: Context, hora: Int) {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, proxima(hora), pendiente(ctx))
        }

        fun cancelar(ctx: Context) {
            ctx.getSystemService(AlarmManager::class.java)?.cancel(pendiente(ctx))
        }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        val a = AutoConfig.leer(ctx)
        when (intent.action) {
            ACCION -> if (a.activo) AutoUploadWorker.encolarDiaria(ctx)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // ¿Se saltó la de hoy (móvil apagado a esa hora)? Se hace ahora.
                val ultima = AutoConfig.estado(ctx).ultimaRevision
                if (a.activo && System.currentTimeMillis() - ultima > DIA_MS + 60 * 60 * 1000L) {
                    AutoUploadWorker.encolarDiaria(ctx)
                }
            }
        }
        AutoUploadWorker.programar(ctx)   // la siguiente
    }
}
