package com.suibian.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

internal const val DEBUG_ALARM_PLAN_ID = "debug-plan"
internal const val UNCLAIMED_ACCOUNT = ""

/**
 * Room 表（技术文档 2.5）。
 * v2 变更（审计收紧-1）：
 *  - plan 改复合主键 (planId, version)：新版本插入不覆盖旧版本，isCurrent 标记当前版本，
 *    支持回退和"重复确认"审计；
 *  - 新增 action_log：动作关卡先写日志再执行（12.2 第 5 步），进程中断后可恢复；
 *  - 新增 alarm：闹钟持久化，开机/改时间后据此重建（10.3）。
 * 还缺的表：observation / profile_item / grant / choice / metrics（W2–W4 按需补）。
 */

@Entity(tableName = "plan", primaryKeys = ["accountKey", "planId", "version"])
data class PlanEntity(
    val planId: String,
    val version: Int,
    val status: String,
    /** 整张 PlanGraph 存 JSON */
    val json: String,
    val updatedAt: Long,
    /** 当前生效版本，由 saveCurrent 在事务里切换。 */
    val isCurrent: Boolean,
    val accountKey: String,
)

@Dao
abstract class PlanDao {
    @Upsert
    protected abstract suspend fun upsert(plan: PlanEntity)

    @Query("UPDATE plan SET isCurrent = 0 WHERE accountKey = :accountKey AND planId = :planId AND isCurrent = 1")
    protected abstract suspend fun clearCurrent(accountKey: String, planId: String)

    @Transaction
    open suspend fun saveCurrent(plan: PlanEntity, expectedVersion: Int?): Boolean {
        require(plan.accountKey != UNCLAIMED_ACCOUNT)
        val current = currentByPlanId(plan.accountKey, plan.planId)?.version
        if (current != expectedVersion || (current != null && plan.version < current)) return false
        clearCurrent(plan.accountKey, plan.planId)
        upsert(plan.copy(isCurrent = true))
        return true
    }

    @Query(CURRENT_PLAN_SQL)
    abstract suspend fun currentByPlanId(accountKey: String, planId: String): PlanEntity?

    /** 版本历史（含旧版本），审计"这次为什么这样提示"用（技术文档 2.2） */
    @Query("SELECT * FROM plan WHERE accountKey = :accountKey AND planId = :planId ORDER BY version DESC")
    abstract suspend fun history(accountKey: String, planId: String): List<PlanEntity>

    @Query("SELECT * FROM plan WHERE accountKey = :accountKey AND isCurrent = 1 AND status IN ('DEPLOYED','ACTIVE')")
    abstract suspend fun deployedOrActive(accountKey: String): List<PlanEntity>

    @Query("SELECT * FROM plan WHERE accountKey = :accountKey AND isCurrent = 1 ORDER BY updatedAt DESC")
    abstract fun observeAll(accountKey: String): Flow<List<PlanEntity>>

    @Query(
        "UPDATE plan SET status = :status, json = :json, updatedAt = :updatedAt " +
            "WHERE accountKey = :accountKey AND planId = :planId AND version = :version " +
            "AND isCurrent = 1 AND status = :previousStatus",
    )
    abstract suspend fun updateDeploymentStatus(
        accountKey: String, planId: String, version: Int, previousStatus: String, status: String, json: String, updatedAt: Long,
    ): Int

    @Query(
        "SELECT ids.planId, (SELECT json FROM plan WHERE accountKey = '' AND planId = ids.planId " +
            "ORDER BY isCurrent DESC, version DESC LIMIT 1) AS json FROM (" +
            "SELECT planId FROM plan WHERE accountKey = '' UNION SELECT planId FROM action_log WHERE accountKey = '' " +
            "UNION SELECT planId FROM alarm WHERE accountKey = '' AND planId != '$DEBUG_ALARM_PLAN_ID'" +
            ") AS ids ORDER BY ids.planId",
    )
    abstract fun observeUnclaimed(): Flow<List<UnclaimedPlan>>

    @Query(CLAIM_CONFLICT_SQL)
    protected abstract suspend fun claimConflicts(accountKey: String, planId: String): Boolean

