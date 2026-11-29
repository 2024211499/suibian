package com.suibian.app.background

import android.content.Context
import com.suibian.app.data.api.AccountSession
import com.suibian.app.data.api.AccountSessions
import com.suibian.app.data.db.AppDatabase
import com.suibian.app.data.db.PlanOperationLock
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.sync.withLock

internal data class DepartureRing(val planId: String, val version: Int, val triggerAt: Long, val session: AccountSession)

internal fun canSnoozeDeparture(ring: DepartureRing, currentVersion: Int?, pending: Boolean): Boolean =
    ring.version == currentVersion && !pending

internal fun snoozedDepartureAt(now: Long): Long = now + 5 * 60_000L

@Singleton
class DepartureRinging @Inject constructor(
    @ApplicationContext private val context: Context,
    private val scheduler: AlarmScheduler,
    private val database: AppDatabase,
    private val operations: PlanOperationLock,
    private val sessions: AccountSessions,
) {
    private val active = MutableStateFlow<DepartureRing?>(null)
    internal val current = active.asStateFlow()

    internal fun begin(ring: DepartureRing) {
        val previous = active.getAndUpdate { ring }
        if (previous != null && (previous.planId != ring.planId || previous.session !== ring.session)) {
            NotificationHelper.cancelDepart(context, checkNotNull(previous.session.accountKey), previous.planId)
        }
    }

    internal fun stop(ring: DepartureRing) {
        if (active.compareAndSet(ring, null)) {
            NotificationHelper.cancelDepart(context, checkNotNull(ring.session.accountKey), ring.planId)
        }
    }

    internal fun cancel(account: AccountSession, planId: String, version: Int) {
        active.value?.takeIf { it.session === account && it.planId == planId && it.version == version }?.let(::stop)
        NotificationHelper.cancelDepart(context, checkNotNull(account.accountKey), planId)
    }

    internal fun pause(account: AccountSession) {
        active.value?.takeIf { it.session === account }?.let(::stop)
    }

    internal suspend fun snooze(ring: DepartureRing): String? = sessions.withAccount(ring.session) { key ->
        operations.forPlan(key, ring.planId).withLock {
            if (active.value != ring) return@withLock null
            val version = database.planDao().currentByPlanId(key, ring.planId)?.version
            val pending = database.alarmDao().byKind(key, ring.planId, AlarmScheduler.KIND_DEPART) != null
            if (!canSnoozeDeparture(ring, version, pending)) {
                stop(ring)
                return@withLock null
            }
            val result = scheduler.scheduleSnooze(ring.session, snoozedDepartureAt(System.currentTimeMillis()), ring.planId, ring.version)
            if (result != ReminderSchedule.EXACT) return@withLock "无法准时贪睡，请检查精确闹钟权限"
            stop(ring)
            null
        }
    }
}
