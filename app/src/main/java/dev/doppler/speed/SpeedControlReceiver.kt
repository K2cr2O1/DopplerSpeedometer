package dev.doppler.speed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 通知栏「结束」按钮的回调，直接停掉前台服务。 */
class SpeedControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            SpeedService.ACTION_STOP -> SpeedService.stop(context)
        }
    }
}
