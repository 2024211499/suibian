package com.suibian.app.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.suibian.app.data.api.PlanBackupSummary

@Composable
internal fun PlanBackupDialog(
    panel: PlanBackupPanel,
    savedPlans: List<SavedHomePlan>,
    viewModel: PlanBackupViewModel,
) {
    val account = panel.account
    val selection = panel.selection
    if (selection != null) {
        val title: String
        val detail: String
        val confirm: String
        when (selection) {
            is BackupSelection.Upload -> {
                title = "备份「${selection.local.title}」？"
                val localVersion = selection.local.entity.version
                val remote = selection.remote
                detail = if (remote == null) {
                    "将本机版本 $localVersion 保存到当前账号的云备份。"
                } else {
                    "本机版本 $localVersion，云端版本 ${remote.version}、修订 ${remote.revision}。确认后更新云备份。"
                }
                confirm = "确认备份"
            }
            is BackupSelection.Restore -> {
                val backup = selection.document.backup
                title = "恢复「${backup.displayTitle}」？"
                detail = "将云端版本 ${backup.version} 恢复到本机。日历和提醒可在计划中另行部署。"
                confirm = "确认恢复"
            }
        }
        AlertDialog(
            onDismissRequest = { viewModel.dismissSelection(account) },
            title = { Text(title) },
            text = { Text(detail) },
            confirmButton = { Button(onClick = { viewModel.confirm(account) }) { Text(confirm) } },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissSelection(account) }) { Text("返回") }
            },
        )
        return
    }

    AlertDialog(
        onDismissRequest = { viewModel.close(account) },
        title = { Text("计划云备份") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 390.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (panel.busy) Text("正在处理…")
                panel.message?.let { Text(it) }
                Text("云端备份", style = MaterialTheme.typography.titleSmall)
                if (panel.loaded && panel.backups.isEmpty()) Text("还没有云备份")
                for (backup in panel.backups) {
                    TextButton(
                        onClick = { viewModel.selectRestore(account, backup) },
                        enabled = !panel.busy && panel.loaded,
                    ) { Text("恢复「${backup.displayTitle}」· 版本 ${backup.version}") }
                }
                if (savedPlans.isNotEmpty()) {
                    Text("本机计划", style = MaterialTheme.typography.titleSmall)
                    for (local in savedPlans) {
                        TextButton(
                            onClick = { viewModel.selectUpload(account, local) },
                            enabled = !panel.busy && panel.loaded,
                        ) { Text("备份「${local.title}」· 版本 ${local.entity.version}") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { viewModel.close(account) }) { Text("关闭") }
        },
        dismissButton = {
            TextButton(onClick = { viewModel.refresh(account) }, enabled = !panel.busy) { Text("刷新云备份") }
        },
    )
}

private val PlanBackupSummary.displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: planId