    @Query(CLAIM_PLANS_SQL)
    protected abstract suspend fun claimPlans(accountKey: String, planId: String): Int

    @Query(CLAIM_ACTIONS_SQL)
    protected abstract suspend fun claimActions(accountKey: String, planId: String): Int

    @Query(CLAIM_ALARMS_SQL)
    protected abstract suspend fun claimAlarms(accountKey: String, planId: String): Int

    @Transaction
    open suspend fun claimLegacy(accountKey: String, planId: String): LegacyClaim {
        require(accountKey != UNCLAIMED_ACCOUNT)
        if (claimConflicts(accountKey, planId)) return LegacyClaim.CONFLICT
        val moved = claimPlans(accountKey, planId) + claimActions(accountKey, planId) + claimAlarms(accountKey, planId)
        return if (moved > 0) LegacyClaim.CLAIMED else LegacyClaim.ALREADY_CLAIMED
    }
}

data class UnclaimedPlan(val planId: String, val json: String?)

enum class LegacyClaim { CLAIMED, CONFLICT, ALREADY_CLAIMED }

internal const val CURRENT_PLAN_SQL =
    "SELECT * FROM plan WHERE accountKey = :accountKey AND planId = :planId AND isCurrent = 1 LIMIT 1"
internal const val CLAIM_CONFLICT_SQL =
    "SELECT EXISTS(SELECT 1 FROM plan WHERE accountKey = :accountKey AND planId = :planId " +
        "UNION ALL SELECT 1 FROM action_log WHERE accountKey = :accountKey AND planId = :planId " +
        "UNION ALL SELECT 1 FROM alarm WHERE accountKey = :accountKey AND planId = :planId)"
internal const val CLAIM_PLANS_SQL =
    "UPDATE plan SET accountKey = :accountKey WHERE planId = :planId AND accountKey = ''"
internal const val CLAIM_ACTIONS_SQL =
    "UPDATE action_log SET accountKey = :accountKey WHERE planId = :planId AND accountKey = ''"
internal const val CLAIM_ALARMS_SQL =
    "UPDATE alarm SET accountKey = :accountKey WHERE planId = :planId AND accountKey = ''"

@Entity(
    tableName = "action_log",
    indices = [Index("accountKey", "planId"), Index("accountKey", "batchId", "actionType")],
)
data class ActionLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ts: Long,
    val planId: String,
    val batchId: String,
    val actionType: String,
    val tier: String,
    val payloadSummary: String,
    /** confirmed / done / failed / undone / rejected_unknown / rejected_permission / rejected_already_executed */
    val decision: String,
    /** 当时依据面板的内容（evidence_json，技术文档 12.2 第 5 步） */
    val evidenceJson: String,
    /** undo=true 的动作在这里存恢复数据（event_id 等） */
    val undoData: String,
    @ColumnInfo(defaultValue = "''") val accountKey: String = UNCLAIMED_ACCOUNT,
    @ColumnInfo(defaultValue = "0") val legacyCalendarMarker: Boolean = false,
)

@Dao
abstract class ActionLogDao {
    @Insert
    protected abstract suspend fun add(log: ActionLogEntity)

    @Query(
        "UPDATE action_log SET ts = :ts, payloadSummary = :payload, decision = :decision, evidenceJson = :evidence, " +
            "undoData = :undoData, legacyCalendarMarker = :legacyMarker WHERE accountKey = :accountKey AND id = :id",
    )
    protected abstract suspend fun update(
        accountKey: String, id: Long, ts: Long, payload: String, decision: String,
        evidence: String, undoData: String, legacyMarker: Boolean,
    ): Int

    suspend fun insert(log: ActionLogEntity) {
        require(log.accountKey != UNCLAIMED_ACCOUNT)
        if (log.id == 0L) add(log) else check(update(
            log.accountKey, log.id, log.ts, log.payloadSummary, log.decision,
            log.evidenceJson, log.undoData, log.legacyCalendarMarker,
        ) == 1)
    }

    @Query("SELECT * FROM action_log WHERE accountKey = :accountKey AND batchId = :batchId ORDER BY ts")
    abstract suspend fun byBatch(accountKey: String, batchId: String): List<ActionLogEntity>

