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
                var photoQuality by remember { mutableFloatStateOf(0.82f) }
                var videoQuality by remember { mutableFloatStateOf(0.72f) }
                var imageMaxEdge by remember { mutableIntStateOf(2560) }
                var videoMaxShortSide by remember { mutableIntStateOf(1080) }
                var busy by remember { mutableStateOf(false) }
                var status by remember { mutableStateOf("请选择照片或视频开始") }
                var results by remember { mutableStateOf<List<CompressionOutcome>>(emptyList()) }
                var pendingReplace by remember { mutableStateOf<CompressionOutcome?>(null) }

                val picker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenMultipleDocuments()
                ) { uris ->
                    val found = uris.mapNotNull { uri ->
                        runCatching {
                            contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            )
                        }
                        MediaCompressor.describe(this@MainActivity, uri)
                    }
                    selected = (selected + found).distinctBy { it.uri }
                    status = "已选择 " + selected.size + " 个文件"
                }

                Scaffold(
                    topBar = {
                        TopAppBar(title = {
                            Column {
                                Text("轻压 Media Squeeze 2.1")
                                Text("简体中文版 · 本地处理 · 不上传云端", style = MaterialTheme.typography.labelSmall)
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
                                    Text("压缩结果可保存到系统相册；确认后也可删除原件。")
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
                            Text("图片质量：" + (photoQuality * 100).toInt() + "%")
                            Slider(value = photoQuality, onValueChange = { photoQuality = it }, valueRange = 0.4f..0.95f)
                            Text("图片最长边：" + imageMaxEdge + " px")
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                listOf(1280, 1920, 2560, 3840).forEachIndexed { i, edge ->
                                    SegmentedButton(
                                        selected = imageMaxEdge == edge,
                                        onClick = { imageMaxEdge = edge },
                                        shape = SegmentedButtonDefaults.itemShape(i, 4)
                                    ) { Text(edge.toString()) }
                                }
                            }
                        }
                        item {
                            Text("视频质量：" + (videoQuality * 100).toInt() + "%")
                            Slider(value = videoQuality, onValueChange = { videoQuality = it }, valueRange = 0.4f..0.95f)
                            Text("视频分辨率上限（短边）：" + videoMaxShortSide + " px")
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                listOf(480, 720, 1080, 1440).forEachIndexed { i, edge ->
                                    SegmentedButton(
                                        selected = videoMaxShortSide == edge,
                                        onClick = { videoMaxShortSide = edge },
                                        shape = SegmentedButtonDefaults.itemShape(i, 4)
                                    ) { Text(edge.toString()) }
                                }
                            }
                            Text(
                                "视频质量会映射为 H.264 目标码率；设备编码器可能对目标码率做有限调整。",
                                style = MaterialTheme.typography.bodySmall
                            )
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
                                            results = emptyList()
                                            lifecycleScope.launch {
                                                try {
                                                    selected.forEachIndexed { index, item ->
                                                        status = "正在压缩 " + (index + 1) + "/" + selected.size + "：" + item.name
                                                        val result = compressor.compress(
                                                            item,
                                                            photoQuality,
                                                            imageMaxEdge,
                                                            videoQuality,
                                                            videoMaxShortSide
                                                        )
                                                        results = results + result
                                                    }
                                                    status = "处理完成。请在每个结果卡片中保存或替换原件。"
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        }
                                    },
                                    enabled = selected.isNotEmpty() && !busy
                                ) { Text(if (busy) "处理中…" else "开始压缩") }
                            }
                        }
                        item {
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(status, style = MaterialTheme.typography.bodyMedium)
                        }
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
                                    Text(item.mime + " · " + MediaCompressor.human(item.bytes))
                                }
                            )
                        }
                        if (results.isNotEmpty()) {
                            item { Text("压缩结果", style = MaterialTheme.typography.titleLarge) }
                            items(results, key = { it.id }) { result ->
                                Card {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(result.source.name, style = MaterialTheme.typography.titleMedium)
                                        if (result.error != null) {
                                            Text("压缩失败：" + result.error, color = MaterialTheme.colorScheme.error)
                                        } else {
                                            Text(
                                                "原文件：" + MediaCompressor.human(result.beforeBytes) +
                                                    "  →  压缩后：" + MediaCompressor.human(result.compressedBytes)
                                            )
                                            Text(
                                                "节省：" + MediaCompressor.human((result.beforeBytes - result.compressedBytes).coerceAtLeast(0L)),
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            if (result.savedUri != null) {
                                                Text("已保存到系统相册：" + result.outputName, color = MaterialTheme.colorScheme.primary)
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    OutlinedButton(onClick = {
                                                        val intent = Intent(Intent.ACTION_VIEW).apply {
                                                            setDataAndType(result.savedUri, result.outputMime)
                                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                        }
                                                        runCatching { startActivity(intent) }
                                                            .onFailure { status = "无法打开文件：" + (it.message ?: "未知错误") }
                                                    }) { Text("打开压缩版") }
                                                    Button(
                                                        onClick = { pendingReplace = result },
                                                        enabled = !busy
                                                    ) { Text("替换原文件") }
                                                }
                                            } else {
                                                Button(
                                                    onClick = {
                                                        lifecycleScope.launch {
                                                            busy = true
                                                            status = "正在保存到系统相册…"
                                                            try {
                                                                val uri = compressor.saveToGallery(result)
                                                                results = results.map {
                                                                    if (it.id == result.id) it.copy(savedUri = uri, note = "已保存到系统相册")
                                                                    else it
                                                                }
                                                                status = "保存成功：" + result.outputName
                                                            } catch (t: Throwable) {
                                                                status = "保存失败：" + (t.message ?: "未知错误")
                                                            } finally {
                                                                busy = false
                                                            }
                                                        }
                                                    },
                                                    enabled = !busy,
                                                    modifier = Modifier.fillMaxWidth()
                                                ) { Text("保存到手机相册") }
                                                Button(
                                                    onClick = { pendingReplace = result },
                                                    enabled = !busy,
                                                    modifier = Modifier.fillMaxWidth()
                                                ) { Text("保存压缩版并替换原文件") }
                                            }
                                            if (result.note != null) Text(result.note, style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            Text(
                                "安全规则：压缩文件先完成解码/播放信息验证，再保存到相册。替换原件时先确认压缩版已落盘，再尝试删除原件；删除失败会保留两份，不会冒险清空。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }

                if (pendingReplace != null) {
                    val target = pendingReplace!!
                    AlertDialog(
                        onDismissRequest = { pendingReplace = null },
                        title = { Text("确认替换原文件？") },
                        text = {
                            Text(
                                "软件会先把已经验证的压缩版保存到手机相册，然后尝试删除原文件。\n\n" +
                                    "删除原文件后无法通过本软件撤销。若系统不允许删除，压缩版仍会保留，原文件不会被强制删除。"
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingReplace = null
                                lifecycleScope.launch {
                                    busy = true
                                    status = "正在保存压缩版并替换原文件…"
                                    try {
                                        val replacement = compressor.replaceOriginal(target)
                                        results = results.map {
                                            if (it.id == target.id) {
                                                it.copy(
                                                    savedUri = replacement.outputUri,
                                                    note = replacement.message
                                                )
                                            } else it
                                        }
                                        status = replacement.message
                                    } catch (t: Throwable) {
                                        status = "替换失败：" + (t.message ?: "未知错误")
                                    } finally {
                                        busy = false
                                    }
                                }
                            }) { Text("确认替换") }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingReplace = null }) { Text("取消") }
                        }
                    )
                }
            }
        }
    }
}
