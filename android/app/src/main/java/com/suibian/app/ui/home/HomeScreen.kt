package com.suibian.app.ui.home

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.suibian.app.BuildConfig
import com.suibian.app.data.api.AccountSession
import com.suibian.app.deployment.DeploymentHistoryScreen
import com.suibian.app.deployment.DeploymentScreen
import com.suibian.app.deployment.DeploymentViewModel

@Composable
fun HomeScreen(
    viewModel: HomeViewModel = hiltViewModel(),
    deploymentViewModel: DeploymentViewModel = hiltViewModel(),
    accountViewModel: AccountViewModel = hiltViewModel(),
    backupViewModel: PlanBackupViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val session by accountViewModel.session.collectAsState()
    val deployment by deploymentViewModel.editor.collectAsState()
    val history by deploymentViewModel.history.collectAsState()
    val backups by backupViewModel.state.collectAsState()
    val account = session?.takeIf { it.accountKey != null && it.activeAt(System.currentTimeMillis()) }
    val currentDeployment = deployment?.takeIf { it.account === account }
    val currentHistory = history?.takeIf { it.account === account }

    LaunchedEffect(account, currentDeployment != null) {
        if (account != null && currentDeployment == null) viewModel.refreshSavedPreview()
    }
    if (account != null && currentHistory != null) {
        key(account.sessionId) { DeploymentHistoryScreen(currentHistory, deploymentViewModel) }
        return
    }
    if (account != null && currentDeployment != null) {
        key(account.sessionId) { DeploymentScreen(currentDeployment, deploymentViewModel) }
        return
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("随变", style = MaterialTheme.typography.headlineMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (state.healthLoading) "正在检查服务…" else state.health.orEmpty())
            TextButton(onClick = viewModel::refreshHealth, enabled = !state.healthLoading) { Text("刷新") }
        }
        AccountPanel(accountViewModel)
        if (account != null && state.account === account) {
            key(account.sessionId) {
                TextButton(onClick = { backupViewModel.open(account) }) { Text("计划云备份") }
                AccountPlans(account, state, viewModel, deploymentViewModel)
                backups?.takeIf { it.account === account }?.let { PlanBackupDialog(it, state.savedPlans, backupViewModel) }
            }
        }
    }
}

@Composable
private fun AccountPlans(
    account: AccountSession,
    state: HomeState,
    viewModel: HomeViewModel,
    deploymentViewModel: DeploymentViewModel,
) {
    var input by rememberSaveable { mutableStateOf("") }

    OutlinedTextField(
        value = input,
        onValueChange = { input = it },
        enabled = !state.planBusy,
        modifier = Modifier.fillMaxWidth(),
        label = { Text("说一句话") },
        placeholder = { Text("例如：明早8点三教上课") },
        minLines = 2,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { viewModel.parse(input, account) }, enabled = input.isNotBlank() && !state.planBusy) {
            Text("录入计划")
        }
        if (state.canCancelRequest) {
            TextButton(onClick = viewModel::cancelPlanRequest) { Text("取消请求") }
        }
    }
    state.notice?.let { Text(it) }
    state.parseIntent?.let { intent ->
        Text("识别到的目的", style = MaterialTheme.typography.titleMedium)
        intent.activities.filter { it.label.isNotEmpty() }.distinctBy { it.label }.forEach { activity ->
            Text(activity.label)
        }
        Text("路线暂未生成。", style = MaterialTheme.typography.bodySmall)
    }
    state.plan?.let { plan ->
        key(plan.summary.id, plan.summary.version) {
            HomePlanCard(
                plan, state, viewModel,
                onDeploy = { deploymentViewModel.open(account, plan, state.departureMinute) },
                onOpenHistory = { deploymentViewModel.openHistory(account, plan.summary.id, plan.summary.version) },
            )
        }
    }

    if (state.savedPlansUnavailable) Text("暂时无法读取已保存计划")
    if (state.savedPlans.isNotEmpty()) {
        Text("已保存计划", style = MaterialTheme.typography.titleMedium)
        for (entry in state.savedPlans) {
            TextButton(onClick = { viewModel.openSavedPlan(entry.entity, account) }, enabled = !state.planBusy) {
                Text("${entry.title} · 版本 ${entry.entity.version}")
            }
        }
    }
    if (state.unclaimedPlans.isNotEmpty()) LegacyPlanClaims(account, state, viewModel)
    if (BuildConfig.DEBUG) DebugReminders(account, state.debugMessage, viewModel)
}

@Composable
private fun LegacyPlanClaims(account: AccountSession, state: HomeState, viewModel: HomeViewModel) {
    var showList by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<LegacyHomePlan?>(null) }
    TextButton(onClick = { showList = true }, enabled = !state.planBusy) {
        Text("待认领的本机旧计划（${state.unclaimedPlans.size}）")
    }
    if (showList) {
        AlertDialog(
            onDismissRequest = { showList = false },
            title = { Text("选择要认领的旧计划") },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    for (entry in state.unclaimedPlans) {
                        TextButton(onClick = { selected = entry; showList = false }) { Text(entry.title) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showList = false }) { Text("关闭") } },
        )
    }
    selected?.let { plan ->
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text("认领到 ${account.username}？") },
            text = { Text("将「${plan.title}」及其版本、操作记录和提醒归入该账号。未到点且版本匹配的随变提醒会恢复。") },
            confirmButton = {
                Button(onClick = {
                    selected = null
                    viewModel.claimLegacy(plan.planId, account)
                }) { Text("确认认领") }
            },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun DebugReminders(account: AccountSession, message: String?, viewModel: HomeViewModel) {
    val context = LocalContext.current
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> viewModel.debugScheduleDepartAlarm(account, notificationsGranted = granted) }
    Text("闹钟调试", style = MaterialTheme.typography.titleSmall)
    Button(onClick = {
        val needsNotifPermission = Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS,
        ) != PackageManager.PERMISSION_GRANTED
        if (needsNotifPermission) notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        else viewModel.debugScheduleDepartAlarm(account)
    }) { Text("30 分钟后出门闹钟") }
    Button(onClick = { viewModel.debugScheduleTick(account) }) { Text("立即 tick") }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
