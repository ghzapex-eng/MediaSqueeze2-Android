package com.mediasqueeze.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PickedMedia(val uri: Uri, val name: String, val mime: String, val bytes: Long)

class MainActivity : ComponentActivity() {
    private val compressor by lazy { MediaCompressor(this) }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { compressor.cleanupStaleTemporaryFiles() }
        }
        setContent {
            MaterialTheme {
                var selected by remember { mutableStateOf<List<PickedMedia>>(emptyList()) }
                var pickerMode by remember { mutableIntStateOf(2) } // 0 = images, 1 = videos, 2 = both
                var showBatchReplaceHelp by remember { mutableStateOf(false) }
                var batchReplaceHelpMessage by remember { mutableStateOf("") }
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
                var pendingSystemDelete by remember { mutableStateOf<CompressionOutcome?>(null) }
                var pendingBatchSystemDelete by remember { mutableStateOf<List<CompressionOutcome>>(emptyList()) }
                var pendingBatchSkippedCount by remember { mutableIntStateOf(0) }
                var processingMedia by remember { mutableStateOf<PickedMedia?>(null) }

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
                            val scan = MediaScanner.scanLargest(this@MainActivity, 50)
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
                        val mediaStoreUri = if (Build.VERSION.SDK_INT >= 29 &&
                            DocumentsContract.isDocumentUri(this@MainActivity, uri)
                        ) {
                            runCatching { MediaStore.getMediaUri(this@MainActivity, uri) }.getOrNull()
                        } else null
                        MediaCompressor.describe(this@MainActivity, mediaStoreUri ?: uri)
                    }
                    val beforeCount = selected.size
                    selected = (selected + found).distinctBy { it.uri }
                    val addedCount = selected.size - beforeCount
                    status = source + "：本次新增 " + addedCount + " 个，累计 " + selected.size + " 个文件"
                }

                // Native Android Photo Picker: supports selecting images and videos together.
                val deleteAuthorizationLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { activityResult ->
                    val batchTargets = pendingBatchSystemDelete
                    pendingBatchSystemDelete = emptyList()
                    val target = pendingSystemDelete
                    pendingSystemDelete = null

                    if (batchTargets.isNotEmpty()) {
                        lifecycleScope.launch {
                            try {
                                if (activityResult.resultCode == Activity.RESULT_OK) {
                                    var renameFailed = 0
                                    val names = mutableMapOf<String, String>()
                                    batchTargets.forEach { item ->
                                        val name = runCatching { compressor.renameReplacement(item) }.getOrNull()
                                        if (name == null) renameFailed++ else names[item.id] = name
                                    }
                                    results = results.map { item ->
                                        if (batchTargets.any { it.id == item.id }) {
                                            val name = names[item.id]
                                            item.copy(
                                                originalDeleted = true,
                                                note = if (name != null) {
                                                    "批量替换完成：原文件已删除，压缩版名称：" + name
                                                } else {
                                                    "原文件已批量删除；压缩版已保存，但自动改名失败，当前名称：" + item.outputName
                                                }
                                            )
                                        } else item
                                    }
                                    status = buildString {
                                        append("批量替换完成：已删除 ")
                                        append(batchTargets.size)
                                        append(" 个原文件。")
                                        if (pendingBatchSkippedCount > 0) {
                                            append("另有 ")
                                            append(pendingBatchSkippedCount)
                                            append(" 个来源不支持批量删除，原文件已保留。")
                                        }
                                        if (renameFailed > 0) {
                                            append("其中 ")
                                            append(renameFailed)
                                            append(" 个压缩文件未能自动改名。")
                                        }
                                    }
                                    if (pendingBatchSkippedCount > 0) {
                                        batchReplaceHelpMessage =
                                            "系统已批量替换 " + batchTargets.size + " 个文件；另有 " +
                                                pendingBatchSkippedCount + " 个文件来源为只读媒体链接，安卓不允许应用删除原件。压缩版已经保存，原件保持不变。请通过“手机空间大户扫描”或“文件管理器”重新添加这些原文件，再进行替换。"
                                        showBatchReplaceHelp = true
                                    }
                                } else {
                                    results = results.map { item ->
                                        if (batchTargets.any { it.id == item.id }) {
                                            item.copy(note = "批量替换已取消：压缩版已保存，原文件仍保留。")
                                        } else item
                                    }
                                    status = buildString {
                                        append("你取消了系统授权，")
                                        append(batchTargets.size)
                                        append(" 个原文件均未删除，压缩版仍已保存。")
                                        if (pendingBatchSkippedCount > 0) {
                                            append("另有 ")
                                            append(pendingBatchSkippedCount)
                                            append(" 个文件来源不支持批量删除。")
                                        }
                                    }
                                }
                                pendingBatchSkippedCount = 0
                            } finally {
                                busy = false
                            }
                        }
                    } else if (target != null) {
                        lifecycleScope.launch {
                            try {
                                val message = if (activityResult.resultCode == Activity.RESULT_OK) {
                                    val replacementName = compressor.renameReplacement(target)
                                    "替换成功：压缩版已保存为 " + replacementName + "；原文件已删除（已通过系统授权）。"
                                } else {
                                    "压缩版已安全保存，但系统删除授权未通过，原文件仍然保留。"
                                }
                                results = results.map {
                                    if (it.id == target.id) it.copy(
                                        originalDeleted = activityResult.resultCode == Activity.RESULT_OK,
                                        note = message
                                    ) else it
                                }
                                status = message
                            } catch (t: Throwable) {
                                val message = if (activityResult.resultCode == Activity.RESULT_OK) {
                                    "原文件已删除，但压缩版自动改名失败：" + (t.message ?: "未知错误")
                                } else {
                                    "压缩版已保存，原文件未删除。"
                                }
                                results = results.map {
                                    if (it.id == target.id) it.copy(
                                        originalDeleted = activityResult.resultCode == Activity.RESULT_OK,
                                        note = message
                                    ) else it
                                }
                                status = message
                            } finally {
                                busy = false
                            }
                        }
                    } else {
                        busy = false
                    }
                }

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
                                Text("轻压 Media Squeeze 2.8.0")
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
                                    Text("先选择媒体类型，再一次勾选多项；最多 100 个。")
                                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                        listOf("仅图片", "仅视频", "图片+视频").forEachIndexed { index, label ->
                                            SegmentedButton(
                                                selected = pickerMode == index,
                                                onClick = { pickerMode = index },
                                                shape = SegmentedButtonDefaults.itemShape(index, 3),
                                                enabled = !busy
                                            ) { Text(label) }
                                        }
                                    }
                                    Button(
                                        onClick = {
                                            val mediaType = when (pickerMode) {
                                                0 -> ActivityResultContracts.PickVisualMedia.ImageOnly
                                                1 -> ActivityResultContracts.PickVisualMedia.VideoOnly
                                                else -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
                                            }
                                            photoPicker.launch(PickVisualMediaRequest(mediaType))
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !busy
                                    ) {
                                        Icon(Icons.Default.Add, null)
                                        Spacer(Modifier.width(8.dp))
                                        val typeLabel = when (pickerMode) {
                                            0 -> "图片"
                                            1 -> "视频"
                                            else -> "图片和视频"
                                        }
                                        Text("从相册批量选择$typeLabel（最多 100 个）")
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            val mimeTypes = when (pickerMode) {
                                                0 -> arrayOf("image/*")
                                                1 -> arrayOf("video/*")
                                                else -> arrayOf("image/*", "video/*")
                                            }
                                            filePicker.launch(mimeTypes)
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !busy
                                    ) {
                                        Text("从文件管理器选择")
                                    }
                                    Text(
                                        "已选择 " + selected.size + " 个（图片 " +
                                            selected.count { it.mime.startsWith("image/") } + " · 视频 " +
                                            selected.count { it.mime.startsWith("video/") } + "）",
                                        color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(
                                        "提示：系统相册多选返回的部分文件是只读链接，可以压缩和保存，但不能删除原件。需要批量替换时，优先从“手机空间大户扫描”或“文件管理器”添加原文件。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.secondary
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
                                    Text("分别扫描：最大 50 个视频 + 最大 50 张图片。两类分开展示，方便查找，可勾选后加入压缩列表。")
                                    Button(
                                        onClick = { requestLargestScan() },
                                        enabled = !busy && !scanningLargest,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(if (scanningLargest) "正在扫描…" else "扫描最大 50 个视频 + 50 张图片")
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
                                Text("扫描结果（分类显示）", style = MaterialTheme.typography.titleLarge)
                            }
                            val largestVideos = largestItems.filter { it.mime.startsWith("video/") }
                            val largestImages = largestItems.filter { it.mime.startsWith("image/") }
                            if (largestVideos.isNotEmpty()) {
                                item {
                                    Text("🎬 最大 50 个视频（按体积排序）", style = MaterialTheme.typography.titleMedium)
                                }
                                items(largestVideos, key = { "largest_video_" + it.uri.toString() }) { media ->
                                    ListItem(
                                        leadingContent = {
                                            Checkbox(
                                                checked = media.uri.toString() in largestChecked,
                                                onCheckedChange = { checked ->
                                                    largestChecked = if (checked) largestChecked + media.uri.toString()
                                                    else largestChecked - media.uri.toString()
                                                },
                                                enabled = !busy
                                            )
                                        },
                                        headlineContent = { Text(media.name, maxLines = 1) },
                                        supportingContent = { Text(MediaCompressor.human(media.bytes) + " · 视频") },
                                        trailingContent = { MediaThumbnail(media, Modifier.size(76.dp)) }
                                    )
                                }
                            }
                            if (largestImages.isNotEmpty()) {
                                item {
                                    Text("🖼️ 最大 50 张图片（按体积排序）", style = MaterialTheme.typography.titleMedium)
                                }
                                items(largestImages, key = { "largest_image_" + it.uri.toString() }) { media ->
                                    ListItem(
                                        leadingContent = {
                                            Checkbox(
                                                checked = media.uri.toString() in largestChecked,
                                                onCheckedChange = { checked ->
                                                    largestChecked = if (checked) largestChecked + media.uri.toString()
                                                    else largestChecked - media.uri.toString()
                                                },
                                                enabled = !busy
                                            )
                                        },
                                        headlineContent = { Text(media.name, maxLines = 1) },
                                        supportingContent = { Text(MediaCompressor.human(media.bytes) + " · 图片") },
                                        trailingContent = { MediaThumbnail(media, Modifier.size(76.dp)) }
                                    )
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
                                                var waitingForAuthorization = false
                                                try {
                                                    val batch = selected.toList()
                                                    val savedVideoResults = mutableListOf<CompressionOutcome>()
                                                    var autoSaveFailed = 0

                                                    batch.forEachIndexed { index, item ->
                                                        processingMedia = item
                                                        status = "正在压缩 " + (index + 1) + "/" + batch.size + "：" + item.name
                                                        var result = compressor.compress(
                                                            item,
                                                            photoQuality,
                                                            imageMaxEdge,
                                                            videoQuality,
                                                            videoMaxShortSide
                                                        )

                                                        // Video exports are large: publish each successful MP4 immediately.
                                                        // saveToGallery() verifies the MediaStore copy and deletes the cache file.
                                                        if (result.error == null && item.mime.startsWith("video/")) {
                                                            status = "视频压缩完成，正在立即保存并清理临时缓存：" + item.name
                                                            try {
                                                                val savedUri = compressor.saveToGallery(result)
                                                                result = result.copy(
                                                                    savedUri = savedUri,
                                                                    tempFile = null,
                                                                    note = "视频压缩成功后已立即保存到系统相册；原件将在本批次结束后统一申请替换。"
                                                                )
                                                                savedVideoResults.add(result)
                                                            } catch (t: Throwable) {
                                                                autoSaveFailed++
                                                                result = result.copy(
                                                                    note = "视频压缩成功，但立即保存失败：" + (t.message ?: "未知错误") +
                                                                        "。压缩临时文件仍保留，可稍后重试保存。"
                                                                )
                                                            }
                                                        }

                                                        results = results + result
                                                    }

                                                    processingMedia = null

                                                    // A single Android system consent request is used for all saved videos.
                                                    // The compressed files are already published and their temp files removed.
                                                    if (savedVideoResults.isNotEmpty() && Build.VERSION.SDK_INT >= 30) {
                                                        val deleteTargets = savedVideoResults.mapNotNull { saved ->
                                                            compressor.mediaStoreUriForDelete(saved.source.uri)?.let { saved to it }
                                                        }
                                                        val deleteIds = deleteTargets.map { it.first.id }.toSet()
                                                        val unsupported = savedVideoResults.filter { it.id !in deleteIds }
                                                        pendingBatchSkippedCount = unsupported.size

                                                        if (unsupported.isNotEmpty()) {
                                                            results = results.map { current ->
                                                                if (unsupported.any { it.id == current.id }) {
                                                                    current.copy(
                                                                        note = "视频压缩版已立即保存并清理缓存；此来源不支持系统批量删除，原视频已保留。可从“手机空间大户扫描”或“文件管理器”重新添加原视频后替换。"
                                                                    )
                                                                } else current
                                                            }
                                                        }

                                                        if (deleteTargets.isNotEmpty()) {
                                                            val deleteUris = deleteTargets.map { it.second }.distinct()
                                                            val deleteRequest = MediaStore.createDeleteRequest(contentResolver, deleteUris)
                                                            pendingBatchSystemDelete = deleteTargets.map { it.first }
                                                            waitingForAuthorization = true
                                                            status = buildString {
                                                                append("本批次视频已逐个压缩并立即保存，临时缓存已清理。")
                                                                append("现在请在系统窗口一次确认删除 ")
                                                                append(deleteUris.size)
                                                                append(" 个原视频。")
                                                                if (unsupported.isNotEmpty()) {
                                                                    append("另有 ")
                                                                    append(unsupported.size)
                                                                    append(" 个来源不支持批量删除，原件将保留。")
                                                                }
                                                                if (autoSaveFailed > 0) {
                                                                    append(autoSaveFailed)
                                                                    append(" 个视频自动保存失败，可稍后重试。")
                                                                }
                                                            }
                                                            try {
                                                                deleteAuthorizationLauncher.launch(
                                                                    IntentSenderRequest.Builder(deleteRequest.intentSender).build()
                                                                )
                                                            } catch (launchError: Throwable) {
                                                                pendingBatchSystemDelete = emptyList()
                                                                pendingBatchSkippedCount = 0
                                                                waitingForAuthorization = false
                                                                throw launchError
                                                            }
                                                        } else {
                                                            pendingBatchSkippedCount = 0
                                                            status = "本批次 " + savedVideoResults.size +
                                                                " 个视频均已立即保存并清理缓存，但系统无法批量删除这些来源的原视频，原件已安全保留。" +
                                                                if (autoSaveFailed > 0) "另有 " + autoSaveFailed + " 个视频自动保存失败。" else ""
                                                            batchReplaceHelpMessage =
                                                                "压缩版已保存并清理临时缓存，但系统相册多选提供的是只读媒体链接，安卓不允许应用直接删除原视频。原视频仍然保留。\n\n下次请通过“手机空间大户扫描”或“文件管理器”添加原视频，再进行压缩和批量替换。"
                                                            showBatchReplaceHelp = true
                                                        }
                                                    } else if (savedVideoResults.isNotEmpty()) {
                                                        var replaced = 0
                                                        savedVideoResults.forEach { saved ->
                                                            val deleted = runCatching {
                                                                compressor.deleteOriginal(saved.source.uri)
                                                            }.getOrDefault(false)
                                                            if (deleted) {
                                                                val name = runCatching {
                                                                    compressor.renameReplacement(saved)
                                                                }.getOrNull()
                                                                results = results.map { current ->
                                                                    if (current.id == saved.id) current.copy(
                                                                        originalDeleted = true,
                                                                        note = if (name != null) {
                                                                            "视频已立即保存、缓存已清理，原文件已删除。"
                                                                        } else {
                                                                            "原视频已删除；压缩版已保存，但自动改名失败。"
                                                                        }
                                                                    ) else current
                                                                }
                                                                replaced++
                                                            } else {
                                                                results = results.map { current ->
                                                                    if (current.id == saved.id) current.copy(
                                                                        note = "视频压缩版已立即保存并清理缓存；系统未允许删除原视频，原件仍保留。"
                                                                    ) else current
                                                                }
                                                            }
                                                        }
                                                        status = "视频已立即保存并清理缓存；成功替换原件 " + replaced +
                                                            "/" + savedVideoResults.size + " 个。"
                                                    } else {
                                                        status = "压缩结束：成功 " +
                                                            results.count { it.error == null } + " 个，失败 " +
                                                            results.count { it.error != null } + " 个。视频结果会在转码成功后立即保存；图片仍可一键批量保存。"
                                                    }

                                                    if (autoSaveFailed > 0 && savedVideoResults.isEmpty()) {
                                                        status += " 视频自动保存失败 " + autoSaveFailed + " 个，请在结果中重试。"
                                                    }
                                                } catch (t: Throwable) {
                                                    status = "批量压缩中断：" + (t.message ?: "未知错误") +
                                                        "。已经保存的压缩文件和原文件均会保留，请检查结果列表。"
                                                } finally {
                                                    processingMedia = null
                                                    if (!waitingForAuthorization) busy = false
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
                        if (processingMedia != null) {
                            item {
                                Card {
                                    Row(
                                        Modifier.fillMaxWidth().padding(12.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        MediaThumbnail(processingMedia!!, Modifier.size(92.dp))
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                                            Text("当前正在压缩", style = MaterialTheme.typography.labelLarge)
                                            Text(processingMedia!!.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                                            Text(
                                                if (processingMedia!!.mime.startsWith("video/")) "视频" else "图片",
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        items(selected, key = { it.uri.toString() }) { item ->
                            ListItem(
                                leadingContent = { MediaThumbnail(item, Modifier.size(72.dp)) },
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
                                        Button(
                                            onClick = {
                                                val batch = results.filter { it.error == null && !it.originalDeleted }
                                                lifecycleScope.launch {
                                                    if (batch.isEmpty()) {
                                                        status = "本批次没有尚未替换原件的成功结果。"
                                                        batchReplaceHelpMessage = status
                                                        showBatchReplaceHelp = true
                                                        return@launch
                                                    }

                                                    busy = true
                                                    var waitingForAuthorization = false
                                                    var saveFailed = 0
                                                    val savedTargets = mutableListOf<CompressionOutcome>()
                                                    try {
                                                        status = "正在准备批量替换，共 " + batch.size + " 个文件…"
                                                        batch.forEachIndexed { index, result ->
                                                            status = "正在准备批量替换 " + (index + 1) + "/" + batch.size + "：" + result.source.name
                                                            try {
                                                                val savedResult = if (result.savedUri != null) {
                                                                    result
                                                                } else {
                                                                    val uri = compressor.saveToGallery(result)
                                                                    result.copy(
                                                                        savedUri = uri,
                                                                        tempFile = null,
                                                                        note = "压缩版已保存，等待批量替换原文件"
                                                                    )
                                                                }
                                                                results = results.map {
                                                                    if (it.id == result.id) savedResult else it
                                                                }
                                                                savedTargets.add(savedResult)
                                                            } catch (t: Throwable) {
                                                                saveFailed++
                                                                val message = "批量替换前保存失败：" + (t.message ?: "未知错误")
                                                                results = results.map {
                                                                    if (it.id == result.id) it.copy(note = message) else it
                                                                }
                                                            }
                                                        }

                                                        if (Build.VERSION.SDK_INT < 30) {
                                                            pendingBatchSkippedCount = 0
                                                            status = "压缩版已保存 " + savedTargets.size + " 个，另有保存失败 " +
                                                                saveFailed + " 个。此安卓版本不支持系统批量删除授权，原件暂时保留。"
                                                            batchReplaceHelpMessage = status + " 请逐项打开结果并使用系统文件管理器处理原件。"
                                                            showBatchReplaceHelp = true
                                                        } else {
                                                            val deleteTargets = savedTargets.mapNotNull { item ->
                                                                compressor.mediaStoreUriForDelete(item.source.uri)?.let { item to it }
                                                            }
                                                            val deleteIds = deleteTargets.map { it.first.id }.toSet()
                                                            val unsupported = savedTargets.filter { it.id !in deleteIds }
                                                            pendingBatchSkippedCount = unsupported.size

                                                            if (unsupported.isNotEmpty()) {
                                                                results = results.map { current ->
                                                                    if (unsupported.any { it.id == current.id }) {
                                                                        current.copy(
                                                                            note = "压缩版已保存；系统相册多选返回的是只读媒体链接，安卓不允许删除原件。原件已保留。请通过“手机空间大户扫描”或“文件管理器”重新添加原文件后批量替换。"
                                                                        )
                                                                    } else current
                                                                }
                                                            }

                                                            if (deleteTargets.isEmpty()) {
                                                                pendingBatchSkippedCount = 0
                                                                status = "压缩版已保存 " + savedTargets.size + " 个，但系统没有提供可批量删除的原文件链接。"
                                                                batchReplaceHelpMessage =
                                                                    "这批文件可以正常压缩和保存，但当前来源是系统相册选择器提供的只读链接，安卓不允许应用直接删除这些原件。\n\n请通过“手机空间大户扫描”添加文件，或点“从文件管理器选择”并从内部存储/DCIM/Camera 等目录选择原文件，再重新压缩并批量替换。原文件没有被删除。"
                                                                showBatchReplaceHelp = true
                                                            } else {
                                                                val uris = deleteTargets.map { it.second }.distinct()
                                                                try {
                                                                    val request = MediaStore.createDeleteRequest(contentResolver, uris)
                                                                    pendingBatchSystemDelete = deleteTargets.map { it.first }
                                                                    waitingForAuthorization = true
                                                                    status = buildString {
                                                                        append("压缩版已准备 ")
                                                                        append(savedTargets.size)
                                                                        append(" 个。现在请确认系统窗口，批量删除 ")
                                                                        append(uris.size)
                                                                        append(" 个原文件。")
                                                                        if (unsupported.isNotEmpty()) {
                                                                            append("另有 ")
                                                                            append(unsupported.size)
                                                                            append(" 个只读来源无法删除，原件将保留。")
                                                                        }
                                                                        if (saveFailed > 0) {
                                                                            append("另有 ")
                                                                            append(saveFailed)
                                                                            append(" 个压缩文件保存失败。")
                                                                        }
                                                                    }
                                                                    deleteAuthorizationLauncher.launch(
                                                                        IntentSenderRequest.Builder(request.intentSender).build()
                                                                    )
                                                                } catch (launchError: Throwable) {
                                                                    pendingBatchSystemDelete = emptyList()
                                                                    pendingBatchSkippedCount = 0
                                                                    waitingForAuthorization = false
                                                                    batchReplaceHelpMessage =
                                                                        "系统没有成功打开批量删除授权窗口：" + (launchError.message ?: "未知错误") +
                                                                            "。压缩版已保存，原文件仍然保留。"
                                                                    showBatchReplaceHelp = true
                                                                    status = batchReplaceHelpMessage
                                                                }
                                                            }
                                                        }
                                                    } catch (t: Throwable) {
                                                        status = "批量替换发生错误：" + (t.message ?: "未知错误") +
                                                            "。已保存的压缩版仍保留，未确认授权的原文件不会删除。"
                                                        batchReplaceHelpMessage = status
                                                        showBatchReplaceHelp = true
                                                    } finally {
                                                        if (!waitingForAuthorization) busy = false
                                                    }
                                                }
                                            },
                                            enabled = results.any { it.error == null } && !busy,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            val remaining = results.count { it.error == null && !it.originalDeleted }
                                            Text(
                                                when {
                                                    busy -> "正在处理批量替换…"
                                                    remaining > 0 -> "批量替换成功文件（" + remaining + "）"
                                                    else -> "本批次原件已全部替换"
                                                }
                                            )
                                        }
                                        Text(status, style = MaterialTheme.typography.bodySmall)

                                        Text(
                                            "批量替换会先保存全部成功结果，再由安卓系统一次确认删除可处理的原件。相册选择器的只读来源可能无法批量删除，软件会保留原件并提示。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.secondary
                                        )
                                    }
                                }
                            }
                            items(results, key = { it.id }) { result ->
                                Card {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            MediaThumbnail(result.source, Modifier.size(88.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(result.source.name, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                                                Text(if (result.source.mime.startsWith("video/")) "视频压缩结果" else "图片压缩结果",
                                                    style = MaterialTheme.typography.bodySmall)
                                            }
                                        }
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
                                                        enabled = !busy && !result.originalDeleted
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

                if (showBatchReplaceHelp) {
                    AlertDialog(
                        onDismissRequest = { showBatchReplaceHelp = false },
                        title = { Text("批量替换说明") },
                        text = { Text(batchReplaceHelpMessage) },
                        confirmButton = {
                            TextButton(onClick = { showBatchReplaceHelp = false }) { Text("知道了") }
                        }
                    )
                }

                if (pendingReplace != null) {
                    val target = pendingReplace!!
                    AlertDialog(
                        onDismissRequest = { pendingReplace = null },
                        title = { Text("确认替换原文件？") },
                        text = {
                            Text(
                                "软件会先把已经验证的压缩版保存到手机相册，再弹出安卓系统授权窗口。你确认后系统才会删除原文件。\n\n" +
                                    "删除原文件后无法通过本软件撤销；如果取消授权，压缩版仍会保留，原文件不会被删除。"
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingReplace = null
                                lifecycleScope.launch {
                                    busy = true
                                    var waitingForAuthorization = false
                                    status = "正在保存压缩版，并申请系统删除原件授权…"
                                    try {
                                        val outputUri = compressor.saveToGallery(target)
                                        val savedTarget = target.copy(
                                            savedUri = outputUri,
                                            tempFile = null,
                                            note = "压缩版已保存，等待系统确认删除原件"
                                        )
                                        results = results.map {
                                            if (it.id == target.id) savedTarget else it
                                        }

                                        val mediaStoreUri = compressor.mediaStoreUriForDelete(target.source.uri)
                                        if (Build.VERSION.SDK_INT >= 30 && mediaStoreUri != null) {
                                            val request = MediaStore.createDeleteRequest(
                                                contentResolver,
                                                listOf(mediaStoreUri)
                                            )
                                            pendingSystemDelete = savedTarget
                                            waitingForAuthorization = true
                                            status = "压缩版已保存，请在安卓系统弹窗中确认删除原文件。"
                                            deleteAuthorizationLauncher.launch(
                                                IntentSenderRequest.Builder(request.intentSender).build()
                                            )
                                        } else {
                                            try {
                                                val deleted = compressor.deleteOriginal(target.source.uri)
                                                if (deleted) {
                                                    val replacementName = compressor.renameReplacement(savedTarget)
                                                    val message = "替换成功：压缩版已保存为 " + replacementName + "，原文件已删除。"
                                                    results = results.map {
                                                        if (it.id == target.id) it.copy(
                                                            originalDeleted = true,
                                                            note = message
                                                        ) else it
                                                    }
                                                    status = message
                                                } else {
                                                    val message = "压缩版已保存，但安卓文件管理器未允许删除原件。原文件仍保留。"
                                                    results = results.map {
                                                        if (it.id == target.id) it.copy(note = message) else it
                                                    }
                                                    status = message
                                                }
                                            } catch (security: android.app.RecoverableSecurityException) {
                                                pendingSystemDelete = savedTarget
                                                waitingForAuthorization = true
                                                status = "压缩版已保存，请在安卓系统弹窗中授权删除原文件。"
                                                deleteAuthorizationLauncher.launch(
                                                    IntentSenderRequest.Builder(
                                                        security.userAction.actionIntent.intentSender
                                                    ).build()
                                                )
                                            }
                                        }
                                    } catch (t: Throwable) {
                                        val message = "替换操作失败：" + (t.message ?: "未知错误")
                                        results = results.map {
                                            if (it.id == target.id) it.copy(note = message) else it
                                        }
                                        status = message
                                    } finally {
                                        if (!waitingForAuthorization) busy = false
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

@Composable
private fun MediaThumbnail(
    media: PickedMedia,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val thumbnail by produceState<Bitmap?>(initialValue = null, key1 = media.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.loadThumbnail(media.uri, Size(256, 256), null)
            }.getOrNull()
        }
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) {
        val bitmap = thumbnail
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = media.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                if (media.mime.startsWith("video/")) Icons.Default.VideoLibrary else Icons.Default.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
