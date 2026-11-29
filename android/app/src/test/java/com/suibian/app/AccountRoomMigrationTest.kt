package com.suibian.app

import androidx.sqlite.db.SupportSQLiteDatabase
import com.suibian.app.data.db.ACTION_BY_ID_SQL
import com.suibian.app.data.db.ALARM_CONSUME_SQL
import com.suibian.app.data.db.ALARM_PENDING_SQL
import com.suibian.app.data.db.CLAIM_ACTIONS_SQL
import com.suibian.app.data.db.CLAIM_ALARMS_SQL
import com.suibian.app.data.db.CLAIM_PLANS_SQL
import com.suibian.app.data.db.CLAIM_CONFLICT_SQL
import com.suibian.app.data.db.CURRENT_PLAN_SQL
import com.suibian.app.data.db.MIGRATION_1_2
import com.suibian.app.data.db.MIGRATION_2_3
import com.suibian.app.data.db.MIGRATION_3_4
import com.suibian.app.data.db.MIGRATION_4_5
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountRoomMigrationTest {
    @Test
    fun `upgrade preserves all versions and only the claimant sees the plans and their receipts`() = withV4 { db, room ->
        db.execute("INSERT INTO plan VALUES ('same-plan', 1, 'DRAFT', '{\"unknown\":1}', 10, 0)")
        db.execute("INSERT INTO plan VALUES ('same-plan', 2, 'DEPLOYED', '{\"unknown\":2}', 20, 1)")
        db.execute("INSERT INTO action_log VALUES (7, 20, 'same-plan', 'deployment:2:same-plan', " +
            "'CALENDAR_WRITE', 'PREVIEW', '{}', 'done', '{\"detail\":\"x\"}', '{\"eventId\":123}')")
        db.execute("INSERT INTO alarm VALUES ('same-plan', 'depart', 200, 2, 1)")
        db.execute("INSERT INTO alarm VALUES ('same-plan', 'tick', 400, NULL, 0)")
        MIGRATION_4_5.migrate(room)

        assertTrue(db.rows(CURRENT_PLAN_SQL, "a", "same-plan").isEmpty())
        assertTrue(db.rows(ACTION_BY_ID_SQL, "a", 7).isEmpty())
        assertTrue(db.rows(ALARM_PENDING_SQL, "a", 100).isEmpty())
        assertEquals(listOf(""), db.rows("SELECT accountKey FROM plan WHERE version = 2") { getString(1) })
        assertFalse(db.claimConflicts("a", "same-plan"))
        assertEquals(2, db.execute(CLAIM_PLANS_SQL, "a", "same-plan"))
        assertEquals(1, db.execute(CLAIM_ACTIONS_SQL, "a", "same-plan"))
        assertEquals(2, db.execute(CLAIM_ALARMS_SQL, "a", "same-plan"))

        assertEquals(listOf("{\"unknown\":1}", "{\"unknown\":2}"),
            db.rows("SELECT json FROM plan WHERE accountKey = 'a' ORDER BY version") { getString(1) })
        assertEquals(listOf("{\"unknown\":2}"), db.rows(CURRENT_PLAN_SQL, "a", "same-plan") { getString("json") })
        assertEquals(listOf("{\"eventId\":123}" to 1), db.rows(ACTION_BY_ID_SQL, "a", 7) {
            getString("undoData") to getInt("legacyCalendarMarker")
        })
        assertEquals(listOf(1), db.rows(ALARM_PENDING_SQL, "a", 100) { getInt("ringEnabled") })
        assertTrue(db.rows(ACTION_BY_ID_SQL, "b", 7).isEmpty())
        assertTrue(db.rows(ALARM_PENDING_SQL, "b", 100).isEmpty())
        assertEquals(0, db.execute(CLAIM_PLANS_SQL, "b", "same-plan"))
    }

    @Test
    fun `same plan version in A and B has independent current rows and alarm consumption`() = withV4 { db, room ->
        MIGRATION_4_5.migrate(room)
        db.execute("INSERT INTO plan VALUES ('a', 'same-plan', 1, 'DEPLOYED', '{\"a\":1}', 10, 1)")
        db.execute("INSERT INTO plan VALUES ('b', 'same-plan', 1, 'DEPLOYED', '{\"b\":1}', 10, 1)")
        db.execute("INSERT INTO plan VALUES ('', 'same-plan', 3, 'DRAFT', '{}', 20, 1)")
        for (account in listOf("a", "b")) {
            db.execute("INSERT INTO alarm (accountKey, planId, kind, triggerAt, planVersion, ringEnabled) " +
                "VALUES (?, 'same-plan', 'depart', 100, 1, 0), (?, 'same-plan', 'tick', 200, 2, 0)", account, account)
        }
        assertTrue(db.claimConflicts("a", "same-plan"))
        assertEquals(listOf("{\"a\":1}"), db.rows(CURRENT_PLAN_SQL, "a", "same-plan") { getString("json") })
        assertEquals(listOf("{\"b\":1}"), db.rows(CURRENT_PLAN_SQL, "b", "same-plan") { getString("json") })
        assertEquals(1, db.execute(ALARM_CONSUME_SQL, "a", "same-plan", "depart", 100, 100, 1, 0))
        assertEquals(0, db.execute(ALARM_CONSUME_SQL, "a", "same-plan", "depart", 100, 100, 1, 0))
        assertEquals(0, db.execute(ALARM_CONSUME_SQL, "b", "same-plan", "tick", 200, 200, 2, 0))
        assertEquals(listOf("depart"), db.rows(ALARM_PENDING_SQL, "b", 99) { getString("kind") })
        assertEquals(listOf("{\"a\":1}"), db.rows(CURRENT_PLAN_SQL, "a", "same-plan") { getString("json") })
    }

    private fun withV4(test: (Connection, SupportSQLiteDatabase) -> Unit) {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            val room = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, args ->
                check(method.name == "execSQL" && args.size == 1)
                db.execute(args[0] as String)
                null
            } as SupportSQLiteDatabase
            db.execute("CREATE TABLE plan (planId TEXT PRIMARY KEY NOT NULL, version INTEGER NOT NULL, " +
                "status TEXT NOT NULL, json TEXT NOT NULL, updatedAt INTEGER NOT NULL)")
            MIGRATION_1_2.migrate(room)
            MIGRATION_2_3.migrate(room)
            MIGRATION_3_4.migrate(room)
            test(db, room)
        }
    }

    private fun Connection.execute(sql: String, vararg args: Any): Int = prepareStatement(sql).use { query ->
        args.forEachIndexed { index, value -> query.setObject(index + 1, value) }
        query.executeUpdate()
    }

    private fun Connection.claimConflicts(accountKey: String, planId: String): Boolean =
        rows(CLAIM_CONFLICT_SQL, accountKey, planId) { getBoolean(1) }.single()

    private fun <T> Connection.rows(sql: String, vararg args: Any, read: ResultSet.() -> T): List<T> =
        prepareStatement(sql).use { query ->
            args.forEachIndexed { index, value -> query.setObject(index + 1, value) }
            query.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.read()) } }
        }

    private fun Connection.rows(sql: String, vararg args: Any): List<Unit> = rows(sql, *args) {}
}
