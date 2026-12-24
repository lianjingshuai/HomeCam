package com.ljs.homecam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            KeepAliveJobService.schedule(context)
            try {
                if (Prefs.recordingDesired(context)) {
                    // 之前点过「开始录制」（录制中）才开机自动续录
                    ContextCompat.startForegroundService(
                        context, Intent(context, CamService::class.java).setAction(CamService.ACTION_RECORD)
                    )
                } else {
                    // 开机后恢复「待机」服务，随时可查电量/充电功率/状态
                    ContextCompat.startForegroundService(
                        context, Intent(context, CamService::class.java).setAction(CamService.ACTION_STANDBY)
                    )
                }
            } catch (_: Exception) {
            }
        }
    }
}
