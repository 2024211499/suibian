package com.suibian.app.deployment

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.room.withTransaction
import com.suibian.app.background.AlarmScheduler
import com.suibian.app.data.api.AccountSession
import com.suibian.app.data.api.AccountSessions
import com.suibian.app.data.db.ActionLogEntity
import com.suibian.app.data.db.AppDatabase
import com.suibian.app.data.db.PlanEntity
import com.suibian.app.data.db.PlanOperationLock
import com.suibian.app.domain.PlanEvent
import com.suibian.app.domain.PlanStateMachine
import com.suibian.app.domain.PlanStatus
import com.suibian.app.executor.Action
import com.suibian.app.executor.ActionGateway
import com.suibian.app.executor.ActionType
import com.suibian.app.executor.CalendarWriterExecutor
import com.suibian.app.executor.DepartReminderExecutor
import com.suibian.app.executor.ExecutionReceipt
import com.suibian.app.executor.SubmitResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlanDeployment @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val calendar: CalendarWriterExecutor,
    reminder: DepartReminderExecutor,
    private val json: Json,
    private val planOperations: PlanOperationLock,
    private val sessions: AccountSessions,
) {
    private val plans = database.planDao()
    private val log = database.actionLogDao()
    private val gateway = ActionGateway(
        executors = listOf(calendar, reminder).associateBy { it.type },
        autonomyProvider = { "L0" },
        permissionChecker = { type -> type != ActionType.CALENDAR_WRITE || canAccessCalendar() },
        executedChecker = { action ->
            log.latestByAction(action.accountKey, action.batchId, action.type.name)?.decision == "done"
        },
        logSink = { action, decision -> update(action, decision) },
        finishSink = { action, receipt ->
            database.withTransaction {
                update(action, when {
                    receipt.ok -> "done"
                    receipt.needsReview || action.calendarRecovery -> "calendar_review"
                    else -> "failed"
                }, receipt)
                if (receipt.ok && action.type == ActionType.CALENDAR_WRITE) supersedeCalendarHistory(action)
                val rows = latestActions(action.accountKey, action.batchId)
                recordedSpec(rows)?.let { finalizeIfComplete(action.accountKey, it, rows) }
            }
        },
    )

    fun canAccessCalendar(): Boolean = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        .all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    suspend fun writableCalendars() = calendar.writableCalendars()

    internal suspend fun hasLegacyReminder(account: AccountSession, planId: String): Boolean =
        hasLegacyReminder(checkNotNull(account.accountKey), planId)

    private suspend fun hasLegacyReminder(key: String, planId: String): Boolean =
        database.alarmDao().legacyForPlan(key, planId).any { it.kind == AlarmScheduler.KIND_DEPART }

    internal suspend fun actions(account: AccountSession, planId: String, version: Int): List<ActionLogEntity> =
        inPlan(account, planId) { key ->
            database.withTransaction {
                val batchId = "deployment:$version:$planId"
                val existingReminder = log.latestByAction(key, batchId, ActionType.ALARM_SET.name)
                if (existingReminder?.decision == "done" && hasLegacyReminder(key, planId)) {
                    log.insert(existingReminder.copy(
                        decision = "failed",
                        evidenceJson = buildJsonObject { put("detail", "旧提醒的版本无法校验，请重新设置") }.toString(),
                    ))
                }
                val rows = latestActions(key, batchId)
                recordedSpec(rows)?.let { finalizeIfComplete(key, it, rows) }
                rows
            }
        }

    internal fun observeHistory(account: AccountSession, planId: String) =
        log.observeForPlan(checkNotNull(account.accountKey), planId)

    private suspend fun latestActions(key: String, batchId: String): List<ActionLogEntity> = log.byBatch(key, batchId)
        .groupBy { it.actionType }.values.map { rows -> rows.maxBy { it.id } }

    fun recordedSpec(rows: List<ActionLogEntity>): DeploymentSpec? = rows.firstOrNull()?.let { row ->
        runCatching { json.decodeFromString<DeploymentSpec>(row.payloadSummary) }.getOrNull()
    }

    internal suspend fun confirm(
        account: AccountSession, spec: DeploymentSpec, only: ActionType? = null, calendarAbsenceConfirmed: Boolean = false,
    ): List<ActionLogEntity> = inPlan(account, spec.planId) { key ->
        val previous = recordedSpec(latestActions(key, spec.batchId))
        val (current, selected) = database.withTransaction { prepare(key, spec, only) }
        val shouldCancel = spec.reminderMode == DepartureReminderMode.NONE ||
            (previous?.reminderMode == DepartureReminderMode.FULL_SCREEN && spec.reminderMode != previous.reminderMode)
        if (only != ActionType.CALENDAR_WRITE && shouldCancel) {
            val result = gateway.undoWithReceipt(spec.toAction(ActionType.ALARM_SET, "L2").copy(session = account))
            check(result.ok) { "暂时无法取消旧出门提醒，请重试" }
        }
        val graph = json.parseToJsonElement(current.json).jsonObject
        val autonomy = (graph["autonomy"] as? JsonPrimitive)?.content ?: "L2"
        for (type in selected) {
            currentPlan(key, spec)
            if (log.latestByAction(key, spec.batchId, type.name)?.decision == "done") continue
            val calendarHistory = if (type == ActionType.CALENDAR_WRITE) {
                log.historyForPlan(key, spec.planId).filter { it.actionType == type.name }
            } else emptyList()
            val recoveringCalendar = calendarHistory.any { it.decision in unresolvedCalendarWrites }
            val action = spec.toAction(type, autonomy).copy(
                session = account,
                calendarRecovery = recoveringCalendar,
                calendarAbsenceConfirmed = recoveringCalendar && calendarAbsenceConfirmed,
                legacyCalendarMarker = calendarHistory.any {
                    it.legacyCalendarMarker && it.decision in (unresolvedCalendarWrites + "done")
                },
            )
            val result = gateway.submit(action, confirmed = true)
            if (result is SubmitResult.Rejected && result.reason != "rejected_already_executed") {
                val detail = when (result.reason) {
                    "rejected_permission" -> "未获得日历读写权限，计划已保留，可授权后重试"
                    "autonomy_L0_notify_only", "autonomy_L1_manual" -> "当前计划的自主等级要求手动执行"
                    else -> "此动作未执行，请检查计划设置后重试"
                }
                update(action, if (recoveringCalendar) "calendar_review" else "failed", ExecutionReceipt(false, detail = detail))
            }
        }
        val rows = latestActions(key, spec.batchId)
        finalizeIfComplete(key, spec, rows)
        rows
    }

    private suspend fun prepare(key: String, spec: DeploymentSpec, only: ActionType?): Pair<PlanEntity, List<ActionType>> {
        val current = currentPlan(key, spec)
        deployedStatus(current.status)
        val oldRows = latestActions(key, spec.batchId).associateBy { it.actionType }
        check(oldRows.values.none { it.decision == "undo_pending" }) { "请先在操作记录中核对上次撤销" }
        val previous = recordedSpec(oldRows.values.toList())
        val selected = deploymentSelection(only, spec.reminderMode)
        require(selected.isNotEmpty()) { "请至少选择一个部署动作" }
        if (ActionType.CALENDAR_WRITE in selected) {
            check(log.historyForPlan(key, spec.planId).none {
                it.actionType == ActionType.CALENDAR_WRITE.name && it.decision == "undo_pending"
            }) { "请先在操作记录中核对上次撤销" }
        }
        if (previous != null) {
            val calendarFieldsMatch = spec.copy(reminderAt = previous.reminderAt, reminderMode = previous.reminderMode) == previous
            val reminderFieldsMatch = spec.reminderAt == previous.reminderAt && spec.reminderMode == previous.reminderMode
            require(oldRows[ActionType.CALENDAR_WRITE.name]?.decision !in (unresolvedCalendarWrites + "done") || calendarFieldsMatch) {
                "日历已有写入记录，请先核对或撤销原事件"
            }
            require(oldRows[ActionType.ALARM_SET.name]?.decision != "done" || reminderFieldsMatch) {
                "该版本已有出门提醒，请先撤销再修改"
            }
            if (only == ActionType.CALENDAR_WRITE) require(reminderFieldsMatch) { "重试日历时请保留原提醒时间" }
            if (only == ActionType.ALARM_SET) require(calendarFieldsMatch) { "重试提醒时请保留原日历设置" }
        }
        val payload = json.encodeToString(DeploymentSpec.serializer(), spec)
        for (type in deploymentTypes) {
            val old = oldRows[type.name]
            val skippedReminder = type == ActionType.ALARM_SET && spec.reminderMode == DepartureReminderMode.NONE &&
                only != ActionType.CALENDAR_WRITE
            if (old == null || (old.decision == "undone" && type in selected)) {
                log.insert(ActionLogEntity(
                    ts = System.currentTimeMillis(), planId = spec.planId, batchId = spec.batchId,
                    actionType = type.name, tier = type.tier.name, payloadSummary = payload,
                    decision = "pending", evidenceJson = "{}", undoData = "", accountKey = key,
                ))
            } else if (skippedReminder && old.decision in setOf("failed", "confirmed")) {
                log.insert(old.copy(
                    ts = System.currentTimeMillis(), payloadSummary = payload, decision = "pending",
                    evidenceJson = "{}", undoData = "",
                ))
            } else if (old.payloadSummary != payload) {
                log.insert(old.copy(payloadSummary = payload))
            }
        }
        return current to selected
    }

    private suspend fun currentPlan(key: String, spec: DeploymentSpec): PlanEntity =
        plans.currentByPlanId(key, spec.planId)?.takeIf { it.version == spec.version }
            ?: throw IllegalStateException("已保存计划的版本有变化，请重新打开当前版本")

    private suspend fun finalizeIfComplete(key: String, spec: DeploymentSpec, rows: List<ActionLogEntity>) {
        if (!deploymentCanFinalize(rows, spec.reminderMode)) return
        val current = plans.currentByPlanId(key, spec.planId) ?: return
        if (current.version != spec.version || current.status !in setOf("DRAFT", "CANDIDATES")) return
        val status = deployedStatus(current.status).name
        val deployedGraph = buildJsonObject {
            json.parseToJsonElement(current.json).jsonObject.forEach { (key, value) -> put(key, value) }
            put("title", spec.title)
            put("date", spec.toForm().date)
            put("status", status)
        }
        check(plans.updateDeploymentStatus(
            key, current.planId, current.version, current.status, status, deployedGraph.toString(), System.currentTimeMillis(),
        ) == 1) { "计划已更新，请重新打开后核对已执行的动作" }
    }

    private suspend fun supersedeCalendarHistory(action: Action) {
        val current = checkNotNull(log.latestByAction(action.accountKey, action.batchId, action.type.name))
        log.historyForPlan(action.accountKey, action.planId).filter {
            it.id < current.id && it.actionType == action.type.name && it.decision in (unresolvedCalendarWrites + "done")
        }.forEach { log.insert(it.copy(decision = "superseded")) }
    }

    internal suspend fun undoCalendar(account: AccountSession, planId: String, currentVersion: Int, recordId: Long): ExecutionReceipt =
        inPlan(account, planId) { key ->
            val record = log.byId(key, recordId)
            if (record == null || record.planId != planId || record.actionType != ActionType.CALENDAR_WRITE.name) {
                return@inPlan ExecutionReceipt(false, detail = "找不到该计划的日历操作")
            }
            if (record.decision == "undone") return@inPlan ExecutionReceipt(true, detail = "该日历事件已撤销")
            val spec = recordedSpec(listOf(record))
            val current = plans.currentByPlanId(key, planId)
            val target = calendarUndoCandidate(log.historyForPlan(key, planId))
            if (spec == null || current?.version != currentVersion || spec.version > currentVersion || target?.id != recordId) {
                return@inPlan ExecutionReceipt(false, detail = "这是旧记录或缺少可核对的日历事件")
            }
            log.insert(record.copy(ts = System.currentTimeMillis(), decision = "undo_pending", evidenceJson = "{}"))
            val result = gateway.undoWithReceipt(Action(
                type = ActionType.CALENDAR_WRITE,
                payload = buildJsonObject { put("undoData", record.undoData) },
                batchId = record.batchId,
                planId = planId,
                session = account,
                legacyCalendarMarker = record.legacyCalendarMarker,
            ))
            log.insert(record.copy(
                ts = System.currentTimeMillis(),
                decision = if (result.ok) "undone" else "done",
                evidenceJson = buildJsonObject { put("detail", result.detail) }.toString(),
            ))
            result
        }

    internal suspend fun undoDeparture(account: AccountSession, planId: String, version: Int, recordId: Long): ExecutionReceipt =
        inPlan(account, planId) { key ->
            check(plans.currentByPlanId(key, planId)?.version == version) { "计划版本已变化" }
            val batchId = "deployment:$version:$planId"
            val row = log.latestByAction(key, batchId, ActionType.ALARM_SET.name)
            if (row?.id != recordId || row.decision !in setOf("done", "failed", "confirmed")) {
                return@inPlan ExecutionReceipt(false, detail = "出门提醒已变化，请重新核对")
            }
            val action = Action(ActionType.ALARM_SET, buildJsonObject { put("version", version) }, batchId, planId, session = account)
            val result = gateway.undoWithReceipt(action)
            if (result.ok) update(action, "undone", result)
            result
        }

    private suspend fun <T : Any> inPlan(account: AccountSession, planId: String, action: suspend (String) -> T): T =
        withContext(Dispatchers.IO) {
            checkNotNull(sessions.withAccount(account) { key ->
                planOperations.forPlan(key, planId).withLock { action(key) }
            }) { "账号已切换，请重新打开计划" }
        }

    private fun deployedStatus(status: String): PlanStatus = when (status) {
        "DRAFT" -> PlanStateMachine.reduce(PlanStatus.DRAFT, PlanEvent.Confirm).first
        "CANDIDATES" -> PlanStateMachine.reduce(PlanStatus.CANDIDATES, PlanEvent.PickCandidate).first
        "DEPLOYED" -> PlanStatus.DEPLOYED
        else -> throw IllegalStateException("当前计划状态暂时无法部署")
    }

    private suspend fun update(action: Action, decision: String, receipt: ExecutionReceipt? = null) {
        val row = checkNotNull(log.latestByAction(action.accountKey, action.batchId, action.type.name))
        log.insert(row.copy(
            ts = System.currentTimeMillis(),
            decision = decision,
            undoData = receipt?.undoData.orEmpty(),
            evidenceJson = buildJsonObject { put("detail", receipt?.detail.orEmpty()) }.toString(),
            legacyCalendarMarker = if (action.type == ActionType.CALENDAR_WRITE && receipt?.ok == true) {
                receipt.legacyCalendarMarker
            } else row.legacyCalendarMarker,
        ))
    }

}
