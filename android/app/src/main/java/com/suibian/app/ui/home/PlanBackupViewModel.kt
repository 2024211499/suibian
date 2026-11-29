package com.suibian.app.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suibian.app.data.api.AccountSession
import com.suibian.app.data.api.AccountSessions
import com.suibian.app.data.api.PlanBackupApi
import com.suibian.app.data.api.PlanBackupDocument
import com.suibian.app.data.api.PlanBackupSummary
import com.suibian.app.data.api.PlanBackupWrite
import com.suibian.app.data.db.AppDatabase
import com.suibian.app.data.db.PlanEntity
import com.suibian.app.data.db.PlanOperationLock
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import retrofit2.HttpException

@HiltViewModel
class PlanBackupViewModel @Inject constructor(
    private val api: PlanBackupApi,
    private val sessions: AccountSessions,
    private val planOperations: PlanOperationLock,
    private val json: Json,
    database: AppDatabase,
) : ViewModel() {
    private val plans = database.planDao()
    private val panel = MutableStateFlow<PlanBackupPanel?>(null)
    internal val state = panel.asStateFlow()
    private var request: Job? = null

    init {
        viewModelScope.launch {
            sessions.session.collect { current ->
                if (panel.value?.account !== current) {
                    request?.cancel()
                    panel.value = null
                }
            }
        }
    }

    internal fun open(account: AccountSession) {
        if (account.accountKey == null || !sessions.isCurrent(account)) return
        panel.value = PlanBackupPanel(account)
        refresh(account)
    }

    internal fun close(account: AccountSession) {
        if (panel.value?.account !== account) return
        panel.value = null
        request?.cancel()
    }

    internal fun refresh(account: AccountSession) = runRequest(account) {
        val backups = api.list(account)
        update(account) { it.copy(backups = backups, loaded = true) }
    }

    internal fun selectUpload(account: AccountSession, local: SavedHomePlan) {
        update(account) {
            if (it.busy || !it.loaded || local.entity.accountKey != account.accountKey) it else {
                val remote = it.backups.firstOrNull { backup -> backup.planId == local.entity.planId }
                it.copy(selection = BackupSelection.Upload(local, remote), message = null)
            }
        }
    }

    internal fun selectRestore(account: AccountSession, summary: PlanBackupSummary) = runRequest(account) {
        val document = api.read(summary.planId, account)
        if (document.backup.planId == summary.planId && document.backup.revision == summary.revision) {
            update(account) { it.copy(selection = BackupSelection.Restore(document)) }
        } else {
            update(account) { it.copy(loaded = false, message = "云备份已更新，请刷新列表后重新选择。") }
        }
    }

    internal fun dismissSelection(account: AccountSession) = update(account) { it.copy(selection = null) }

    internal fun confirm(account: AccountSession) {
        val current = panel.value?.takeIf { it.account === account } ?: return
        val selection = current.selection ?: return
        runRequest(account) {
            when (selection) {
                is BackupSelection.Upload -> upload(account, selection)
                is BackupSelection.Restore -> restore(account, selection.document)
            }
        }
    }

    private suspend fun upload(account: AccountSession, selection: BackupSelection.Upload) {
        val selected = selection.local.entity
        val key = checkNotNull(account.accountKey)
        val current = plans.currentByPlanId(key, selected.planId)
        if (current?.version != selected.version || current.json != selected.json) {
            update(account) { it.copy(message = "本机计划已更新，请重新选择。") }
            return
        }
        val backup = api.write(
            selected.planId, PlanBackupWrite(selection.remote?.revision ?: 0, selected.json), account,
        )
        check(backup.planId == selected.planId && backup.version == selected.version)
        update(account) {
            val backups = (it.backups.filterNot { item -> item.planId == backup.planId } + backup)
                .sortedWith(compareByDescending<PlanBackupSummary> { item -> item.updatedAt }.thenBy { item -> item.planId })
            it.copy(backups = backups, message = "已备份「${selection.local.title}」。")
        }
    }

    private suspend fun restore(account: AccountSession, document: PlanBackupDocument) {
        val incoming = document.toLocalPlan(checkNotNull(account.accountKey), System.currentTimeMillis(), json)
        val outcome = sessions.withAccount(account) { key ->
            planOperations.forPlan(key, incoming.planId).withLock {
                val current = plans.currentByPlanId(key, incoming.planId)
                val decision = restoreDecision(current, incoming, json)
                if (decision == RestoreDecision.SAVE && !plans.saveCurrent(incoming, current?.version)) {
                    RestoreDecision.CONFLICT
                } else decision
            }
        } ?: return
        val message = when (outcome) {
            RestoreDecision.SAVE -> "计划已恢复到本机。可打开计划确认部署日历或提醒。"
            RestoreDecision.ALREADY_PRESENT -> "本机已有相同的计划。"
            RestoreDecision.CONFLICT -> "本机已有较新的版本，或同版本内容不同。本机计划已保留。"
        }
        update(account) { it.copy(message = message) }
    }

    private fun runRequest(account: AccountSession, action: suspend () -> Unit) {
        val current = panel.value?.takeIf { it.account === account } ?: return
        if (current.busy || !sessions.isCurrent(account)) return
        update(account) { it.copy(busy = true, message = null, selection = null) }
        request = viewModelScope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: HttpException) {
                ensureActive()
                val code = errorCode(error)
                val message = when {
                    code == "plan_version_conflict" -> "云端已有较新的计划，已保留云备份。"
                    error.code() == 409 || code == "backup_not_found" -> "云备份已变化，请刷新列表后重新选择。"
                    error.code() in setOf(404, 405) -> "当前服务尚未开放计划云备份。"
                    error.code() == 422 -> "计划格式或大小不符合备份要求。"
                    else -> "暂时无法访问云备份，请重试。"
                }
                update(account) {
                    it.copy(message = message, loaded = it.loaded && error.code() !in setOf(404, 405, 409))
                }
            } catch (_: Exception) {
                ensureActive()
                update(account) { it.copy(message = "操作暂时未确认，可刷新云备份列表后重试。") }
            } finally {
                if (isActive) update(account) { it.copy(busy = false) }
            }
        }
    }

    private fun errorCode(error: HttpException): String? = runCatching {
        val body = error.response()?.errorBody()?.use { it.string() } ?: return@runCatching null
        val detail = json.parseToJsonElement(body).jsonObject["detail"] as? JsonObject
        (detail?.get("code") as? JsonPrimitive)?.contentOrNull
    }.getOrNull()

    private fun update(account: AccountSession, change: (PlanBackupPanel) -> PlanBackupPanel) {
        panel.update { if (it?.account === account && sessions.isCurrent(account)) change(it) else it }
    }
}

