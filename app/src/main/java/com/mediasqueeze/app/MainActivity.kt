package com.mediasqueeze.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

data class PickedMedia(val uri: Uri, val name: String, val mime: String, val bytes: Long)

class MainActivity : ComponentActivity() {
    private val compressor by lazy { MediaCompressor(this) }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                var selected by remember { mutableStateOf<List<PickedMedia>>(emptyList()) }
                var quality by remember { mutableFloatStateOf(0.82f) }
                var maxEdge by remember { mutableIntStateOf(2560) }
                var busy by remember { mutableStateOf(false) }
                var status by remember { mutableStateOf("请选择照片或视频开始") }
                var results by remember { mutableStateOf<List<String>>(emptyList()) }

                val picker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenMultipleDocuments()
                ) { uris ->
                    val found = uris.mapNotNull { uri ->
                        runCatching {
                            contentResolver.takePersistableUriPermission(
                                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        }
                        MediaCompressor.describe(this, uri)
                    }
                    selected = (selected + found).distinctBy { it.uri }
                    status = "已选择 ${selected.size} 个文件"
                }

                Scaffold(
                    topBar = {
                        TopAppBar(title = {
                            Column {
                                Text("轻压 Media Squeeze 2.0")
                                Text("简体中文版 · 本地处理", style = MaterialTheme.typography.labelSmall)
                            }
                        })
                    }
                ) { padding ->
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        item {
                            Card {
                                Column(Modifier.padding(16.dp)) {
                                    Text("批量压缩", style = MaterialTheme.typography.titleLarge)
                                    Text("选择手机中的图片和视频。原文件默认保留。")
                                    Spacer(Modifier.height(12.dp))
                                    Button(
                                        onClick = { picker.launch(arrayOf("image/*", "video/*")) },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !busy
                                    ) {
                                        Icon(Icons.Default.Add, null)
                                        Spacer(Modifier.width(8.dp))
                                        Text("选择照片和视频")
                                    }
                                }
                            }
                        }
                        item {
                            Text("图片压缩质量：${(quality * 100).toInt()}%")
                            Slider(value = quality, onValueChange = { quality = it }, valueRange = 0.4f..0.95f)
                            Text("图片最长边：${maxEdge}px")
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                listOf(1280, 1920, 2560, 3840).forEachIndexed { i, edge ->
                                    SegmentedButton(
                                        selected = maxEdge == edge,
                                        onClick = { maxEdge = edge },
                                        shape = SegmentedButtonDefaults.itemShape(i, 4)
                                    ) { Text("${edge / 1000.0}K") }
                                }
                            }
                        }
                        item {
                            Text("处理说明：压缩结果保存在应用专属目录；当前测试版不会删除原文件。")
                        }
                        item {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { selected = emptyList(); results = emptyList() },
                                    enabled = !busy
                                ) {
                                    Icon(Icons.Default.DeleteSweep, null)
                                    Text("清空列表")
                                }
                                Button(
                                    onClick = {
                                        if (selected.isEmpty()) {
                                            status = "请先选择文件"
                                        } else {
                                            busy = true
                                            status = "正在处理，请保持应用运行"
                                            lifecycleScope.launch {
                                                val out = mutableListOf<String>()
                                                selected.forEach { item ->
                                                    out += compressor.compress(item, quality, maxEdge)
                                                }
                                                results = out
                                                status = "处理完成"
                                                busy = false
                                            }
                                        }
                                    },
                                    enabled = selected.isNotEmpty() && !busy
                                ) { Text(if (busy) "处理中…" else "开始压缩") }
                            }
                        }
                        item { Text(status, style = MaterialTheme.typography.bodyMedium) }
                        items(selected) { item ->
                            ListItem(
                                leadingContent = {
                                    Icon(
                                        if (item.mime.startsWith("video")) Icons.Default.VideoLibrary else Icons.Default.Image,
                                        null
                                    )
                                },
                                headlineContent = { Text(item.name, maxLines = 1) },
                                supportingContent = {
                                    Text("${item.mime} · ${MediaCompressor.human(item.bytes)}")
                                }
                            )
                        }
                        if (results.isNotEmpty()) {
                            item { Text("处理结果", style = MaterialTheme.typography.titleMedium) }
                            items(results) { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                        item {
                            Text(
                                "安全提示：自动替换原文件尚未开放。请先确认压缩结果正常，再自行决定是否清理原件。",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }
}
