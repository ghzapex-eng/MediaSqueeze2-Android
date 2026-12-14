package com.mediasqueeze.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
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
                var largestItems by remember { mutableStateOf<List<PickedMedia>>(emptyList()) }
                var largestChecked by remember { mutableStateOf<Set<String>>(emptySet()) }
                var scanningLargest by remember { mutableStateOf(false) }
                var scanCoverage by remember { mutableStateOf("尚未扫描") }
                var pendingReplace by remember { mutableStateOf<CompressionOutcome?>(null) }

                fun hasMediaPermission(permission: String): Boolean =
                    checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED

                fun hasAnyMediaAccess(): Boolean = when {
                    android.os.Build.VERSION.SDK_INT >= 34 ->
                        hasMediaPermission(android.Manifest.permission.READ_MEDIA_IMAGES) ||
                            hasMediaPermission(android.Manifest.permission.READ_MEDIA_VIDEO) ||
                            hasMediaPermission(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                    android.os.Build.VERSION.SDK_INT >= 33 ->
                        hasMediaPermission(android.Manifest.permission.READ_MEDIA_IMAGES) ||
                            hasMediaPermission(android.Manifest.permission.READ_MEDIA_VIDEO)
                    else -> hasMediaPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                }

                fun runLargestScan() {
                    scanningLargest = true
                    status = "正在扫描手机媒体库，按文件大小排序…"
                    lifecycleScope.launch {
                        try {
                            val scan = MediaScanner.scanLargest(this@MainActivity, 100)
                            largestItems = scan.items
                            largestChecked = scan.items.map { it.uri.toString() }.toSet()
                            scanCoverage = scan.accessDescription
                            status = "扫描完成：找到 " + scan.items.size + " 个最大文件（图片 " +
                                scan.imageCount + " 个，视频 " + scan.videoCount + " 个）"
                        } catch (t: Throwable) {
                            status = "扫描失败：" + (t.message ?: "未知错误")
                        } finally {
                            scanningLargest = false
                        }
                    }
                }

                val scanPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { permissions ->
                    if (hasAnyMediaAccess()) {
                        runLargestScan()
                    } else {
                        status = "未获得媒体读取权限。请在系统弹窗中允许访问照片和视频，或到设置中修改权限。"
                    }
                }

                fun requestLargestScan() {
                    if (hasAnyMediaAccess()) {
                        runLargestScan()
                    } else {
                        scanPermissionLauncher.launch(MediaScanner.permissionsToRequest())
                    }
                }

                fun addUris(uris: List<Uri>, source: String) {
                    val found = uris.mapNotNull { uri ->
                        runCatching {
                            contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        }
                        MediaCompressor.describe(this@MainActivity, uri)
                    }
                    val beforeCount = selected.size
                    selected = (selected + found).distinctBy { it.uri }
                    val addedCount = selected.size - beforeCount
                    status = source + "：本次新增 " + addedCount + " 个，累计 " + selected.size + " 个文件"
                }

                // Native Android Photo Picker: supports selecting images and videos together.
                val photoPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickMultipleVisualMedia(100)
                ) { uris ->
                    addUris(uris, "相册多选")
                }

                // SAF picker remains available for folders/providers that expose files outside the gallery.
                val filePicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenMultipleDocuments()
                ) { uris ->
                    addUris(uris, "文件选择")
                }

                val unsavedCount = results.count { it.error == null && it.savedUri == null }
                val savedCount = results.count { it.error == null && it.savedUri != null }
                val successfulCount = results.count { it.error == null }
                val failedCount = results.count { it.error != null }
                val totalBefore = results.filter { it.error == null }.sumOf { it.beforeBytes }
                val totalAfter = results.filter { it.error == null }.sumOf { it.compressedBytes }

                Scaffold(
                    topBar = {
                        TopAppBar(title = {
                            Column {
                                Text("轻压 Media Squeeze 2.2")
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
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("批量选择", style = MaterialTheme.typography.titleLarge)
                                    Text("可以在系统相册中一次勾选多张照片和多个视频（最多 100 项）。")
                                    Button(
                                        onClick = {
                                            photoPicker.launch(
                                                PickVisualMediaRequest(
                                                    ActivityResultContracts.PickVisualMedia.ImageAndVideo
                                                )
                                            )
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !busy
                                    ) {
                                        Icon(Icons.Default.Add, null)
                                        Spacer(Modifier.width(8.dp))
                                        Text("从相册批量多选（最多 100 个）")
                                    }
                                    OutlinedButton(
                                        onClick = { filePicker.launch(arrayOf("image/*", "video/*")) },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !busy
                                    ) {
                                        Text("从文件管理器选择")
                                    }
                                    Text(
                                        "已选择 " + selected.size + " 个文件",
                                        color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                }
                            }
                        }
                        item {
                            Card {
                                Column(
                                    Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text("手机空间大户扫描", style = MaterialTheme.typography.titleLarge)
                                    Text("扫描照片和视频，按文件大小从大到小排序，只列出最占空间的前 100 个。")
                                    Button(
                                        onClick = { requestLargestScan() },
                                        enabled = !busy && !scanningLargest,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(if (scanningLargest) "正在扫描…" else "扫描手机最大的 100 个文件")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            scanPermissionLauncher.launch(MediaScanner.permissionsToRequest())
                                        },
                                        enabled = !busy && !scanningLargest,
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("修改照片 / 视频访问权限") }
                                    if (scanningLargest) LinearProgressIndicator(Modifier.fillMaxWidth())
                                    Text(scanCoverage, style = MaterialTheme.typography.bodySmall)
                                    if (largestItems.isNotEmpty()) {
                                        Text(
                                            "已勾选 " + largestChecked.size + " / " + largestItems.size + " 个",
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(
                                                onClick = { largestChecked = largestItems.map { it.uri.toString() }.toSet() },
                                                enabled = !busy
                                            ) { Text("全选") }
                                            OutlinedButton(
                                                onClick = { largestChecked = emptySet() },
                                                enabled = !busy
                                            ) { Text("取消全选") }
                                        }
                                        Button(
                                            onClick = {
                                                val chosen = largestItems.filter { it.uri.toString() in largestChecked }
                                                val oldCount = selected.size
                                                selected = (selected + chosen).distinctBy { it.uri }
                                                val added = selected.size - oldCount
                                                status = "已将 " + added + " 个大文件加入压缩列表；当前待压缩 " + selected.size + " 个"
                                            },
                                            enabled = largestChecked.isNotEmpty() && !busy,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text("加入压缩列表（" + largestChecked.size + "）")
                                        }
                                    }
                                }
                            }
                        }
                        if (largestItems.isNotEmpty()) {
                            item {
                                Text("最大文件 TOP 100", style = MaterialTheme.typography.titleLarge)
                            }
                            items(largestItems, key = { "largest_" + it.uri.toString() }) { media ->
                                ListItem(
                                    leadingContent = {
                                        Checkbox(
                                            checked = media.uri.toString() in largestChecked,
                                            onCheckedChange = { checked ->
                                                largestChecked = if (checked) {
                                                    largestChecked + media.uri.toString()
                                                } else {
                                                    largestChecked - media.uri.toString()
                                                }
                                            },
                                            enabled = !busy
                                        )
                                    },
                                    headlineContent = { Text(media.name, maxLines = 1) },
                                    supportingContent = {
                                        Text(
                                            MediaCompressor.human(media.bytes) + " · " +
                                                if (media.mime.startsWith("video/")) "视频" else "图片"
                                        )
                                    },
                                    trailingContent = {
                                        Icon(
                                            if (media.mime.startsWith("video/")) Icons.Default.VideoLibrary else Icons.Default.Image,
                                            contentDescription = null
                                        )
                                    }
                                )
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
                                                    val batch = selected.toList()
                                                    batch.forEachIndexed { index, item ->
                                                        status = "正在压缩 " + (index + 1) + "/" + batch.size + "：" + item.name
                                                        val result = compressor.compress(
                                                            item,
                                                            photoQuality,
                                                            imageMaxEdge,
                                                            videoQuality,
                                                            videoMaxShortSide
                                                        )
                                                        results = results + result
                                                    }
                                                    status = "压缩结束：成功 " +
                                                        results.count { it.error == null } + " 个，失败 " +
                                                        results.count { it.error != null } + " 个。可一键保存全部成功结果。"
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        }
                                    },
                                    enabled = selected.isNotEmpty() && !busy
                                ) { Text(if (busy) "处理中…" else "开始批量压缩") }
                            }
                        }
                        item {
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(status, style = MaterialTheme.typography.bodyMedium)
                        }
                        items(selected, key = { it.uri.toString() }) { item ->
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
                            item {
                                Card {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("本批次统计", style = MaterialTheme.typography.titleMedium)
                                        Text("成功 " + successfulCount + " 个 · 失败 " + failedCount + " 个")
                                        Text("已保存 " + savedCount + " 个 · 待保存 " + unsavedCount + " 个")
                                        Text(
                                            "压缩前 " + MediaCompressor.human(totalBefore) +
                                                " → 压缩后 " + MediaCompressor.human(totalAfter)
                                        )
                                        Text(
                                            "预计节省 " + MediaCompressor.human((totalBefore - totalAfter).coerceAtLeast(0L)),
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Button(
                                            onClick = {
                                                val batch = results.filter { it.error == null && it.savedUri == null }
                                                lifecycleScope.launch {
                                                    busy = true
                                                    var saved = 0
                                                    var failed = 0
                                                    try {
                                                        batch.forEachIndexed { index, result ->
                                                            status = "正在批量保存 " + (index + 1) + "/" + batch.size + "：" + result.source.name
                                                            try {
                                                                val uri = compressor.saveToGallery(result)
                                                                results = results.map {
                                                                    if (it.id == result.id) {
                                                                        it.copy(
                                                                            savedUri = uri,
                                                                            tempFile = null,
                                                                            note = "已保存到系统相册"
                                                                        )
                                                                    } else it
                                                                }
                                                                saved++
                                                            } catch (t: Throwable) {
                                                                results = results.map {
                                                                    if (it.id == result.id) it.copy(
                                                                        note = "保存失败：" + (t.message ?: "未知错误")
                                                                    ) else it
                                                                }
                                                                failed++
                                                            }
                                                        }
                                                        status = "批量保存结束：成功 " + saved + " 个，失败 " + failed + " 个。失败项目仍保留压缩临时文件，可单独重试。"
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                            enabled = unsavedCount > 0 && !busy,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(if (busy) "批量处理中…" else "一键保存全部成功结果（" + unsavedCount + "）")
                                        }
                                    }
                                }
                            }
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
                                                        enabled = !busy && result.note?.contains("原文件已删除") != true
                                                    ) { Text("替换原文件") }
                                                }
                                            } else {
                                                Text("尚未保存到手机相册", style = MaterialTheme.typography.bodySmall)
                                                Button(
                                                    onClick = {
                                                        lifecycleScope.launch {
                                                            busy = true
                                                            status = "正在保存到系统相册…"
                                                            try {
                                                                val uri = compressor.saveToGallery(result)
                                                                results = results.map {
                                                                    if (it.id == result.id) it.copy(
                                                                        savedUri = uri,
                                                                        tempFile = null,
                                                                        note = "已保存到系统相册"
                                                                    ) else it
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
                                                ) { Text("单独保存此文件") }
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
                                "提示：批量保存只会把成功且通过验证的压缩结果写入系统相册。每个文件单独处理，个别失败不会中断整批任务，也不会删除失败文件的原件。",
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
                                                    tempFile = null,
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
