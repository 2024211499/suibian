package com.suibian.app

import com.suibian.app.data.api.PlanBackupDocument
import com.suibian.app.data.api.PlanBackupSummary
import com.suibian.app.ui.home.RestoreDecision
import com.suibian.app.ui.home.restoreDecision
import com.suibian.app.ui.home.toLocalPlan
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PlanBackupTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val payload = """
        {
          "plan_id": "same/plan",
          "version": 3,
          "status": "DEPLOYED",
          "nodes": [],
          "edges": [],
          "future_field": {"decimal": 0.123456789012345678901, "flags": [null, true]}
        }
    """.trimIndent()
    private val summary = PlanBackupSummary("same/plan", 3, 5, null, 10)

    @Test
    fun `restore prepares only an owned plan and preserves the complete original JSON`() {
        val incoming = PlanBackupDocument(summary, payload).toLocalPlan("owner-a", now = 20, json)
        assertEquals(payload, incoming.json)
        assertEquals("owner-a", incoming.accountKey)
        assertEquals("DEPLOYED", incoming.status)
        assertEquals(3, incoming.version)
        assertEquals(RestoreDecision.SAVE, restoreDecision(null, incoming, json))
    }

    @Test
    fun `restore protects newer local plans and divergent content of the same version`() {
        val incoming = PlanBackupDocument(summary, payload).toLocalPlan("owner-a", now = 20, json)
        assertEquals(RestoreDecision.CONFLICT, restoreDecision(incoming.copy(version = 4), incoming, json))
        assertEquals(RestoreDecision.SAVE, restoreDecision(incoming.copy(version = 2), incoming, json))
        val different = incoming.copy(json = payload.replace("[null, true]", "[null, false]"))
        assertEquals(RestoreDecision.CONFLICT, restoreDecision(different, incoming, json))
        assertEquals(RestoreDecision.ALREADY_PRESENT, restoreDecision(incoming.copy(json = payload.replace("\n", "")), incoming, json))
    }

    @Test
    fun `restore rejects backup metadata that disagrees with the stored JSON`() {
        val wrongVersion = PlanBackupDocument(summary.copy(version = 4), payload)
        assertThrows(IllegalArgumentException::class.java) { wrongVersion.toLocalPlan("owner-a", 20, json) }
        val wrongId = PlanBackupDocument(summary.copy(planId = "different"), payload)
        assertThrows(IllegalArgumentException::class.java) { wrongId.toLocalPlan("owner-a", 20, json) }
    }
}
