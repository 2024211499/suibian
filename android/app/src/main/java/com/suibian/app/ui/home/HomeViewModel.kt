package com.suibian.app.ui.home

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suibian.app.BuildConfig
import com.suibian.app.background.AlarmScheduler
import com.suibian.app.data.api.AccountSession
import com.suibian.app.data.api.AccountSessions
import com.suibian.app.data.api.SuibianApi
import com.suibian.app.data.api.rateLimitMessage
import com.suibian.app.data.db.AppDatabase
import com.suibian.app.data.db.DEBUG_ALARM_PLAN_ID
import com.suibian.app.data.db.PlanEntity
import com.suibian.app.data.db.PlanOperationLock
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import retrofit2.HttpException
import javax.inject.Inject

/**
 * 首页 ViewModel。
 * 甲1 调试按钮（spike1）：直接调 [AlarmScheduler] 验证锁屏闹钟准点（验收线误差 ≤ 1 分钟）。
 */
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val alarmScheduler: AlarmScheduler,
    private val api: SuibianApi,
    database: AppDatabase,
    private val json: Json,
    private val planOperations: PlanOperationLock,
    private val sessions: AccountSessions,
) : ViewModel() {
    private val planDao = database.planDao()
    private val _state = MutableStateFlow(HomeState())
    private var planJob: Job? = null
    val state = _state.asStateFlow()
    val savedPlans = planDao.observeAll()
        .map { plans ->
            plans.map { entity ->
                val title = runCatching {
                    HomePlan.from(json.parseToJsonElement(entity.json).jsonObject, json).summary.displayTitle
                }.getOrDefault(entity.planId)
                SavedHomePlan(entity, title)
            }
        }
        .catch { _state.update { it.copy(savedPlansUnavailable = true) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        refreshHealth()
    }

    fun refreshHealth() {
        if (_state.value.healthLoading) return
        _state.update { it.copy(healthLoading = true) }
        viewModelScope.launch {
            try {
                val response = api.health()
                val checks = response["checks"] as? JsonObject
                val mock = (checks?.get("mode") as? JsonPrimitive)?.content == "mock"
                val healthy = (response["status"] as? JsonPrimitive)?.content == "ok" &&
                    (checks?.get("schema") as? JsonPrimitive)?.content == "ok"
                val label = when {
                    !healthy -> "服务异常"
                    mock -> "服务正常 · 演示数据"
                    else -> "服务正常"
                }
                _state.update { it.copy(health = label) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(health = "暂时连不上服务") }
            } finally {
                _state.update { it.copy(healthLoading = false) }
            }
        }
    }

    fun parse(text: String) {
        if (text.isBlank()) return
        val session = sessions.session.value
        planAction("解析行程失败", cancellable = true) {
            _state.update { it.copy(parseIntent = null) }
            val input = buildJsonObject {
                put("text", text.trim())
                put("now", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            }
            val parsed = json.decodeFromJsonElement<ParseResponse>(api.parse(input))
            if (isCurrentSession(session)) _state.update { it.withParseResponse(parsed, json) }
        }
    }

    fun openSavedPlan(entity: PlanEntity) = planAction("打开已存计划失败") {
        val plan = HomePlan.from(json.parseToJsonElement(entity.json).jsonObject, json)
        _state.update { it.withPlan(plan, isSaved = true) }
    }

    fun refreshSavedPreview() {
        val opened = _state.value.plan?.takeIf { _state.value.saved } ?: return
        planAction("刷新已存计划失败") {
            val current = planDao.currentByPlanId(opened.summary.id) ?: return@planAction
            val graph = json.parseToJsonElement(current.json).jsonObject
            if (graph != opened.graph) _state.update { it.withPlan(HomePlan.from(graph, json), isSaved = true) }
        }
    }

    fun closePlan() {
        _state.update { if (it.planBusy) it else it.withPlan(null) }
    }

    fun savePlan() {
        val plan = _state.value.plan ?: return
        planAction("保存计划失败") {
            val saved = planOperations.forPlan(plan.summary.id).withLock {
                val current = planDao.currentByPlanId(plan.summary.id)
                when {
                    current == null || plan.summary.version > current.version ->
                        planDao.saveCurrent(plan.toEntity(System.currentTimeMillis()), current?.version)
                    plan.summary.version == current.version -> current.json == plan.graph.toString()
                    else -> false
                }
            }
            val notice = if (saved) "计划已保存" else "当前版本已变化，请从已保存计划中重新打开。"
            _state.update { it.copy(notice = notice, saved = saved) }
        }
    }

    fun changeDeparture(minute: Int) {
        _state.update { if (it.planBusy || it.plan == null) it else it.withDeparture(minute) }
    }

    fun changeRainDelay(minutes: Int) {
        _state.update { if (it.planBusy || it.plan == null) it else it.withRainDelay(minutes) }
    }

    fun inspectPlan() = inspectAt(_state.value.departureMinute)

    fun inspectWeather() = inspectAt(_state.value.departureMinute, useWeather = true)

    fun followDepartureRecommendation() {
        val recommended = _state.value.inspection?.departBy?.let(::parseDepartureMinute) ?: return
        inspectAt(recommended)
    }

    fun followWeatherRecommendation() {
        val recommended = _state.value.weatherInspection?.inspection?.departBy?.let(::parseDepartureMinute) ?: return
        inspectAt(recommended, useWeather = true)
    }

    private fun inspectAt(departure: Int, useWeather: Boolean = false) {
        val plan = _state.value.plan ?: return
        val session = sessions.session.value
        planAction(if (useWeather) "天气体检失败" else "体检失败", cancellable = true) {
            val now = if (useWeather) OffsetDateTime.now() else null
            if (now != null && !isFutureWeatherDeparture(plan.summary.date, departure, now)) {
                _state.update { it.copy(notice = "天气体检需要计划日期和未来的出发时间。") }
                return@planAction
            }
            _state.update { it.withDeparture(departure) }
            val reply = api.simulate(plan.inspectionRequest(departure, now))
            if (!isCurrentSession(session)) return@planAction
            if (useWeather) {
                val result = WeatherInspection.from(reply, json)
                _state.update { if (it.matchesPlanInputs(plan, departure)) it.copy(weatherInspection = result) else it }
            } else {
                val result = PlanInspection.from(reply, json)
                _state.update { if (it.matchesPlanInputs(plan, departure)) it.copy(inspection = result) else it }
            }
        }
    }

    fun refreshRoutes() {
        val initial = _state.value
        val plan = initial.plan ?: return
        val session = sessions.session.value
        planAction("更新路线或体检失败", cancellable = true) {
            val request = buildJsonObject {
                put("plan", plan.graph)
                put("now", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            }
            val reply = api.refresh(request)
            if (!isCurrentSession(session) || !_state.value.matchesPlanInputs(plan, initial.departureMinute)) return@planAction
            val refresh = RouteRefresh.from(reply, plan, json)
            if (initial.saved) {
                val committed = planOperations.forPlan(plan.summary.id).withLock {
                    if (!isCurrentSession(session)) return@withLock false
                    val current = planDao.currentByPlanId(plan.summary.id)
                    current?.version == plan.summary.version && json.parseToJsonElement(current.json) == plan.graph &&
                        (refresh.plan == plan || planDao.saveCurrent(refresh.plan.toEntity(System.currentTimeMillis()), current.version))
                }
                if (!committed) {
                    if (isCurrentSession(session)) _state.update { it.copy(notice = "计划已变化，请重新打开后刷新。") }
                    return@planAction
                }
            }
            if (!isCurrentSession(session)) return@planAction
            _state.update { it.withRouteRefresh(refresh) }
            val result = PlanInspection.from(api.simulate(refresh.plan.inspectionRequest(initial.departureMinute)), json)
            if (isCurrentSession(session)) _state.update {
                if (it.matchesPlanInputs(refresh.plan, initial.departureMinute)) it.copy(inspection = result) else it
            }
        }
    }

    fun simulateRain() = simulateRainAt(_state.value.departureMinute)

    fun simulateRainEarlier() {
        if (_state.value.rain?.options?.isEmpty() != true) return
        val earlier = _state.value.departureMinute - EARLIER_RAIN_RECHECK_MINUTES
        if (earlier >= 0) simulateRainAt(earlier)
    }

    private fun simulateRainAt(departure: Int) {
        val plan = _state.value.plan ?: return
        val delay = _state.value.rainDelayMinutes
        val session = sessions.session.value
        planAction("延误复算失败", cancellable = true) {
            _state.update { it.withDeparture(departure) }
            val request = plan.rainRequest(departure, delay)
            if (request == null) {
                _state.update { it.copy(notice = "当前计划没有可复算的路段。") }
                return@planAction
            }
            val result = json.decodeFromJsonElement<RainComparison>(api.replan(request))
            if (!isCurrentSession(session)) return@planAction
            require(result.baseVersion == plan.summary.version) { "延误复算返回了其他计划版本" }
            _state.update { if (it.matchesPlanInputs(plan, departure, delay)) it.copy(rain = result) else it }
        }
    }

    fun applyRainOption(plan: HomePlan, comparison: RainComparison, optionId: String) {
        planAction("采用方案失败") {
            val candidate = _state.value.rainCandidate(plan, comparison, optionId, json)
            if (candidate == null) {
                _state.update { it.copy(notice = "方案或计划版本已变化，请重新复算。") }
                return@planAction
            }
            val saved = planOperations.forPlan(plan.summary.id).withLock {
                val current = planDao.currentByPlanId(plan.summary.id)
                current?.version == plan.summary.version && json.parseToJsonElement(current.json) == plan.graph &&
                    planDao.saveCurrent(candidate.toEntity(System.currentTimeMillis()), current.version)
            }
            _state.update {
                if (saved) {
                    it.withPlan(candidate, isSaved = true).copy(notice = "已采用并保存新方案")
                } else it.copy(notice = "方案或计划版本已变化，请重新复算。")
            }
        }
    }

    fun cancelPlanRequest() {
        if (_state.value.canCancelRequest) planJob?.cancel()
    }

    private suspend fun isCurrentSession(expected: AccountSession?): Boolean {
        currentCoroutineContext().ensureActive()
        return sessions.session.value === expected
    }

    private fun planAction(failure: String, cancellable: Boolean = false, action: suspend () -> Unit) {
        if (_state.value.planBusy) return
        _state.update { it.copy(planBusy = true, canCancelRequest = cancellable, notice = null) }
        planJob = viewModelScope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                val notice = when (e.code()) {
                    401 -> "请登录随变账号后重试"
                    403 -> "当前账号无权限"
                    422 -> "$failure，请核对计划输入"
                    429 -> e.rateLimitMessage()
                    else -> "$failure（HTTP ${e.code()}）"
                }
                _state.update { it.copy(notice = notice) }
            } catch (error: Exception) {
                if (BuildConfig.DEBUG) Log.w("SuibianPlan", "$failure: ${error.javaClass.simpleName}")
                _state.update { it.copy(notice = "$failure，请重试。") }
            } finally {
                _state.update { it.copy(planBusy = false, canCancelRequest = false) }
            }
        }
    }

    /** 界面一次性提示；null 表示没有新消息。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** 「30 分钟后出门闹钟」：setAlarmClock 路径（Doze 下准点）。false = 无精确闹钟权限（10.3 引导去设置）。 */
    fun debugScheduleDepartAlarm(notificationsGranted: Boolean = true) {
        viewModelScope.launch {
            val triggerAt = System.currentTimeMillis() + DEPART_DELAY_MS
            val armed = alarmScheduler.scheduleDepartAlarm(triggerAt, DEBUG_ALARM_PLAN_ID)
            _message.value = if (armed) {
                val reminder = "出门闹钟已设，${formatTime(triggerAt, withSeconds = true)} 触发"
                if (notificationsGranted) reminder else "$reminder。请在系统设置允许通知后再测。"
            } else {
                "出门闹钟没设上：无精确闹钟权限（ColorOS：设置 → 应用 → 随变 → 闹钟/精确闹钟）"
            }
        }
    }

    /** 「立即 tick」：10 秒后触发，验证 tick 链路（AlarmReceiver 消费 alarm 表这条通路）。 */
    fun debugScheduleTick() {
        viewModelScope.launch {
            val triggerAt = System.currentTimeMillis() + TICK_DELAY_MS
            val armed = alarmScheduler.scheduleTickAlarm(triggerAt, DEBUG_ALARM_PLAN_ID)
            _message.value = if (armed) {
                "tick 已设：${formatTime(triggerAt, withSeconds = true)} 触发（10 秒后）"
            } else {
                "tick 已按 10 分钟窗口降级设置（无精确权限），提醒可能晚几分钟"
            }
        }
    }

    private fun formatTime(epochMillis: Long, withSeconds: Boolean = false): String =
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern(if (withSeconds) "HH:mm:ss" else "HH:mm"))

    companion object {
        private const val DEPART_DELAY_MS = 30L * 60_000
        private const val TICK_DELAY_MS = 10_000L
    }
}

