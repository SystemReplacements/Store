package org.sysreplace.store

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.sysreplace.common.SRSettings

/**
 * Every hour (with internet): refreshes the System Replacements repository only (small, unlike F-Droid's)
 * and posts one notification for System Replacements apps that have an update, once per new version.
 */
class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            runCatching { check(applicationContext) }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters) = true

    companion object {
        private const val ID = 4101
        private const val CHANNEL = "updates"
        private const val SEEN = "st_notified"
        const val SR_REPO = "https://raw.githubusercontent.com/SystemReplacements/SystemReplacements/fdroid/repo"

        fun allowed(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        /** Starts or stops the hourly check to match the setting and the notification permission. */
        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (!SRSettings.bool(Prefs.NOTIFY, true) || !allowed(ctx)) { js.cancel(ID); return }
            if (js.getPendingJob(ID) != null) return
            runCatching {
                js.schedule(JobInfo.Builder(ID, ComponentName(ctx, UpdateJob::class.java))
                    .setPeriodic(60 * 60_000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true) // survives a restart
                    .build())
            }
        }

        fun check(ctx: Context) {
            SRSettings.init(ctx)
            if (!SRSettings.bool(Prefs.NOTIFY, true) || !allowed(ctx)) return
            Sync.now(ctx) { it.address.trimEnd('/') == SR_REPO }
            notify(ctx, findUpdates(ctx).filter { it.app.pkg.startsWith("org.sysreplace.") })
        }

        private fun notify(ctx: Context, updates: List<UpdateItem>) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (updates.isEmpty()) { nm.cancel(ID); SRSettings.set(SEEN, ""); return }
            val keys = updates.map { "${it.app.pkg}:${it.version.vc}" }.toSet()
            val seen = SRSettings.string(SEEN, "").split(',').toSet()
            if (seen.containsAll(keys)) return // already told about these versions
            SRSettings.set(SEEN, keys.joinToString(","))
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "System Replacements updates", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val names = updates.joinToString(", ") { "${it.app.name} ${it.version.vn}" }
            val n = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(if (updates.size == 1) "Update for ${updates[0].app.name}" else "${updates.size} System Replacements updates")
                .setContentText(names)
                .setStyle(Notification.BigTextStyle().bigText(names))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            runCatching { nm.notify(ID, n) }
        }
    }
}
