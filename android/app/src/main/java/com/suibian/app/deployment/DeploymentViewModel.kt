package com.suibian.app.deployment

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suibian.app.data.api.AccountSession
import com.suibian.app.data.api.AccountSessions
import com.suibian.app.data.db.ActionLogEntity
import com.suibian.app.executor.ActionType
import com.suibian.app.executor.WritableCalendar
import com.suibian.app.ui.home.HomePlan
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.LocalTime
import java.time.ZoneId
import javax.inject.Inject

@HiltViewModel
class DeploymentViewModel @Inject constructor(
    private val deployment: PlanDeployment,
    private val sessions: AccountSessions,
) : ViewModel() {
    private val _editor = MutableStateFlow<DeploymentEditor?>(null)
    val editor = _editor.asStateFlow()
    private val _history = MutableStateFlow<DeploymentHistory?>(null)
    val history = _history.asStateFlow()
    private var historyObserver: Job? = null
    private var editorRecordObserver: Job? = null

    init {
        viewModelScope.launch {
            sessions.session.collect { account ->
                if (_history.value?.account !== account) {
                    historyObserver?.cancel()
                    _history.value = null
                }
                if (_editor.value?.account !== account) {
                    editorRecordObserver?.cancel()
                    _editor.value = null
                }
            }
        }
    }

    internal fun open(account: AccountSession, plan: HomePlan, trialDeparture: Int) {
        if (!sessions.isCurrent(account) || account.accountKey == null) return
        val summary = plan.summary
        val editor = DeploymentEditor(
            planId = summary.id,
            version = summary.version,
            account = account,
            form = DeploymentForm(
                title = summary.title.orEmpty(), date = summary.date.orEmpty(), zone = ZoneId.systemDefault().id,
                start = "", end = "", reminder = LocalTime.ofSecondOfDay(trialDeparture * 60L).toString(),
                calendarReminderMinutes = (plan.graph["calendar_reminder_minutes"] as? JsonPrimitive)
                    ?.longOrNull?.takeIf { it in 0..Int.MAX_VALUE.toLong() },
            ),
            busy = true,
        )
        _editor.value = editor
        viewModelScope.launch {
            try {
                val rows = deployment.actions(account, editor.planId, editor.version)
                val form = deployment.recordedSpec(rows)?.toForm() ?: editor.form
                val allowed = deployment.canAccessCalendar()
                val calendars = if (allowed) deployment.writableCalendars() else emptyList()
                val legacy = deployment.hasLegacyReminder(account, editor.planId)
                if (!sessions.isCurrent(account)) return@launch
                _editor.value = editor.copy(
                    form = form, records = rows, calendars = calendars, calendarPermission = allowed,
                    busy = false, message = "旧提醒的版本无法校验，请重新设置".takeIf { legacy },
                )
                observeEditorRecords(account, editor.planId, editor.version)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateEditor(account) { it.copy(busy = false, message = "暂时无法读取部署记录或日历") }
            }
        }
    }

    fun close() {
        if (_editor.value?.busy != true) {
            editorRecordObserver?.cancel()
            editorRecordObserver = null
            _editor.value = null
        }
    }

    private fun observeEditorRecords(account: AccountSession, planId: String, version: Int) {
        editorRecordObserver?.cancel()
        editorRecordObserver = viewModelScope.launch {
            deployment.observeHistory(account, planId).catch {
                updateEditor(account) { it.copy(message = "暂时无法刷新动作结果，请重开部署页") }
            }.collect { rows ->
                val current = rows.filter { it.batchId == "deployment:$version:$planId" }
                    .groupBy { it.actionType }.values.map { history -> history.maxBy { it.id } }
                updateEditor(account) { state ->
                    if (state.planId == planId && state.version == version) state.copy(records = current) else state
                }
            }
        }
    }

    fun openEditorHistory() {
        val editor = _editor.value?.takeUnless { it.busy } ?: return
        openHistory(editor.account, editor.planId, editor.version)
    }

    internal fun openHistory(account: AccountSession, planId: String, version: Int) {
        if (!sessions.isCurrent(account) || account.accountKey == null) return
        historyObserver?.cancel()
        _history.value = DeploymentHistory(planId, version, account)
        historyObserver = viewModelScope.launch {
            try {
                deployment.observeHistory(account, planId).collect { rows ->
                    updateHistory(account) { it.copy(rows = rows) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateHistory(account) { it.copy(message = "暂时无法读取操作记录") }
            }
        }
    }

    fun closeHistory() {
        if (_history.value?.busy == true) return
        historyObserver?.cancel()
        historyObserver = null
        _history.value = null
        val editor = _editor.value ?: return
        _editor.value = editor.copy(busy = true)
        viewModelScope.launch {
            try {
                val rows = deployment.actions(editor.account, editor.planId, editor.version)
                updateEditor(editor.account) { it.copy(busy = false, records = rows) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateEditor(editor.account) { it.copy(busy = false, message = "暂时无法刷新操作结果") }
            }
        }
    }

    fun undoCalendar(recordId: Long) = undoAction(recordId, ActionType.CALENDAR_WRITE)

    fun undoDeparture(recordId: Long) = undoAction(recordId, ActionType.ALARM_SET)

    private fun undoAction(recordId: Long, action: ActionType) {
        val history = _history.value?.takeUnless { it.busy } ?: return
        if (!sessions.isCurrent(history.account)) return
        _history.value = history.copy(busy = true, message = null)
        viewModelScope.launch {
            val detail = try {
                when (action) {
                    ActionType.ALARM_SET -> deployment.undoDeparture(history.account, history.planId, history.version, recordId)
                    else -> deployment.undoCalendar(history.account, history.planId, history.version, recordId)
                }.detail
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "撤销结果待核对，可打开记录后重试"
            }
            updateHistory(history.account) { it.copy(busy = false, message = detail) }
        }
    }

    fun changeForm(change: (DeploymentForm) -> DeploymentForm) {
        _editor.update { current -> current?.takeUnless { it.busy }?.let { it.copy(form = change(it.form), message = null) } ?: current }
    }

    fun refreshCalendars() {
        val current = _editor.value ?: return
        if (current.busy || !sessions.isCurrent(current.account)) return
        _editor.value = current.copy(busy = true, message = null)
        viewModelScope.launch {
            try {
                val allowed = deployment.canAccessCalendar()
                val calendars = if (allowed) deployment.writableCalendars() else emptyList()
                updateEditor(current.account) { it.copy(busy = false, calendarPermission = allowed, calendars = calendars) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                updateEditor(current.account) { it.copy(busy = false, message = "无法读取可写日历，可检查授权后重试") }
            }
        }
    }

    fun preparePreview(only: ActionType? = null, calendarAbsenceConfirmed: Boolean = false) {
        val current = _editor.value ?: return
        if (current.busy || !sessions.isCurrent(current.account)) return
        val form = current.form
        val now = System.currentTimeMillis()
        val previous = deployment.recordedSpec(current.records)
        val reminderWritten = current.records.any { it.actionType == ActionType.ALARM_SET.name && it.decision == "done" }
        val canChooseReminder = only != ActionType.CALENDAR_WRITE && !reminderWritten
        val mode = when {
            !canChooseReminder -> previous?.reminderMode ?: DepartureReminderMode.NONE
            only == null && previous?.reminderMode == DepartureReminderMode.NONE -> DepartureReminderMode.NONE
            else -> DepartureReminderMode.NOTIFICATION
        }
        val preview = runCatching {
            val base = form.toSpec(current.planId, current.version, now, DepartureReminderMode.NONE)
            val reminder = if (!canChooseReminder && previous != null) {
                Result.success(previous.reminderAt)
            } else {
                runCatching { form.toSpec(current.planId, current.version, now).reminderAt }
            }
            DeploymentPreview(
                base, only, calendarAbsenceConfirmed, mode, canChooseReminder,
                reminder.getOrNull(), reminder.exceptionOrNull()?.message,
            )
        }
        _editor.value = preview.fold(
            onSuccess = { current.copy(preview = it, message = null) },
            onFailure = { current.copy(message = it.message ?: "请检查日期和时段") },
        )
    }

    fun dismissPreview() = _editor.update { it?.copy(preview = null) }

    fun chooseReminderMode(mode: DepartureReminderMode) {
        _editor.update { editor ->
            val preview = editor?.preview ?: return@update editor
            if (!preview.canChooseReminder || deploymentSelection(preview.only, mode).isEmpty()) return@update editor
            editor.copy(preview = preview.copy(reminderMode = mode))
        }
    }

    fun confirm() {
        val current = _editor.value ?: return
        val preview = current.preview ?: return
        val spec = preview.confirmedSpec ?: return
        if (current.busy || !sessions.isCurrent(current.account)) return
        _editor.value = current.copy(busy = true, preview = null, message = null)
        viewModelScope.launch {
            try {
                val rows = deployment.confirm(current.account, spec, preview.only, preview.calendarAbsenceConfirmed)
                updateEditor(current.account) { it.copy(busy = false, preview = null, records = rows, message = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val rows = runCatching { deployment.actions(current.account, current.planId, current.version) }
                    .getOrDefault(current.records)
                val message = if (e is IllegalArgumentException || e is IllegalStateException) e.message else null
                updateEditor(current.account) {
                    it.copy(busy = false, preview = null, records = rows, message = message ?: "部署中断，请核对操作记录后重试")
                }
            }
        }
    }

    private fun updateEditor(account: AccountSession, update: (DeploymentEditor) -> DeploymentEditor) {
        _editor.update { if (it?.account === account && sessions.isCurrent(account)) update(it) else it }
    }

    private fun updateHistory(account: AccountSession, update: (DeploymentHistory) -> DeploymentHistory) {
        _history.update { if (it?.account === account && sessions.isCurrent(account)) update(it) else it }
    }
}

data class DeploymentEditor(
    val planId: String,
    val version: Int,
    internal val account: AccountSession,
    val form: DeploymentForm,
    val calendars: List<WritableCalendar> = emptyList(),
    val calendarPermission: Boolean = false,
    val records: List<ActionLogEntity> = emptyList(),
    val busy: Boolean = false,
    val preview: DeploymentPreview? = null,
    val message: String? = null,
)

data class DeploymentPreview(
    val calendarSpec: DeploymentSpec,
    val only: ActionType?,
    val calendarAbsenceConfirmed: Boolean,
    val reminderMode: DepartureReminderMode,
    val canChooseReminder: Boolean,
    val reminderAt: Long?,
    val reminderError: String?,
) {
    val confirmedSpec: DeploymentSpec?
        get() = when {
            reminderMode == DepartureReminderMode.NONE -> calendarSpec
            reminderAt == null -> null
            else -> calendarSpec.copy(reminderAt = reminderAt, reminderMode = reminderMode)
        }
}

data class DeploymentHistory(
    val planId: String,
    val version: Int,
    internal val account: AccountSession,
    val rows: List<ActionLogEntity> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
)
