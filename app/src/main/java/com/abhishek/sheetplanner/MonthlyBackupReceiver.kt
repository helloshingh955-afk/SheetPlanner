package com.abhishek.sheetplanner

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Calendar
import java.util.concurrent.Executors

object BackupScheduler {
    private const val REQ_CODE = 1200

    fun nextTwelfthMidnightMillis(): Long {
        val cal = Calendar.getInstance()
        val now = System.currentTimeMillis()
        cal.set(Calendar.DAY_OF_MONTH, 12)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (cal.timeInMillis <= now + 1000L) {
            cal.add(Calendar.MONTH, 1)
            cal.set(Calendar.DAY_OF_MONTH, 12)
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    fun scheduleNextMonthly(context: Context) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, MonthlyBackupReceiver::class.java).apply {
                action = MonthlyBackupReceiver.ACTION_MONTHLY_BACKUP
            }
            val pi = PendingIntent.getBroadcast(
                context,
                REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = nextTwelfthMidnightMillis()
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } catch (_: Throwable) {}
    }
}

class MonthlyBackupReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_MONTHLY_BACKUP = "com.abhishek.sheetplanner.ACTION_MONTHLY_BACKUP"
        private val bgExec = Executors.newSingleThreadExecutor()
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        BackupScheduler.scheduleNextMonthly(appCtx)

        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            return
        }

        val pending = goAsync()
        bgExec.execute {
            try {
                val store = AppStore.get(appCtx)
                store.runMonthlyBackupIfDueSync()
            } catch (_: Throwable) {
            } finally {
                try { pending.finish() } catch (_: Throwable) {}
            }
        }
    }
}
