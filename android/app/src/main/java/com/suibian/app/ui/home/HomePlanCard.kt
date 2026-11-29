package com.suibian.app.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import kotlin.math.roundToInt

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun HomePlanCard(
    plan: HomePlan, state: HomeState, viewModel: HomeViewModel, onDeploy: () -> Unit, onOpenHistory: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var editingDeparture by rememberSaveable { mutableStateOf(false) }
    var pendingOption by remember(state.rain) { mutableStateOf<RainOption?>(null) }
    val inspectionAnchor = remember { BringIntoViewRequester() }
    val weatherAnchor = remember { BringIntoViewRequester() }
    val rainAnchor = remember { BringIntoViewRequester() }

    LaunchedEffect(state.inspection) {
        if (expanded && state.inspection != null) {
            withFrameNanos { }
            inspectionAnchor.bringIntoView()
        }
    }
    LaunchedEffect(state.weatherInspection) {
        if (expanded && state.weatherInspection != null) {
            withFrameNanos { }
            weatherAnchor.bringIntoView()
        }
    }
    LaunchedEffect(state.rain) {
        if (expanded && state.rain != null) {
            withFrameNanos { }
            rainAnchor.bringIntoView()
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(plan.summary.displayTitle, style = MaterialTheme.typography.titleLarge)
            val date = plan.summary.date ?: "日期待补充"
            Text("$date · 版本 ${plan.summary.version}", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "展开") }
                TextButton(onClick = viewModel::closePlan, enabled = !state.planBusy) { Text("关闭预览") }
            }
            if (state.planBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            if (!expanded) return@Column

            plan.summary.nodes.forEach { stop ->
                val deadlines = plan.summary.constraints
                    .filter { it.type == "arrive_by" && it.node == stop.id }
                    .mapNotNull { it.time }
                val latest = (deadlines + listOfNotNull(stop.window?.latest)).minOrNull()
                Text(if (latest == null) stop.name else "${stop.name} · 最晚 $latest")
            }
            plan.summary.edges.forEach { leg ->
                val details = listOfNotNull(
                    leg.etaMinutes?.let { "${it.roundToInt()} 分钟" },
                    leg.distanceMeters?.let { "${it.roundToInt()} 米" },
                    leg.source?.let { sourceLabel(it.tag) },
                )
                if (details.isNotEmpty()) Text("路段 · ${details.joinToString(" · ")}")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("试算出发时间 ${formatMinute(state.departureMinute)}", Modifier.weight(1f))
                TextButton(onClick = { editingDeparture = true }, enabled = !state.planBusy) { Text("修改出发时间") }
            }
            Text("试算设置仅用于当前预览。", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = viewModel::savePlan, enabled = !state.planBusy && !state.saved) {
                    Text(if (state.saved) "已保存" else "保存计划")
                }
                Button(onClick = viewModel::inspectPlan, enabled = !state.planBusy) { Text("体检") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = viewModel::inspectWeather, enabled = !state.planBusy) { Text("天气体检") }
                TextButton(onClick = viewModel::refreshRoutes, enabled = !state.planBusy && plan.summary.edges.isNotEmpty()) {
                    Text("刷新天气和路线")
                }
            }
            state.routeRefresh?.let { RefreshResults(it, plan) }
            if (state.saved) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = onDeploy, enabled = !state.planBusy) { Text("部署到日历和提醒") }
                    TextButton(onClick = onOpenHistory, enabled = !state.planBusy) { Text("操作记录") }
                }
            }
            state.inspection?.let { inspection ->
                InspectionResults(
                    result = inspection,
                    plan = plan.summary,
                    departure = state.departureMinute,
                    busy = state.planBusy,
                    onUseRecommendation = viewModel::followDepartureRecommendation,
                    modifier = Modifier.bringIntoViewRequester(inspectionAnchor),
                )
            }
            state.weatherInspection?.let { result ->
                WeatherInspectionResults(result, plan, state, viewModel::followWeatherRecommendation,
                    Modifier.bringIntoViewRequester(weatherAnchor))
            }

            Text("路段延误", style = MaterialTheme.typography.titleMedium)
            Text("按手动设定的首段延误试算。", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rainDelayChoices.forEach { minutes ->
                    FilterChip(
                        selected = state.rainDelayMinutes == minutes,
                        onClick = { viewModel.changeRainDelay(minutes) },
                        enabled = !state.planBusy,
                        label = { Text("$minutes 分钟") },
                    )
                }
            }
            Button(onClick = viewModel::simulateRain, enabled = !state.planBusy) { Text("模拟延误") }
            state.rain?.let { comparison ->
                RainResults(
                    comparison = comparison,
                    plan = plan.summary,
                    state = state,
                    onTryEarlier = viewModel::simulateRainEarlier,
                    onReview = { pendingOption = it },
                    modifier = Modifier.bringIntoViewRequester(rainAnchor),
                )
            }
        }
    }

    val comparison = state.rain
    val option = pendingOption
    if (comparison != null && option != null) {
        AlertDialog(
            onDismissRequest = { pendingOption = null },
            title = { Text("采用这个方案？") },
            text = { Text("将新版本保存到本机。达成把握 ${formatProbability(option.sim.probability)}。") },
            dismissButton = { TextButton(onClick = { pendingOption = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    pendingOption = null
                    viewModel.applyRainOption(plan, comparison, option.id)
                }, enabled = !state.planBusy) { Text("确认采用") }
            },
        )
    }

    if (editingDeparture) {
        DepartureDialog(
            initialMinute = state.departureMinute,
            onDismiss = { editingDeparture = false },
            onConfirm = { minute ->
                viewModel.changeDeparture(minute)
                editingDeparture = false
            },
        )
    }
}