    @Query(
        "SELECT * FROM action_log WHERE accountKey = :accountKey AND batchId = :batchId AND actionType = :actionType " +
            "ORDER BY id DESC LIMIT 1",
    )
    abstract suspend fun latestByAction(accountKey: String, batchId: String, actionType: String): ActionLogEntity?

    @Query("SELECT * FROM action_log WHERE accountKey = :accountKey AND planId = :planId ORDER BY ts DESC, id DESC")
    abstract fun observeForPlan(accountKey: String, planId: String): Flow<List<ActionLogEntity>>

    @Query("SELECT * FROM action_log WHERE accountKey = :accountKey AND planId = :planId ORDER BY id DESC")
    abstract suspend fun historyForPlan(accountKey: String, planId: String): List<ActionLogEntity>

    @Query(ACTION_BY_ID_SQL)
    abstract suspend fun byId(accountKey: String, id: Long): ActionLogEntity?

    /** 幂等检查：同 batch 同类型动作是否已经执行过（审计收紧-1：重复确认只产生一条系统日历事件） */
    @Query(
        "SELECT * FROM action_log WHERE accountKey = :accountKey AND batchId = :batchId AND actionType = :actionType " +
            "AND decision = 'done' LIMIT 1",
    )
    abstract suspend fun findExecuted(accountKey: String, batchId: String, actionType: String): ActionLogEntity?
}

internal const val ACTION_BY_ID_SQL = "SELECT * FROM action_log WHERE accountKey = :accountKey AND id = :id"

@Entity(tableName = "alarm", primaryKeys = ["accountKey", "planId", "kind"])
data class AlarmEntity(
    val planId: String,
    /** depart（出门提醒）/ tick（监控唤醒） */
    val kind: String,
    val triggerAt: Long,
    val planVersion: Int? = null,
    @ColumnInfo(defaultValue = "0") val ringEnabled: Boolean = false,
    val accountKey: String = UNCLAIMED_ACCOUNT,
)

@Dao
interface AlarmDao {
    @Upsert
    suspend fun upsert(alarm: AlarmEntity)

    @Query("DELETE FROM alarm WHERE accountKey = :accountKey AND planId = :planId AND kind = :kind")
    suspend fun deleteByKind(accountKey: String, planId: String, kind: String)

    @Query("SELECT * FROM alarm WHERE accountKey = :accountKey AND planId = :planId AND kind = :kind")
    suspend fun byKind(accountKey: String, planId: String, kind: String): AlarmEntity?

    @Query("SELECT * FROM alarm WHERE accountKey = :accountKey")
    suspend fun forAccount(accountKey: String): List<AlarmEntity>

    @Query(ALARM_CONSUME_SQL)
    suspend fun consume(
        accountKey: String, planId: String, kind: String, triggerAt: Long, now: Long, planVersion: Int?, ringEnabled: Boolean,
    ): Int

    @Query(ALARM_PENDING_SQL)
    suspend fun pending(accountKey: String, now: Long): List<AlarmEntity>

    @Query(
        "SELECT * FROM alarm WHERE accountKey = :accountKey AND planId = :planId " +
            "AND planVersion IS NULL AND planId != '$DEBUG_ALARM_PLAN_ID'",
    )
    suspend fun legacyForPlan(accountKey: String, planId: String): List<AlarmEntity>

    @Query(
        "SELECT * FROM alarm WHERE accountKey = :accountKey AND kind = 'depart' AND triggerAt <= :cutoff " +
            "AND planVersion IS NOT NULL AND $HAS_CURRENT_ALARM_PLAN",
    )
    suspend fun overdueDepartures(accountKey: String, cutoff: Long): List<AlarmEntity>
}

private const val HAS_CURRENT_ALARM_PLAN =
    "EXISTS (SELECT 1 FROM plan WHERE plan.accountKey = alarm.accountKey AND plan.planId = alarm.planId " +
        "AND plan.version = alarm.planVersion AND plan.isCurrent = 1)"
