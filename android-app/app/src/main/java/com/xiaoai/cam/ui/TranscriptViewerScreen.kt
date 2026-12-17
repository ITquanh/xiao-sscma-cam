package com.xiaoai.cam.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.xiaoai.cam.data.SpeechTranslateService
import com.xiaoai.cam.data.TranscriptRecord
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Dedicated full-screen transcript viewer:
 * - Lists every saved recording's transcript + translation, newest first
 * - Live search filter across original text / translation / filename
 * - Per-record: copy, share/export, delete
 */
@Composable
fun TranscriptViewerScreen(
    transcripts: List<TranscriptRecord>,
    onDismiss: () -> Unit,
    onDelete: (String) -> Unit,
    onShare: (TranscriptRecord) -> Unit,
    speech: SpeechTranslateService
) {
    var query by remember { mutableStateOf("") }
    var copiedName by remember { mutableStateOf("") }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val cm = remember { ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager }

    val filtered = remember(transcripts, query) {
        val q = query.trim().lowercase(Locale.getDefault())
        if (q.isEmpty()) transcripts
        else transcripts.filter {
            it.audioName.lowercase(Locale.getDefault()).contains(q) ||
                it.transcript.lowercase(Locale.getDefault()).contains(q) ||
                it.translation.lowercase(Locale.getDefault()).contains(q)
        }
    }

    Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Header
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            IconButton(onClick = onDismiss) { Icon(Icons.Default.ArrowBack, contentDescription = "返回") }
            Text(
                "文字稿 (${transcripts.size})",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索文件名 / 原文 / 译文...") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, contentDescription = "清除") }
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (transcripts.isEmpty()) {
            Card(Modifier.fillMaxWidth().padding(top = 20.dp), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("还没有任何文字稿", fontWeight = FontWeight.Bold)
                    Text(
                        "在下方录音列表点「转文字」，转写结果会自动保存到这里，随时查看、搜索、导出。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            return@Column
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(filtered, key = { it.audioName }) { rec ->
                TranscriptCard(
                    rec = rec,
                    copied = copiedName == rec.audioName,
                    onCopy = {
                        val text = buildString {
                            append(rec.transcript)
                            if (rec.translation.isNotBlank()) append("\n\n").append(rec.translation)
                        }
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("transcript", text))
                        copiedName = rec.audioName
                    },
                    onShare = { onShare(rec) },
                    onDelete = { onDelete(rec.audioName) }
                )
            }
        }

        if (filtered.isNotEmpty() && query.isNotEmpty()) {
            Text(
                "匹配 ${filtered.size} / ${transcripts.size} 条",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TranscriptCard(
    rec: TranscriptRecord,
    copied: Boolean,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    var expanded by remember { mutableStateOf(rec.transcript.length > 90 || rec.translation.length > 90) }
    val dateStr = remember(rec.updatedAt) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(rec.updatedAt))
    }

    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(rec.audioName, fontWeight = FontWeight.SemiBold)
                    Text(dateStr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (rec.translation.isNotBlank()) {
                    AssistChip(onClick = {}, label = { Text(rec.targetLang, style = MaterialTheme.typography.labelSmall) })
                }
            }

            val original = rec.transcript.ifBlank { "(未识别到语音)" }
            Text(
                if (expanded || original.length <= 90) "📝 $original" else "📝 ${original.take(90)}…",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.clickable { expanded = !expanded }
            )

            if (rec.translation.isNotBlank()) {
                Text(
                    if (expanded || rec.translation.length <= 90) "🌐 ${rec.translation}" else "🌐 ${rec.translation.take(90)}…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable { expanded = !expanded }
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onCopy) { Text(if (copied) "已复制✓" else "复制") }
                TextButton(onClick = onShare) { Text("导出/分享") }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = onDelete,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("删除") }
            }
        }
    }
}
