package com.suibian.app.ui.permissions

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.suibian.app.background.NotificationHelper

private val calendarPermissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
private const val SEEN_ITEMS = "seen_items"

@Composable
internal fun PermissionCenter(signedIn: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val items = remember { permissionItems(Build.VERSION.SDK_INT, isVivoAlarmDevice(Build.MANUFACTURER, Build.BRAND)) }
    val store = remember(context) { context.getSharedPreferences("permission_center", Context.MODE_PRIVATE) }
    var granted by remember(context, items) { mutableStateOf(context.grantedPermissions(items)) }
    var dialogOpen by rememberSaveable { mutableStateOf(false) }
    var guidedIds by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    fun refresh() { granted = context.grantedPermissions(items) }

    DisposableEffect(lifecycle, context, items) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(signedIn) {
        if (!signedIn && guidedIds != null) {
            dialogOpen = false
            guidedIds = null
        }
        if (!signedIn || dialogOpen) return@LaunchedEffect
        refresh()
        val seen = store.getStringSet(SEEN_ITEMS, emptySet()).orEmpty()
        val pending = pendingPermissionSetup(signedIn, items, granted, seen)
        val known = seen + granted.map { it.id }
        if (known != seen) store.edit().putStringSet(SEEN_ITEMS, known).apply()
        if (pending.isNotEmpty()) {
            guidedIds = ArrayList(pending.map { it.id })
            dialogOpen = true
        }
    }

    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }
    val details = appPermissionDetails(context)

    fun openSettings(intent: Intent) {
        message = null
        val opened = runCatching { settings.launch(intent) }.isSuccess ||
            (intent !== details && runCatching { settings.launch(details) }.isSuccess)
        if (!opened) message = "系统设置无法打开。可在系统设置中搜索「随变」。"
    }

    TextButton(onClick = {
        message = null
        refresh()
        guidedIds = null
        dialogOpen = true
    }) { Text("权限中心") }

    if (!dialogOpen) return
    val guidance = guidedIds
    val visible = if (guidance == null) items else items.filter { it.id in guidance }
    val close = {
        if (guidance != null) {
            val seen = store.getStringSet(SEEN_ITEMS, emptySet()).orEmpty()
            store.edit().putStringSet(SEEN_ITEMS, seen + guidance).apply()
        }
        dialogOpen = false
        guidedIds = null
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (guidance == null) "权限中心" else "设置随变权限") },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("按需开启。跳过后仍可录入、保存和体检计划。")
                visible.forEach { item ->
                    val available = item in granted
                    val status = when {
                        item == PermissionItem.VIVO_LOCK_SCREEN -> "请到系统确认"
                        available -> "已开启"
                        else -> "未开启"
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("${item.title} · $status", style = MaterialTheme.typography.titleSmall)
                        Text(item.purpose)
                        if (!available) {
                            when (item) {
                                PermissionItem.CALENDAR -> {
                                    TextButton(onClick = {
                                        val missing = calendarPermissions.filterNot { context.hasPermission(it) }
                                        if (missing.isEmpty()) refresh() else request.launch(missing.toTypedArray())
                                    }) { Text("允许日历读写") }
                                    TextButton(onClick = { openSettings(details) }) { Text("打开日历权限设置") }
                                }
                                PermissionItem.NOTIFICATIONS -> {
                                    if (Build.VERSION.SDK_INT >= 33 && !context.hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
                                        TextButton(onClick = { request.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }) {
                                            Text("允许出门通知")
                                        }
                                    }
                                    TextButton(onClick = {
                                        val action = if (NotificationManagerCompat.from(context).areNotificationsEnabled())
                                            Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS else Settings.ACTION_APP_NOTIFICATION_SETTINGS
                                        openSettings(Intent(action).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                            .putExtra(Settings.EXTRA_CHANNEL_ID, NotificationHelper.CHANNEL_DEPART))
                                    }) { Text("打开出门通知设置") }
                                }
                                PermissionItem.FULL_SCREEN_ALARM -> TextButton(onClick = {
                                    openSettings(NotificationHelper.fullScreenSettings(context))
                                }) { Text("开启全屏通知") }
                                PermissionItem.EXACT_ALARM -> TextButton(onClick = {
                                    openSettings(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, details.data))
                                }) { Text("设置准点提醒") }
                                PermissionItem.VIVO_LOCK_SCREEN -> {
                                    Text(VIVO_BACKGROUND_SETTING)
                                    Text(VIVO_LOCK_SCREEN_SETTING)
                                    TextButton(onClick = { openSettings(details) }) { Text("打开随变应用信息") }
                                }
                            }
                        }
                    }
                }
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(if (guidance == null) "关闭" else "完成") } },
        dismissButton = if (guidance == null) null else {
            { TextButton(onClick = close) { Text("稍后设置") } }
        },
    )
}

internal fun appPermissionDetails(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

private fun Context.hasPermission(permission: String): Boolean =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

private fun Context.grantedPermissions(items: List<PermissionItem>): Set<PermissionItem> = items.filterTo(mutableSetOf()) { item ->
    when (item) {
        PermissionItem.CALENDAR -> calendarPermissions.all { hasPermission(it) }
        PermissionItem.NOTIFICATIONS -> NotificationManagerCompat.from(this).areNotificationsEnabled() &&
            NotificationHelper.canShowDepart(this)
        PermissionItem.FULL_SCREEN_ALARM -> NotificationHelper.fullScreenAllowed(this)
        PermissionItem.EXACT_ALARM -> Build.VERSION.SDK_INT >= 31 && getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        PermissionItem.VIVO_LOCK_SCREEN -> false
    }
}
