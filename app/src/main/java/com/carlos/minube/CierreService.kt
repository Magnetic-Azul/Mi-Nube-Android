package com.carlos.minube

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.carlos.minube.share.UploadWorker

/**
 * Detecta que el usuario quita la app de recientes. Algunos móviles mantienen entonces el proceso «congelado» y, al
 * reabrir, la app sigue con la sesión abierta y sin animación de entrada. Al quitarla de recientes se termina el proceso
 * (la próxima apertura es siempre un arranque limpio: pide la contraseña y reproduce la entrada), salvo que haya una
 * subida de lo compartido en curso: esa se deja acabar.
 */
class CierreService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        val subiendo = runCatching {
            WorkManager.getInstance(applicationContext).getWorkInfosByTag(UploadWorker.TAG).get()
                .any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
        }.getOrDefault(false)
        stopSelf()
        if (!subiendo) Process.killProcess(Process.myPid())
        super.onTaskRemoved(rootIntent)
    }
}
