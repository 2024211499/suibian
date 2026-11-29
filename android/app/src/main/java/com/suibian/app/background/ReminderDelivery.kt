package com.suibian.app.background

import android.content.Context
import android.widget.Toast
import androidx.room.withTransaction
import com.suibian.app.BuildConfig
import com.suibian.app.data.api.AccountSession
import com.suibian.app.data.api.AccountSessions
import com.suibian.app.data.db.AppDatabase
import com.suibian.app.data.db.AlarmEntity
import com.suibian.app.data.db.PlanOperationLock
import com.suibian.app.data.db.UNCLAIMED_ACCOUNT
import com.suibian.app.deployment.DepartureReminderMode
import com.suibian.app.executor.ActionType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ReminderDelivery @Inject constructor(
    @ApplicationContext private val context: Context,
    private val scheduler: AlarmScheduler,
    private val database: AppDatabase,
    private val operations: PlanOperationLock,
    private val ringing: DepartureRinging,
    private val sessions: AccountSessions,
) {
    private val migrationCleanup = Mutex()
    private var legacyCleaned = false

    internal suspend fun cleanLegacyRegistrations() = migrationCleanup.withLock {
        if (legacyCleaned) return@withLock
        database.alarmDao().forAccount(UNCLAIMED_ACCOUNT).forEach(scheduler::cancelLegacy)
        NotificationHelper.cancelLegacyDepartures(context)
        legacyCleaned = true
    }

    internal suspend fun deactivate(account: AccountSession) {
        try {
            ringing.pause(account)
            NotificationHelper.cancelAccountDepartures(context, checkNotNull(account.accountKey))
        } finally {
            scheduler.pauseAccount(account)
        }
    }

    suspend fun restore(expected: AccountSession? = sessions.session.value) = withContext(Dispatchers.IO) {
        cleanLegacyRegistrations()
        val account = expected ?: return@withContext
        val key = account.accountKey ?: return@withContext
        if (!sessions.isCurrent(account)) return@withContext
        val alarms = database.alarmDao()
        val now = System.currentTimeMillis()
        for (alarm in AlarmRebuild.pendingForRebuild(alarms.pending(key, now), now)) {
            sessions.withAccount(account) {
                operations.forPlan(key, alarm.planId).withLock {
                    if (!isCurrent(alarm)) return@withLock
                    val version = alarm.planVersion
                    if (version != null && alarm.kind == AlarmScheduler.KIND_DEPART &&
                        recordedDepartureMode(key, alarm.planId, version, alarm.ringEnabled) == DepartureReminderMode.NONE
                    ) {
                        scheduler.cancelDeparture(account, alarm.planId, version)
                        ringing.cancel(account, alarm.planId, version)
                        return@withLock
                    }
                    val result = scheduler.restore(account, alarm) ?: return@withLock
                    if (version == null || alarm.kind != AlarmScheduler.KIND_DEPART) return@withLock
                    val (ok, detail) = when {
                        !NotificationHelper.canShowDepart(context) -> false to "出门通知已关闭，恢复后可重试提醒"
                        result == ReminderSchedule.EXACT -> true to "已设置准点出门提醒"
                        result == ReminderSchedule.APPROXIMATE -> true to "已设置近似提醒，可能晚几分钟"
                        else -> false to "系统提醒暂未恢复，可单独重试"
                    }
                    updateLog(key, alarm.planId, version, alarm.triggerAt, ok, detail)
                }
                true
            } ?: return@withContext
        }
        for (alarm in alarms.overdueDepartures(key, now - REMINDER_WINDOW_MILLIS)) {
            val version = alarm.planVersion ?: continue
            sessions.withAccount(account) {
                operations.forPlan(key, alarm.planId).withLock {
                    if (isCurrent(alarm) && alarms.byKind(key, alarm.planId, alarm.kind) == alarm) {
                        updateLog(key, alarm.planId, version, alarm.triggerAt, false, "未确认在预定时段派发，可重新选择提醒时间")
                    }
                }
                true
            } ?: return@withContext
        }
    }

    internal suspend fun deliver(
        accountKey: String, sessionId: String, planId: String, action: String, triggerAt: Long, version: Int?, ringEnabled: Boolean,
    ): Boolean {
        val account = sessions.session.value?.takeIf {
            it.matchesReminder(accountKey, sessionId, System.currentTimeMillis())
        } ?: return false
        return sessions.withAccount(account) { key ->
            operations.forPlan(key, planId).withLock {
                if (!scheduler.consume(key, planId, action, triggerAt, version, ringEnabled)) return@withLock false
                when (action) {
                    AlarmScheduler.ACTION_DEPART -> dispatchDeparture(account, key, planId, triggerAt, version, ringEnabled)
                    AlarmScheduler.ACTION_TICK -> if (BuildConfig.DEBUG) withContext(Dispatchers.Main) {
                        Toast.makeText(context, "tick 已触发", Toast.LENGTH_SHORT).show()
                    }
                }
                true
            }
        } ?: false
    }

    private suspend fun dispatchDeparture(
        account: AccountSession, key: String, planId: String, triggerAt: Long, version: Int?, ringEnabled: Boolean,
    ) {
        val mode = if (version == null) DepartureReminderMode.NOTIFICATION
            else recordedDepartureMode(key, planId, version, ringEnabled)
        if (mode == DepartureReminderMode.NONE) return
        val canRing = mode == DepartureReminderMode.FULL_SCREEN
        val ring = version?.takeIf { canRing }?.let { DepartureRing(planId, it, triggerAt, account) }
            ?.takeIf { NotificationHelper.canRingFullScreen(context) }
        if (ring != null) ringing.begin(ring)
        val submitted = NotificationHelper.notifyDepart(
            context, key, planId, "该出门了", "已到计划的出门提醒时间", ring, showRingingSettings = canRing,
        )
        if (!submitted && ring != null) ringing.stop(ring)
        if (version != null) {
            val detail = if (submitted) "出门提醒已提交给系统通知" else "到点时通知被关闭，请开启通知并重新选择提醒时间"
            updateLog(key, planId, version, triggerAt, submitted, detail)
        }
    }

    private suspend fun recordedDepartureMode(key: String, planId: String, version: Int, ringEnabled: Boolean): DepartureReminderMode {
        val receipt = database.actionLogDao().latestByAction(key, "deployment:$version:$planId", ActionType.ALARM_SET.name)
        return departureDispatchMode(receipt?.payloadSummary, receipt?.decision, ringEnabled)
    }

    private suspend fun isCurrent(alarm: AlarmEntity): Boolean = alarm.planVersion == null ||
        database.planDao().currentByPlanId(alarm.accountKey, alarm.planId)?.version == alarm.planVersion

    private suspend fun updateLog(key: String, planId: String, version: Int, triggerAt: Long, ok: Boolean, detail: String) {
        database.withTransaction {
            val log = database.actionLogDao()
            val row = log.latestByAction(key, "deployment:$version:$planId", ActionType.ALARM_SET.name) ?: return@withTransaction
            if (!matchesReminderTime(row.payloadSummary, version, triggerAt)) return@withTransaction
            val decision = if (ok) "done" else "failed"
            val evidence = buildJsonObject { put("detail", detail) }.toString()
            if (row.decision != decision || row.evidenceJson != evidence) {
                log.insert(row.copy(decision = decision, evidenceJson = evidence, ts = System.currentTimeMillis()))
            }
        }
    }
}

internal fun departureDispatchMode(payload: String?, decision: String?, ringEnabled: Boolean): DepartureReminderMode {
    val spec = payload?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
    val mode = (spec?.get("reminderMode") as? JsonPrimitive)?.contentOrNull
    return when {
        decision == "undone" || mode == DepartureReminderMode.NONE.name -> DepartureReminderMode.NONE
        ringEnabled && mode == DepartureReminderMode.FULL_SCREEN.name &&
            decision in setOf("confirmed", "done") -> DepartureReminderMode.FULL_SCREEN
        else -> DepartureReminderMode.NOTIFICATION
    }
}

internal fun matchesReminderTime(payload: String, version: Int, triggerAt: Long): Boolean {
    val spec = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return false
    return (spec["version"] as? JsonPrimitive)?.intOrNull == version &&
        (spec["reminderAt"] as? JsonPrimitive)?.longOrNull == triggerAt
}
