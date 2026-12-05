package com.hwgadget.debug

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Keeps the board's connection (Hub) alive with the screen locked or the app in the background: a foreground
 * service of type connectedDevice, with an ongoing notification. Started by Connect, stopped by Disconnect.
 */
class GadgetService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Hub.ble.disconnect()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        Hub.init(this)
        instance = this
        startForeground(NOTE_ID, note(Hub.stateText), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        Hub.ble.connect()
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    private fun note(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Board connection",
                NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, GadgetService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("HW-Gadget Debug")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "link"
        private const val NOTE_ID = 1
        private const val ACTION_STOP = "stop"
        private var instance: GadgetService? = null

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, GadgetService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, GadgetService::class.java).setAction(ACTION_STOP))
        }

        /** The notification follows the link's state. */
        fun update(text: String) {
            val s = instance ?: return
            s.getSystemService(NotificationManager::class.java).notify(NOTE_ID, s.note(text))
        }
    }
}
