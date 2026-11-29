package com.suibian.app.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.suibian.app.MainActivity

/**
 * 通知（技术文档 8.4 的渠道表）。审计收紧-2：出门提醒从 TODO 变成真发。
 * 渠道：depart（高优先级、带声音）/ update / risk / ongoing / review —— W2 起逐个补。
 * POST_NOTIFICATIONS（API 33+）未授予时静默跳过 —— 不给权限的降级体验按 10.5 在 App 内展示。
 */
object NotificationHelper {
    const val CHANNEL_DEPART = "depart"
    private const val CHANNEL_DEPART_ALARM = "depart_alarm"
    private const val DEPART_NOTIFICATION_ID = 1

    fun canShowDepart(context: Context): Boolean {
        ensureChannels(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        return NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL_DEPART)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DEPART,
                "该出门了",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "按出发时刻计算的出门提醒"
                // 出门提醒是强打断：默认单次短震不够，改成三段递进长震（用户在设置里改过振动则以用户为准）
                vibrationPattern = longArrayOf(0, 500, 250, 500, 250, 800)
            },
        )
    }

    private fun fullScreenAllowed(manager: NotificationManager): Boolean =
        Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent()

    internal fun fullScreenAllowed(context: Context): Boolean =
        fullScreenAllowed(context.getSystemService(NotificationManager::class.java))

    internal fun fullScreenSettings(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT)
            .setData(Uri.fromParts("package", context.packageName, null))

    internal fun canRingFullScreen(context: Context): Boolean {
        if (!canShowDepart(context)) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!fullScreenAllowed(manager) || manager.getNotificationChannel(CHANNEL_DEPART).importance <
            NotificationManager.IMPORTANCE_HIGH
        ) return false
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_DEPART_ALARM, "出门响铃", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "锁屏出门闹钟，使用系统闹钟音量"
                setSound(
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
                )
                vibrationPattern = longArrayOf(0, 500, 250, 500)
            },
        )
        return manager.getNotificationChannel(CHANNEL_DEPART_ALARM).importance >= NotificationManager.IMPORTANCE_HIGH
    }

    internal fun notifyDepart(
        context: Context,
        accountKey: String,
        planId: String,
        title: String,
        text: String,
        ring: DepartureRing? = null,
        showRingingSettings: Boolean = false,
    ): Boolean {
        if (!canShowDepart(context)) return false
        val tag = reminderTag(accountKey, planId)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val fullScreen = ring?.let {
            PendingIntent.getActivity(context, 0, ringIntent(context, RingingActivity::class.java, it), flags)
        }
        val contentIntent = fullScreen ?: PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).setData(Uri.fromParts("suibian-plan", tag, null)), flags,
        )
        val notification = NotificationCompat.Builder(context, if (fullScreen == null) CHANNEL_DEPART else CHANNEL_DEPART_ALARM)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setAutoCancel(fullScreen == null)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // 声明为闹钟类：vivo/OriginOS 的"智能分类"会把无类别的通知判成 !priority 静默拦截
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .apply {
                if (ring != null) {
                    setFullScreenIntent(checkNotNull(fullScreen), true)
                }
                val manager = context.getSystemService(NotificationManager::class.java)
                if (showRingingSettings && !fullScreenAllowed(manager)) {
                    addAction(0, "去设置开启响铃", PendingIntent.getActivity(context, 0, fullScreenSettings(context), flags))
                }
            }.build()
        try {
            NotificationManagerCompat.from(context).notify(tag, DEPART_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            return false
        }
        return true
    }

    internal fun cancelDepart(context: Context, accountKey: String, planId: String) {
        NotificationManagerCompat.from(context).cancel(reminderTag(accountKey, planId), DEPART_NOTIFICATION_ID)
    }

    internal fun cancelAccountDepartures(context: Context, accountKey: String) =
        cancelDepartures(context) { it.startsWith("$DEPART_TAG_PREFIX$accountKey:") }

    internal fun cancelLegacyDepartures(context: Context) =
        cancelDepartures(context) { !it.startsWith(DEPART_TAG_PREFIX) }

    private fun cancelDepartures(context: Context, matches: (String) -> Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        for (notification in manager.activeNotifications) {
            val tag = notification.tag ?: continue
            if (notification.id == DEPART_NOTIFICATION_ID && matches(tag)) manager.cancel(tag, notification.id)
        }
    }

    private fun ringIntent(context: Context, target: Class<*>, ring: DepartureRing) =
        Intent(context, target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .setData(Uri.fromParts(
                "suibian-ring", reminderTag(checkNotNull(ring.session.accountKey), ring.planId),
                "${ring.session.sessionId}:${ring.version}:${ring.triggerAt}",
            ))
            .putExtra(AlarmScheduler.EXTRA_ACCOUNT_KEY, ring.session.accountKey)
            .putExtra(AlarmScheduler.EXTRA_SESSION_ID, ring.session.sessionId)
            .putExtra(AlarmScheduler.EXTRA_PLAN_ID, ring.planId)
            .putExtra(AlarmScheduler.EXTRA_PLAN_VERSION, ring.version)
            .putExtra(AlarmScheduler.EXTRA_TRIGGER_AT, ring.triggerAt)

}

private const val DEPART_TAG_PREFIX = "depart:"
internal fun reminderTag(accountKey: String, planId: String): String = "$DEPART_TAG_PREFIX$accountKey:$planId"