@Composable
private fun RefreshResults(refresh: RouteRefreshDetails, plan: HomePlan) {
    val weather = refresh.weather
    Text("刷新结果 · 起点天气", style = MaterialTheme.typography.titleSmall)
    Text(when (weather.status) {
        "ok" -> "起点预报已更新"
        "partial" -> "起点预报部分可用"
        else -> "起点预报暂不可用"
    })
    weather.hourlyPrecipitation?.let { Text("小时降水量 · $it 毫米") }
    weather.precipFrom?.let { Text("预测开始降雨 · $it") }
    Text(when (weather.bikeAvailable) {
        true -> "当前天气规则允许骑行"
        false -> "当前天气规则限制骑行"
        null -> "骑行条件未知"
    })
    if (weather.attributions.isNotEmpty()) Text("天气来源 · ${weather.attributions.joinToString("、")}")
    weather.warnings.mapNotNull { it.title }.forEach { Text(it) }
    Text("已刷新 ${plan.summary.edges.size - refresh.unrefreshedEdges.size} 条路段 · ${refresh.changed.size} 条数值变化")
    if (refresh.unrefreshedEdges.isNotEmpty()) {
        Text("以下路段沿用上次数据 · ${refresh.unrefreshedEdges.joinToString("、")}")
    }
    refresh.errors.forEach { error ->
        val label = when (error.field) {
            "hourly" -> "小时预报"
            "minutely" -> "分钟预报"
            "warning" -> "天气预警"
            else -> error.field
        }
        Text("$label · ${error.code}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun WeatherInspectionResults(
    result: WeatherInspection,
    plan: HomePlan,
    state: HomeState,
    onUseRecommendation: () -> Unit,
    modifier: Modifier,
) {
    val weather = result.weather
    Text("天气体检结果", modifier, style = MaterialTheme.typography.titleMedium)
    Text(when (weather.status) {
        "applied" -> "已按各路段出发时的预报复算。"
        "blocked" -> "当前预报会限制部分路段，请核对出发时间或交通方式。"
        "partial" -> "天气资料只覆盖部分路段或时段。可以重新查询或选择普通体检。"
        else -> "天气资料暂不可用。可以重新查询或选择普通体检。"
    })
    if (weather.blockedEdges.isNotEmpty()) {
        val labels = weather.blockedEdges.map { id ->
            val leg = plan.summary.edges.firstOrNull { it.id == id }
            val from = plan.summary.nodes.firstOrNull { it.id == leg?.from }?.name
            val to = plan.summary.nodes.firstOrNull { it.id == leg?.to }?.name
            if (from != null && to != null) "$from → $to" else id
        }
        Text("受限制路段 · ${labels.joinToString("、")}")
    }
    if (weather.bikeAvailable != null || plan.summary.edges.any { it.mode in setOf("bike", "ebike") }) {
        Text(when (weather.bikeAvailable) {
            true -> "当前天气规则允许骑行"
            false -> "当前天气规则限制骑行"
            null -> "骑行条件未知"
        })
    }
    val attributions = weather.sources.values.flatMap { it.attributions }.distinct()
    if (attributions.isNotEmpty()) Text("天气来源 · ${attributions.joinToString("、")}")
    result.inspection?.let { inspection ->
        InspectionResults(inspection, plan.summary, state.departureMinute, state.planBusy, onUseRecommendation, Modifier)
    }
}

@Composable
private fun DepartureDialog(initialMinute: Int, onDismiss: () -> Unit, onConfirm: (Int) -> Unit) {
    var text by rememberSaveable(initialMinute) { mutableStateOf(formatMinute(initialMinute)) }
    val minute = parseDepartureMinute(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("修改出发时间") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("出发时间（24 小时制）") },
                supportingText = { Text("例如 07:30") },
                singleLine = true,
                isError = minute == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            )
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = { minute?.let(onConfirm) }, enabled = minute != null) { Text("应用时间") }
        },
    )
}