internal data class PlanBackupPanel(
    val account: AccountSession,
    val backups: List<PlanBackupSummary> = emptyList(),
    val busy: Boolean = false,
    val loaded: Boolean = false,
    val selection: BackupSelection? = null,
    val message: String? = null,
)

internal sealed interface BackupSelection {
    data class Upload(val local: SavedHomePlan, val remote: PlanBackupSummary?) : BackupSelection
    data class Restore(val document: PlanBackupDocument) : BackupSelection
}

internal fun PlanBackupDocument.toLocalPlan(accountKey: String, now: Long, json: Json): PlanEntity {
    val plan = HomePlan.from(json.parseToJsonElement(planJson).jsonObject, json)
    require(plan.summary.id == backup.planId && plan.summary.version == backup.version)
    return plan.toEntity(now, accountKey).copy(json = planJson)
}

internal enum class RestoreDecision { SAVE, ALREADY_PRESENT, CONFLICT }

internal fun restoreDecision(current: PlanEntity?, incoming: PlanEntity, json: Json): RestoreDecision {
    if (current == null || current.version < incoming.version) return RestoreDecision.SAVE
    if (current.version > incoming.version) return RestoreDecision.CONFLICT
    val sameGraph = current.json == incoming.json || runCatching {
        json.parseToJsonElement(current.json) == json.parseToJsonElement(incoming.json)
    }.getOrDefault(false)
    return if (sameGraph) RestoreDecision.ALREADY_PRESENT else RestoreDecision.CONFLICT
}
