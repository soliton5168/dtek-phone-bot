package ua.dtek.phonebot

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Сторож: раз в 15 минут система будит приложение, и если бот включён, но его остановили
 * (экономия батареи, очистка памяти) или он завис — запускает его снова.
 */
class Watchdog : JobService() {

    companion object {
        private const val JOB_ID = 1001

        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(JOB_ID) != null) return
            js.schedule(JobInfo.Builder(JOB_ID, ComponentName(ctx, Watchdog::class.java))
                .setPeriodic(15 * 60_000L)
                .setPersisted(true) // переживает перезагрузку телефона
                .build())
        }

        fun cancel(ctx: Context) {
            ctx.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        if (Prefs.of(this).getBoolean(Prefs.ENABLED, false)) BotService.ensure(this)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
