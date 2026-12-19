package com.kangmuse.app.talk

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.kangmuse.app.R
import com.kangmuse.app.data.Store
import java.util.concurrent.TimeUnit

/** Periodically checks the Muse Talk room and notifies about new messages from others. */
class TalkWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val cfg = Store.talkConfig() ?: return Result.success()
        if (!Store.talkNotify) return Result.success()
        return try {
            val room = TalkClient.create(cfg, light = true).refresh()
            val fresh = room.messages.filter { it.id > Store.talkLastNotified && it.from != cfg.name && !it.deleted }
            val unread = room.messages.count { it.id > Store.talkLastRead && it.from != cfg.name && !it.deleted }
            Store.talkUnread = unread
            room.messages.maxOfOrNull { it.id }?.let { Store.talkLastNotified = maxOf(Store.talkLastNotified, it) }
            if (fresh.isNotEmpty()) notify(applicationContext, room.name, fresh)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        private const val WORK = "muse_talk_check"
        private const val CHANNEL = "muse_talk"

        fun schedule(context: Context) {
            val wm = WorkManager.getInstance(context)
            if (!Store.talkNotify || Store.talkConfig() == null) {
                wm.cancelUniqueWork(WORK); return
            }
            val req = PeriodicWorkRequestBuilder<TalkWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun notify(context: Context, roomName: String, messages: List<TalkClient.Message>) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Muse Talk", NotificationManager.IMPORTANCE_DEFAULT))
            val last = messages.last()
            val tap = PendingIntent.getActivity(
                context, 0, Intent(context, TalkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_chat)
                .setContentTitle(if (messages.size == 1) "${last.from} di $roomName" else "${messages.size} pesan baru di $roomName")
                .setContentText("${last.from}: ${last.text.take(160)}")
                .setStyle(NotificationCompat.BigTextStyle().bigText(messages.takeLast(5).joinToString("\n") { "${it.from}: ${it.text.take(120)}" }))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            try { NotificationManagerCompat.from(context).notify(4242, n) } catch (_: SecurityException) {}
        }
    }
}
