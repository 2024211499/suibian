package com.suibian.app.ui.permissions

internal enum class PermissionItem(val id: String, val title: String, val purpose: String) {
    CALENDAR("calendar", "日历读写", "确认部署后写入日程，并核对或撤销随变写入的条目。"),
    NOTIFICATIONS("notifications", "出门通知", "到点发送出门通知，支持响铃受限时的提醒。"),
    FULL_SCREEN_ALARM("full_screen_alarm", "全屏闹钟", "开启出门通知后，可在锁屏时显示你选择的全屏闹钟。"),
    EXACT_ALARM("exact_alarm", "准点提醒", "允许系统按计划设定的时间派发提醒。"),
    VIVO_LOCK_SCREEN("vivo_lock_screen", "vivo / iQOO 锁屏与后台", "为随变核对后台耗电与锁屏显示设置。"),
}

internal const val VIVO_BACKGROUND_SETTING = "电量 → 后台耗电管理 → 允许后台耗电"
internal const val VIVO_LOCK_SCREEN_SETTING = "权限 → 查看所有权限 → 锁屏显示"

internal fun isVivoAlarmDevice(manufacturer: String, brand: String): Boolean =
    manufacturer.equals("vivo", ignoreCase = true) || brand.equals("iQOO", ignoreCase = true)

internal fun permissionItems(sdk: Int, vivo: Boolean): List<PermissionItem> = buildList {
    add(PermissionItem.CALENDAR)
    add(PermissionItem.NOTIFICATIONS)
    if (sdk >= 34) add(PermissionItem.FULL_SCREEN_ALARM)
    if (sdk in 31..32) add(PermissionItem.EXACT_ALARM)
    if (vivo) add(PermissionItem.VIVO_LOCK_SCREEN)
}

internal fun pendingPermissionSetup(
    signedIn: Boolean,
    items: List<PermissionItem>,
    granted: Set<PermissionItem>,
    seen: Set<String>,
): List<PermissionItem> = if (signedIn) items.filter { it !in granted && it.id !in seen } else emptyList()