private const val CAN_DISPATCH_ALARM =
    "((planVersion IS NULL AND planId = '$DEBUG_ALARM_PLAN_ID') OR $HAS_CURRENT_ALARM_PLAN)"
internal const val ALARM_CONSUME_SQL =
    "DELETE FROM alarm WHERE accountKey = :accountKey AND planId = :planId AND kind = :kind " +
        "AND triggerAt = :triggerAt AND triggerAt <= :now AND planVersion IS :planVersion " +
        "AND ringEnabled = :ringEnabled AND $CAN_DISPATCH_ALARM"
internal const val ALARM_PENDING_SQL =
    "SELECT * FROM alarm WHERE accountKey = :accountKey AND triggerAt > :now AND $CAN_DISPATCH_ALARM"

@Database(
    entities = [PlanEntity::class, ActionLogEntity::class, AlarmEntity::class],
    version = 5,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun planDao(): PlanDao
    abstract fun actionLogDao(): ActionLogDao
    abstract fun alarmDao(): AlarmDao
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE plan_v5 (
                accountKey TEXT NOT NULL, planId TEXT NOT NULL, version INTEGER NOT NULL, status TEXT NOT NULL,
                json TEXT NOT NULL, updatedAt INTEGER NOT NULL, isCurrent INTEGER NOT NULL,
                PRIMARY KEY (accountKey, planId, version)
            )
            """.trimIndent(),
        )
        db.execSQL("INSERT INTO plan_v5 SELECT '', planId, version, status, json, updatedAt, isCurrent FROM plan")
        db.execSQL("DROP TABLE plan")
        db.execSQL("ALTER TABLE plan_v5 RENAME TO plan")
        db.execSQL(
            """
            CREATE TABLE alarm_v5 (
                accountKey TEXT NOT NULL, planId TEXT NOT NULL, kind TEXT NOT NULL, triggerAt INTEGER NOT NULL,
                planVersion INTEGER, ringEnabled INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (accountKey, planId, kind)
            )
            """.trimIndent(),
        )
        db.execSQL("INSERT INTO alarm_v5 SELECT '', planId, kind, triggerAt, planVersion, ringEnabled FROM alarm")
        db.execSQL("DROP TABLE alarm")
        db.execSQL("ALTER TABLE alarm_v5 RENAME TO alarm")
        db.execSQL("ALTER TABLE action_log ADD COLUMN accountKey TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE action_log ADD COLUMN legacyCalendarMarker INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE action_log SET legacyCalendarMarker = 1 WHERE actionType = 'CALENDAR_WRITE'")
        db.execSQL("CREATE INDEX index_action_log_accountKey_planId ON action_log (accountKey, planId)")
        db.execSQL("CREATE INDEX index_action_log_accountKey_batchId_actionType ON action_log (accountKey, batchId, actionType)")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE alarm ADD COLUMN ringEnabled INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE alarm ADD COLUMN planVersion INTEGER")
    }
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE plan_v2 (
                planId TEXT NOT NULL, version INTEGER NOT NULL, status TEXT NOT NULL,
                json TEXT NOT NULL, updatedAt INTEGER NOT NULL, isCurrent INTEGER NOT NULL,
                PRIMARY KEY (planId, version)
            )
            """.trimIndent(),
        )
        db.execSQL(
            "INSERT INTO plan_v2 (planId, version, status, json, updatedAt, isCurrent) " +
                "SELECT planId, version, status, json, updatedAt, 1 FROM plan",
        )
        db.execSQL("DROP TABLE plan")
        db.execSQL("ALTER TABLE plan_v2 RENAME TO plan")
        db.execSQL(
            """
            CREATE TABLE action_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, ts INTEGER NOT NULL,
                planId TEXT NOT NULL, batchId TEXT NOT NULL, actionType TEXT NOT NULL,
                tier TEXT NOT NULL, payloadSummary TEXT NOT NULL, decision TEXT NOT NULL,
                evidenceJson TEXT NOT NULL, undoData TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE alarm (
                planId TEXT NOT NULL, kind TEXT NOT NULL, triggerAt INTEGER NOT NULL,
                PRIMARY KEY (planId, kind)
            )
            """.trimIndent(),
        )
    }
}
