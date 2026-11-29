package com.suibian.app.deployment

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import com.suibian.app.background.NotificationHelper
import com.suibian.app.data.db.ActionLogEntity
import com.suibian.app.executor.ActionType
import com.suibian.app.executor.DEFAULT_CALENDAR_REMINDER_MINUTES
import com.suibian.app.ui.permissions.VIVO_BACKGROUND_SETTING
import com.suibian.app.ui.permissions.VIVO_LOCK_SCREEN_SETTING
import com.suibian.app.ui.permissions.appPermissionDetails
import com.suibian.app.ui.permissions.isVivoAlarmDevice
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Composable
fun DeploymentScreen(state: DeploymentEditor, viewModel: DeploymentViewModel) {
    val context = LocalContext.current
    val calendarPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        viewModel.refreshCalendars()
    }
    var notificationGranted by rememberSaveable {
        mutableStateOf(Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationGranted = it
    }
    var fullScreenGranted by remember {
        mutableStateOf(NotificationHelper.fullScreenAllowed(context))
    }
    val alarmSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        fullScreenGranted = NotificationHelper.fullScreenAllowed(context)
    }
    val appDetails = appPermissionDetails(context)
    var showCalendars by rememberSaveable { mutableStateOf(false) }
    val selectedCalendar = state.calendars.firstOrNull { it.id == state.form.calendarId }
    val calendarLabel = selectedCalendar?.name ?: "选择目标日历"
    val calendarWritten = state.records.any { it.actionType == ActionType.CALENDAR_WRITE.name && it.decision == "done" }
    val calendarNeedsReview = state.records.any {
        it.actionType == ActionType.CALENDAR_WRITE.name && it.decision in unresolvedCalendarWrites
    }
    val reminderWritten = state.records.any { it.actionType == ActionType.ALARM_SET.name && it.decision == "done" }

    BackHandler(enabled = state.preview == null) { viewModel.close() }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(onClick = viewModel::close, enabled = !state.busy) { Text("返回计划") }
        Text("部署计划", style = MaterialTheme.typography.headlineSmall)
        Text("版本 ${state.version}", style = MaterialTheme.typography.bodySmall)
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        val canEditCalendar = !state.busy && !calendarWritten && !calendarNeedsReview
        val canEditReminder = !state.busy && !reminderWritten
        val form = state.form
        FormField("活动标题", form.title, canEditCalendar, ascii = false) { value -> viewModel.changeForm { it.copy(title = value) } }
        FormField("活动日期（YYYY-MM-DD）", form.date, canEditCalendar && !reminderWritten) { value -> viewModel.changeForm { it.copy(date = value) } }
        FormField("时区", form.zone, canEditCalendar && !reminderWritten) { value -> viewModel.changeForm { it.copy(zone = value) } }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FormField("开始时间（HH:MM）", form.start, canEditCalendar, Modifier.weight(1f)) { value -> viewModel.changeForm { it.copy(start = value) } }
            FormField("结束时间（HH:MM）", form.end, canEditCalendar, Modifier.weight(1f)) { value -> viewModel.changeForm { it.copy(end = value) } }
        }
        FormField("出门提醒（HH:MM）", form.reminder, canEditReminder) { value -> viewModel.changeForm { it.copy(reminder = value) } }
        if (!state.calendarPermission) {
            TextButton(
                onClick = { calendarPermission.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) },
                enabled = !state.busy,
            ) { Text("授权日历读写") }
        } else if (state.calendars.isEmpty()) {
            Text("没有可写日历，可先设置出门提醒")
            TextButton(onClick = viewModel::refreshCalendars, enabled = !state.busy) { Text("刷新可写日历") }
        } else {
            TextButton(onClick = { showCalendars = true }, enabled = canEditCalendar) { Text(calendarLabel) }
            DropdownMenu(expanded = showCalendars, onDismissRequest = { showCalendars = false }) {
                state.calendars.forEach { calendar ->
                    DropdownMenuItem(text = { Text(calendar.name) }, onClick = {
                        viewModel.changeForm { it.copy(calendarId = calendar.id) }
                        showCalendars = false
                    })
                }
            }
        }
        if (!notificationGranted && Build.VERSION.SDK_INT >= 33) {
            TextButton(onClick = { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }, enabled = !state.busy) {
                Text("开启出门通知")
            }
        }
        if (state.records.any {
                it.actionType == ActionType.ALARM_SET.name && it.decision == "failed" &&
                    deploymentDetail(it)?.contains("通知") == true
            }) {
            TextButton(onClick = {
                val action = if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                    Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS
                } else Settings.ACTION_APP_NOTIFICATION_SETTINGS
                context.startActivity(Intent(action).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, NotificationHelper.CHANNEL_DEPART)
                })
            }, enabled = !state.busy) { Text("打开出门通知设置") }
        }
        state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (state.records.isNotEmpty()) {
            TextButton(onClick = viewModel::openEditorHistory, enabled = !state.busy) { Text("操作记录") }
        }
        Button(onClick = { viewModel.preparePreview() }, enabled = !state.busy && (!calendarWritten || !reminderWritten)) {
            Text("预览部署动作")
        }
        state.records.forEach { row ->
            val type = ActionType.valueOf(row.actionType)
            Text("${deploymentActionLabel(type)} · ${deploymentDecisionLabel(row.decision)}", style = MaterialTheme.typography.titleSmall)
            deploymentDetail(row)?.takeIf { it.isNotBlank() }?.let { Text(it) }
            if (row.decision in setOf("failed", "pending", "confirmed", "calendar_review")) {
                TextButton(onClick = { viewModel.preparePreview(type) }, enabled = !state.busy) {
                    Text("只重试${deploymentActionLabel(type)}")
                }
            }
            if (type == ActionType.CALENDAR_WRITE && row.decision == "calendar_review") {
                TextButton(onClick = { viewModel.preparePreview(type, calendarAbsenceConfirmed = true) }, enabled = !state.busy) {
                    Text("我已核对系统日历，重新写入")
                }
            }
        }
    }

    state.preview?.let { review ->
        val shownForm = review.calendarSpec.toForm()
        val reminderChoice = review.reminderMode
        val spec = review.confirmedSpec
        val canConfirm = spec != null && (reminderChoice != DepartureReminderMode.NONE ||
            selectedCalendar != null || calendarWritten)
        AlertDialog(
            onDismissRequest = viewModel::dismissPreview,
            title = { Text(if (review.calendarAbsenceConfirmed) "确认原事件不存在" else "确认部署动作") },
            text = {
                Column(
                    Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(shownForm.title)
                    Text("${shownForm.date} ${shownForm.start}–${shownForm.end} · ${shownForm.zone}")
                    if (review.only != ActionType.ALARM_SET) {
                        Text(if (selectedCalendar == null) "日历未选定，日历动作将标为未执行" else "写入一条日历事件 · ${selectedCalendar.name}")
                        if (selectedCalendar != null) {
                            val minutes = review.calendarSpec.calendarReminderMinutes ?: DEFAULT_CALENDAR_REMINDER_MINUTES
                            Text(if (minutes == 0L) "日历提醒 · 开始时" else "日历提醒 · 开始前 ${minutes} 分钟")
                        }
                    }
                    if (review.calendarAbsenceConfirmed) Text("请先在系统日历检查是否还有这条行程。确认没有后再重新写入。")
                    if (review.only != ActionType.CALENDAR_WRITE) {
                        val time = spec?.toForm()?.reminder?.takeIf { it.isNotBlank() }
                        Text(if (time == null) "出门提醒" else "出门提醒 $time", style = MaterialTheme.typography.titleSmall)
                        if (review.canChooseReminder) {
                            Column(Modifier.selectableGroup()) {
                                DepartureReminderMode.entries
                                    .filter { deploymentSelection(review.only, it).isNotEmpty() }
                                    .forEach { mode ->
                                        Row(
                                            Modifier.fillMaxWidth().selectable(
                                                selected = reminderChoice == mode,
                                                onClick = { viewModel.chooseReminderMode(mode) },
                                                role = Role.RadioButton,
                                            ).padding(vertical = 8.dp),
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            RadioButton(selected = reminderChoice == mode, onClick = null)
                                            Text(departureReminderLabel(mode))
                                        }
                                    }
                            }
                        } else {
                            Text(departureReminderLabel(reminderChoice))
                        }
                        if (reminderChoice == DepartureReminderMode.FULL_SCREEN) {
                            if (!fullScreenGranted) {
                                Text("全屏通知未授权。当前设置下会发送普通通知。", style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = {
                                    try {
                                        alarmSettings.launch(NotificationHelper.fullScreenSettings(context))
                                    } catch (_: ActivityNotFoundException) {
                                        alarmSettings.launch(appDetails)
                                    }
                                }) { Text("开启全屏通知") }
                            }
                            if (isVivoAlarmDevice(Build.MANUFACTURER, Build.BRAND)) {
                                Text("vivo / iQOO 锁屏响铃需检查两项系统设置。", style = MaterialTheme.typography.bodySmall)
                                Text(VIVO_BACKGROUND_SETTING, style = MaterialTheme.typography.bodySmall)
                                Text(VIVO_LOCK_SCREEN_SETTING, style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { alarmSettings.launch(appDetails) }) { Text("打开随变应用信息") }
                            }
                        }
                        if (reminderChoice != DepartureReminderMode.NONE && spec == null) {
                            Text(review.reminderError ?: "请检查出门提醒时间。", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = viewModel::dismissPreview) { Text("取消部署") } },
            confirmButton = { Button(onClick = viewModel::confirm, enabled = canConfirm) { Text("确认部署") } },
        )
    }
}

private fun departureReminderLabel(mode: DepartureReminderMode) = when (mode) {
    DepartureReminderMode.NOTIFICATION -> "普通出门通知"
    DepartureReminderMode.FULL_SCREEN -> "全屏响铃闹钟"
    DepartureReminderMode.NONE -> "不设置出门提醒"
}

@Composable
private fun FormField(
    label: String,
    value: String,
    enabled: Boolean,
    modifier: Modifier = Modifier.fillMaxWidth(),
    ascii: Boolean = true,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value, onChange, modifier, enabled = enabled, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (ascii) KeyboardType.Ascii else KeyboardType.Text),
    )
}

internal fun deploymentActionLabel(type: ActionType) = when (type) {
    ActionType.CALENDAR_WRITE -> "日历"
    ActionType.ALARM_SET -> "提醒"
    else -> type.name
}

internal fun deploymentDecisionLabel(decision: String) = when (decision) {
    "done" -> "已执行"
    "failed" -> "未执行，可重试"
    "confirmed" -> "执行结果待确认"
    "calendar_review" -> "需核对系统日历"
    "undo_pending" -> "撤销结果待确认"
    "undone" -> "已撤销"
    "superseded" -> "已由新版接管"
    else -> "待执行"
}

internal fun deploymentDetail(row: ActionLogEntity): String? = runCatching {
    Json.parseToJsonElement(row.evidenceJson).jsonObject["detail"]?.jsonPrimitive?.content
}.getOrNull()