@Composable
private fun InspectionResults(
    result: PlanInspection,
    plan: PlanSummary,
    departure: Int,
    busy: Boolean,
    onUseRecommendation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Text(
        "${formatMinute(departure)} 出发 · 达成把握 ${formatProbability(result.probability)}",
        modifier = modifier,
        style = MaterialTheme.typography.titleSmall,
    )
    val target = result.targetProbability ?: plan.targetProbability
    target?.let {
        val assessment = if (result.probability >= it) "达到目标" else "低于目标"
        Text("$assessment（${formatProbability(it)}）")
    }
    val suggestedMinute = result.departBy?.let(::parseDepartureMinute)
    if (suggestedMinute == null) {
        Text("未找到满足目标把握的出发时间")
    } else {
        Text("建议最晚 ${formatMinute(suggestedMinute)} 出发")
        if (suggestedMinute < departure) {
            TextButton(onClick = onUseRecommendation, enabled = !busy) { Text("按建议调整并重算") }
        }
    }
    plan.nodes.firstOrNull { it.id == result.weakest?.node }?.let { Text("最薄弱环节是${it.name}") }
    result.perNode.forEach { prediction ->
        val stop = plan.nodes.firstOrNull { it.id == prediction.node } ?: return@forEach
        val slack = prediction.slackP50?.let { "${it.roundToInt()} 分钟" } ?: "未知"
        Text("${stop.name} · 较保守到达 ${formatPlanArrival(prediction.arrivalP90)} · 余量 $slack")
    }
    val sourceNames = result.sources.map { sourceLabel(it.tag) }.distinct()
    if (sourceNames.isNotEmpty()) Text("推演输入来源 · ${sourceNames.joinToString("、")}")
}

@Composable
private fun RainResults(
    comparison: RainComparison,
    plan: PlanSummary,
    state: HomeState,
    onTryEarlier: () -> Unit,
    onReview: (RainOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    val before = formatProbability(comparison.before.probability)
    val after = formatProbability(comparison.after.probability)
    Text(
        "${formatMinute(state.departureMinute)} 出发 · 首段延误 ${state.rainDelayMinutes} 分钟",
        style = MaterialTheme.typography.bodySmall,
    )
    Text("达成把握 $before → $after", modifier = modifier, style = MaterialTheme.typography.titleSmall)
    if (comparison.affected.isEmpty()) Text("引擎未报告受影响的环节")
    comparison.affected.forEach { impact ->
        val name = plan.nodes.firstOrNull { it.id == impact.node }?.name ?: impact.node
        val previous = impact.before.arrivalP90
        val updated = impact.after.arrivalP90
        val change = if (previous != null && updated != null) {
            val difference = updated.roundToInt() - previous.roundToInt()
            when {
                difference > 0 -> "，推迟 $difference 分钟"
                difference < 0 -> "，提前 ${-difference} 分钟"
                else -> ""
            }
        } else {
            ""
        }
        Text("$name · 较保守到达 ${formatPlanArrival(previous)} → ${formatPlanArrival(updated)}$change")
    }
    if (comparison.options.isEmpty()) {
        Text("当前没有达到目标把握的方案")
        if (state.departureMinute >= EARLIER_RAIN_RECHECK_MINUTES) {
            TextButton(onClick = onTryEarlier, enabled = !state.planBusy) {
                Text("提前 $EARLIER_RAIN_RECHECK_MINUTES 分钟再模拟")
            }
        } else {
            Text("可调整试算设置，或核对是否能调整活动时间。")
        }
    }
    comparison.options.forEachIndexed { index, option ->
        val label = if (option.id == "keep_route") "可保留原路线" else "调整方案 ${index + 1}"
        Text("$label · 达成把握 ${formatProbability(option.sim.probability)}")
        if (state.saved && option.planAfter != null) {
            TextButton(onClick = { onReview(option) }, enabled = !state.planBusy) { Text("查看采用确认") }
        }
    }
}

private fun formatProbability(value: Double) = NumberFormat.getPercentInstance().apply {
    maximumFractionDigits = 2
}.format(value)

private fun sourceLabel(tag: String): String = when (tag) {
    "amap_route" -> "高德路线"
    "default" -> "默认估计"
    "estimated" -> "估算"
    "user" -> "用户输入"
    else -> tag
}