data class HomeState(
    val health: String? = null,
    val healthLoading: Boolean = false,
    val planBusy: Boolean = false,
    val canCancelRequest: Boolean = false,
    val plan: HomePlan? = null,
    val departureMinute: Int = DEFAULT_DEPARTURE_MINUTE,
    val rainDelayMinutes: Int = DEFAULT_RAIN_DELAY_MINUTES,
    val inspection: PlanInspection? = null,
    val weatherInspection: WeatherInspection? = null,
    val routeRefresh: RouteRefreshDetails? = null,
    val rain: RainComparison? = null,
    val saved: Boolean = false,
    val savedPlansUnavailable: Boolean = false,
    val notice: String? = null,
    val parseIntent: RecognizedIntent? = null,
) {
    internal fun withPlan(value: HomePlan?, isSaved: Boolean = false) = copy(
        plan = value,
        departureMinute = DEFAULT_DEPARTURE_MINUTE,
        rainDelayMinutes = DEFAULT_RAIN_DELAY_MINUTES,
        inspection = null,
        weatherInspection = null,
        routeRefresh = null,
        rain = null,
        saved = isSaved,
        notice = null,
        parseIntent = null,
    )

    internal fun withParseResponse(parsed: ParseResponse, json: Json): HomeState {
        val graph = parsed.draft
        if (graph != null && parsed.questions.isEmpty()) return withPlan(HomePlan.from(graph, json))

        val recognized = parsed.intent?.takeIf { intent -> intent.activities.any { it.label.isNotEmpty() } }
        return copy(
            notice = if (recognized == null) "暂时未能识别这条安排。" else null,
            parseIntent = recognized,
        )
    }

    internal fun matchesPlanInputs(plan: HomePlan, departure: Int, delay: Int? = null): Boolean =
        this.plan == plan && departureMinute == departure && (delay == null || rainDelayMinutes == delay)

    internal fun withRouteRefresh(refresh: RouteRefresh) = copy(
        plan = refresh.plan, routeRefresh = refresh.details, inspection = null, weatherInspection = null, rain = null,
    )

    internal fun rainCandidate(plan: HomePlan, comparison: RainComparison, optionId: String, json: Json): HomePlan? {
        if (!saved || this.plan != plan || rain !== comparison || comparison.baseVersion != plan.summary.version) return null
        val graph = comparison.options.firstOrNull { it.id == optionId }?.planAfter ?: return null
        // 手动试算采用前，草案仍未部署。服务端的 REPLANNING 不改变本机生命周期。
        val prepared = if (plan.summary.status in setOf("DRAFT", "CANDIDATES") &&
            (graph["status"] as? JsonPrimitive)?.content == "REPLANNING"
        ) JsonObject(graph + ("status" to JsonPrimitive(plan.summary.status))) else graph
        return runCatching { HomePlan.from(prepared, json) }.getOrNull()?.takeIf {
            it.summary.id == plan.summary.id && it.summary.version.toLong() == plan.summary.version.toLong() + 1
        }
    }

    internal fun withDeparture(minute: Int): HomeState = if (minute in 0..1439 && minute != departureMinute) {
        copy(departureMinute = minute, inspection = null, weatherInspection = null, rain = null, notice = null)
    } else {
        this
    }

    internal fun withRainDelay(minutes: Int): HomeState = if (minutes in rainDelayChoices && minutes != rainDelayMinutes) {
        copy(rainDelayMinutes = minutes, rain = null, notice = null)
    } else {
        this
    }
}

private const val DEFAULT_DEPARTURE_MINUTE = 7 * 60
private const val DEFAULT_RAIN_DELAY_MINUTES = 15
internal const val EARLIER_RAIN_RECHECK_MINUTES = 10
internal val rainDelayChoices = listOf(DEFAULT_RAIN_DELAY_MINUTES, 30, 45)

data class SavedHomePlan(val entity: PlanEntity, val title: String)
