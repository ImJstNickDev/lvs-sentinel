package org.lvs.sentinel

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Check-ins run as one-shot jobs that need any network: the system batches them with other
 * work, and while offline the job simply waits for connectivity. No resident service.
 */
object Scheduler {
    private const val JOB_CHECKIN = 1

    fun schedule(context: Context, delaySeconds: Long) {
        val js = context.getSystemService(JobScheduler::class.java)
        val job = JobInfo.Builder(JOB_CHECKIN, ComponentName(context, CheckinJob::class.java))
            .setMinimumLatency(delaySeconds * 1000)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        js.schedule(job)
        Log.i(TAG, "next check-in in ${delaySeconds}s (when online)")
    }
}

class CheckinJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            val next = Sentinel.checkin(applicationContext)
            if (next > 0) Scheduler.schedule(applicationContext, next)
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        if (!Store(context).activated) return
        Maintenance.refresh(context)
        Policy.apply(context)
        RevocationLock.sync(context)
        Kiosk.sync(context, force = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) Kiosk.atBoot(context)
        Scheduler.schedule(context, 20)
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            Provisioner.applyIfNew(context)          // a new image: now, not when Android starts the job
            Provisioner.schedule(context, 10)
            NetGuard.resume(context)                 // LVS Logs runs only after the unlock
        }
    }

    companion object {
        private val ACTIONS = setOf(Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
