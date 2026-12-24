package com.ljs.homecam

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/** 15 分钟检查一次：如果本机录制开关为开而录制服务被系统/厂商清理掉了，就自动重新拉起 */
class KeepAliveJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        try {
            if (CamService.instance == null) {
                if (Prefs.recordingDesired(this)) {
                    CamService.start(this)
                } else {
                    // 没在录制也保活「待机」服务（随时可查电量/充电功率/状态）
                    CamService.startStandby(this)
                }
            }
        } catch (_: Exception) {
        }
        schedule(this)
        jobFinished(params, false)
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 7201
        fun schedule(ctx: Context) {
            try {
                val jm = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                if (jm.getPendingJob(JOB_ID) != null) return
                val comp = ComponentName(ctx, KeepAliveJobService::class.java)
                val job = JobInfo.Builder(JOB_ID, comp)
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(true)
                    .build()
                jm.schedule(job)
            } catch (_: Exception) {
            }
        }
    }
}
