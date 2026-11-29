package com.suibian.app

import com.suibian.app.ui.permissions.PermissionItem
import com.suibian.app.ui.permissions.pendingPermissionSetup
import com.suibian.app.ui.permissions.permissionItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionSetupTest {
    @Test
    fun `only offers settings that apply to this Android version and device`() {
        val baseline = listOf(PermissionItem.CALENDAR, PermissionItem.NOTIFICATIONS)
        assertEquals(baseline, permissionItems(sdk = 30, vivo = false))
        assertEquals(baseline + PermissionItem.EXACT_ALARM, permissionItems(sdk = 32, vivo = false))
        assertEquals(baseline, permissionItems(sdk = 33, vivo = false))
        assertEquals(baseline + listOf(PermissionItem.FULL_SCREEN_ALARM, PermissionItem.VIVO_LOCK_SCREEN),
            permissionItems(sdk = 36, vivo = true))
    }

    @Test
    fun `setup only opens after authentication with an unseen item that needs attention`() {
        val items = permissionItems(sdk = 36, vivo = true)
        val granted = setOf(PermissionItem.CALENDAR, PermissionItem.NOTIFICATIONS, PermissionItem.FULL_SCREEN_ALARM)
        assertTrue(pendingPermissionSetup(false, items, granted, emptySet()).isEmpty())
        assertEquals(listOf(PermissionItem.VIVO_LOCK_SCREEN), pendingPermissionSetup(true, items, granted, emptySet()))
        assertTrue(pendingPermissionSetup(true, items, items.toSet(), emptySet()).isEmpty())
    }

    @Test
    fun `skipped entries remain accessible and newly added entries can be introduced separately`() {
        val previouslyShown = permissionItems(sdk = 33, vivo = false).map { it.id }.toSet()
        val items = permissionItems(sdk = 36, vivo = true)
        assertEquals(listOf(PermissionItem.FULL_SCREEN_ALARM, PermissionItem.VIVO_LOCK_SCREEN),
            pendingPermissionSetup(true, items, emptySet(), previouslyShown))
        assertTrue(pendingPermissionSetup(true, items, emptySet(), items.map { it.id }.toSet()).isEmpty())
        assertTrue(PermissionItem.CALENDAR in items)
    }
}
