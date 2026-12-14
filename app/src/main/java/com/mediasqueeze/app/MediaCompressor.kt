package com.mediasqueeze.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Looper
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

data class CompressionOutcome(
    val id: String,
    val source: PickedMedia,
    val tempFile: File?,
    val outputName: String,
    val outputMime: String,
    val beforeBytes: Long,
    val compressedBytes: Long,
    val savedUri: Uri? = null,
    val error: String? = null,
    val note: String? = null,
    val originalDeleted: Boolean = false
)

data class ReplaceOutcome(
    val outputUri: Uri,
    val message: String,
    val originalDeleted: Boolean
)

class MediaCompressor(private val context: Context) {

    suspend fun compress(
        item: PickedMedia,
        photoQuality: Float,
        imageMaxEdge: Int,
        videoQuality: Float,
        videoMaxShortSide: Int
    ): CompressionOutcome {
        return try {
            if (item.mime.startsWith("image/")) {
                withContext(Dispatchers.IO) { compressImage(item, photoQuality, imageMaxEdge) }
            } else if (item.mime.startsWith("video/")) {
                compressVideo(item, videoQuality, videoMaxShortSide)
            } else {
                failed(item, "暂不支持此媒体格式")
            }
        } catch (t: Throwable) {
            failed(item, readableError(t))
        }
    }

    private fun compressImage(item: PickedMedia, quality: Float, maxEdge: Int): CompressionOutcome {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(item.uri).use { input ->
            requireNotNull(input) { "无法读取原图片" }
            BitmapFactory.decodeStream(input, null, bounds)
        }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片解码失败或格式不受支持" }

        val orientation = runCatching {
            context.contentResolver.openInputStream(item.uri).use { input ->
                if (input == null) ExifInterface.ORIENTATION_NORMAL
                else ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val sample = calculateSample(bounds.outWidth, bounds.outHeight, maxEdge)
        var decoded: Bitmap? = null
        var oriented: Bitmap? = null
        var finalBitmap: Bitmap? = null
        val temp = File(context.cacheDir, "msq_img_" + UUID.randomUUID().toString() + ".tmp")

        return try {
            decoded = context.contentResolver.openInputStream(item.uri).use { input ->
                requireNotNull(input) { "无法重新打开原图片" }
                BitmapFactory.decodeStream(
                    input,
                    null,
                    BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                )
            } ?: error("图片解码失败（可能是系统不支持该图片编码）")

            val rotation = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_TRANSPOSE -> 90f
                ExifInterface.ORIENTATION_ROTATE_180,
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180f
                ExifInterface.ORIENTATION_ROTATE_270,
                ExifInterface.ORIENTATION_TRANSVERSE -> 270f
                else -> 0f
            }
            oriented = if (rotation != 0f) {
                val matrix = Matrix().apply { postRotate(rotation) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                    .also { if (it !== decoded) decoded.recycle() }
            } else decoded

            val scale = minOf(1f, maxEdge.toFloat() / maxOf(oriented.width, oriented.height))
            finalBitmap = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    oriented,
                    (oriented.width * scale).toInt().coerceAtLeast(1),
                    (oriented.height * scale).toInt().coerceAtLeast(1),
                    true
                ).also { if (it !== oriented) oriented.recycle() }
            } else oriented

            val keepAlpha = finalBitmap.hasAlpha()
            val format: Bitmap.CompressFormat
            val mime: String
            val extension: String
            if (keepAlpha) {
                format = if (Build.VERSION.SDK_INT >= 30) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    Bitmap.CompressFormat.WEBP
                }
                mime = "image/webp"
                extension = ".webp"
            } else {
                format = Bitmap.CompressFormat.JPEG
                mime = "image/jpeg"
                extension = ".jpg"
            }

            FileOutputStream(temp).use { output ->
                val encoded = finalBitmap.compress(format, (quality * 100f).toInt().coerceIn(40, 95), output)
                check(encoded) { "图片编码器写入失败" }
                output.fd.sync()
            }
            check(temp.length() > 0L) { "压缩图片文件为空" }

            val verifyOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            temp.inputStream().use { BitmapFactory.decodeStream(it, null, verifyOptions) }
            check(verifyOptions.outWidth > 0 && verifyOptions.outHeight > 0) { "压缩图片验证失败：无法读取输出尺寸" }
            val sampleVerify = BitmapFactory.Options().apply { inSampleSize = 8 }
            val verifiedBitmap = temp.inputStream().use { BitmapFactory.decodeStream(it, null, sampleVerify) }
            check(verifiedBitmap != null) { "压缩图片验证失败：输出无法解码" }
            verifiedBitmap.recycle()

            val base = item.name.substringBeforeLast('.', item.name)
                .replace(Regex("[\\\\/\\\\\\\\]"), "_")
            val outputName = base + "_压缩版_" + System.currentTimeMillis() + extension
            CompressionOutcome(
                id = UUID.randomUUID().toString(),
                source = item,
                tempFile = temp,
                outputName = outputName,
                outputMime = mime,
                beforeBytes = item.bytes,
                compressedBytes = temp.length()
            )
        } catch (t: Throwable) {
            temp.delete()
            throw t
        } finally {
            val bitmapsToRecycle = mutableSetOf<Bitmap>()
            if (decoded != null) bitmapsToRecycle.add(decoded)
            if (oriented != null) bitmapsToRecycle.add(oriented)
            if (finalBitmap != null) bitmapsToRecycle.add(finalBitmap)
            bitmapsToRecycle.forEach { bitmap ->
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun compressVideo(
        item: PickedMedia,
        quality: Float,
        maxShortSide: Int
    ): CompressionOutcome {
        val metadata = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, item.uri)
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull() ?: 0
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                val frameRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                    ?.toFloatOrNull()?.coerceIn(15f, 60f) ?: 30f
                require(width > 0 && height > 0) { "无法读取视频分辨率；文件可能损坏或编码不受支持" }
                require(duration > 0L) { "无法读取视频时长" }
                VideoSourceInfo(width, height, duration, frameRate)
            } finally {
                retriever.release()
            }
        }

        val targetBitrate = calculateVideoBitrate(
            metadata.width,
            metadata.height,
            metadata.frameRate,
            maxShortSide,
            quality
        )
        val tempDirectory = videoTemporaryDirectory()
        val estimatedOutputBytes = estimateVideoOutputBytes(
            targetBitrate,
            metadata.durationMs
        )
        val availableBytes = StatFs(tempDirectory.absolutePath).availableBytes
        val requiredBytes = estimatedOutputBytes * 2L + 128L * 1024L * 1024L
        if (availableBytes < requiredBytes) {
            error(
                "存储空间不足，无法安全处理此视频。当前可用 " + human(availableBytes) +
                    "，预计需要约 " + human(requiredBytes) +
                    "（包含转码临时文件和保存到相册时的空间）。请先清理手机空间后重试。"
            )
        }

        val temp = File(tempDirectory, "msq_vid_" + UUID.randomUUID().toString() + ".mp4")
        if (temp.exists()) temp.delete()

        return try {
            val effectList: List<androidx.media3.common.Effect> =
                if (minOf(metadata.width, metadata.height) > maxShortSide) {
                    if (metadata.width >= metadata.height) {
                        listOf(Presentation.createForHeight(maxShortSide))
                    } else {
                        val targetWidth = maxShortSide.coerceAtLeast(2)
                        val targetHeight = (metadata.height.toDouble() * targetWidth / metadata.width)
                            .toInt().coerceAtLeast(2)
                        listOf(
                            Presentation.createForWidthAndHeight(
                                targetWidth,
                                targetHeight,
                                Presentation.LAYOUT_SCALE_TO_FIT
                            )
                        )
                    }
                } else {
                    emptyList()
                }
            val editedItem = EditedMediaItem.Builder(MediaItem.fromUri(item.uri))
                .setEffects(Effects(emptyList(), effectList))
                .build()

            val encoderFactory = DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(
                    VideoEncoderSettings.Builder()
                        .setBitrate(targetBitrate)
                        .build()
                )
                .build()

            val transformer = Transformer.Builder(context)
                .setLooper(Looper.getMainLooper())
                // Large files and slow device encoders can pause between samples.
                // Use a generous bounded timeout instead of failing on brief muxer stalls.
                .setMaxDelayBetweenMuxerSamplesMs(30_000L)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoderFactory)
                .build()

            // Media3 Transformer is looper-bound. Build and start it on the main looper,
            // not on Dispatchers.IO, otherwise start() can fail with a wrong-thread error.
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    val listener = object : Transformer.Listener {
                        override fun onCompleted(
                            composition: androidx.media3.transformer.Composition,
                            exportResult: ExportResult
                        ) {
                            if (continuation.isActive) continuation.resume(Unit)
                        }

                        override fun onError(
                            composition: androidx.media3.transformer.Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            if (continuation.isActive) {
                                continuation.resumeWith(Result.failure(exportException))
                            }
                        }
                    }
                    transformer.addListener(listener)
                    try {
                        transformer.start(editedItem, temp.absolutePath)
                    } catch (t: Throwable) {
                        continuation.resumeWith(Result.failure(t))
                    }
                    continuation.invokeOnCancellation { transformer.cancel() }
                }
            }

            withContext(Dispatchers.IO) {
                check(temp.exists() && temp.length() > 0L) { "视频转码结束但没有生成输出文件" }
                verifyVideo(temp, metadata.durationMs)
            }

            val base = item.name.substringBeforeLast('.', item.name)
                .replace(Regex("[\\\\/\\\\\\\\]"), "_")
            val outputName = base + "_压缩版_" + System.currentTimeMillis() + ".mp4"
            CompressionOutcome(
                id = UUID.randomUUID().toString(),
                source = item,
                tempFile = temp,
                outputName = outputName,
                outputMime = "video/mp4",
                beforeBytes = item.bytes,
                compressedBytes = temp.length(),
                note = "H.264 目标码率约 " + humanBitrate(targetBitrate) + "；AAC 音频"
            )
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    /**
     * Remove abandoned compression files left by an interrupted/force-stopped previous session.
     * Active files are kept; only old app-owned temporary exports are eligible.
     */
    suspend fun cleanupStaleTemporaryFiles(olderThanHours: Long = 6L): Int =
        withContext(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - olderThanHours.coerceAtLeast(1L) * 60L * 60L * 1000L
            val roots = listOfNotNull(
                context.cacheDir,
                context.externalCacheDir?.let { File(it, "MediaSqueeze") }
            )
            var deletedCount = 0
            roots.forEach { root ->
                val files = root.listFiles() ?: emptyArray()
                files.forEach { file ->
                    val appTemp = file.isFile &&
                        file.name.endsWith(".tmp") &&
                        (file.name.startsWith("msq_vid_") || file.name.startsWith("msq_img_"))
                    if (appTemp && file.lastModified() < cutoff &&
                        runCatching { file.delete() }.getOrDefault(false)
                    ) {
                        deletedCount++
                    }
                }
            }
            deletedCount
        }

    private fun videoTemporaryDirectory(): File {
        val base = context.externalCacheDir ?: context.cacheDir
        val directory = File(base, "MediaSqueeze")
        check(directory.exists() || directory.mkdirs()) {
            "无法创建视频临时目录，请检查手机存储空间或权限"
        }
        check(directory.canWrite()) { "视频临时目录不可写，请检查手机存储空间" }
        return directory
    }

    private fun estimateVideoOutputBytes(targetBitrate: Int, durationMs: Long): Long {
        val totalBitsPerSecond = targetBitrate.toLong() + 192_000L
        val estimated = totalBitsPerSecond.toDouble() * durationMs.toDouble() / 8_000.0 * 1.25
        return estimated.toLong().coerceAtLeast(64L * 1024L * 1024L)
    }

    suspend fun saveToGallery(outcome: CompressionOutcome): Uri = withContext(Dispatchers.IO) {
        if (outcome.savedUri != null) return@withContext outcome.savedUri
        val temp = outcome.tempFile ?: error("压缩临时文件不存在，请重新压缩")
        check(temp.exists() && temp.length() > 0L) { "压缩临时文件已丢失，请重新压缩" }

        if (outcome.outputMime.startsWith("video/")) {
            val availableBytes = StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
            val requiredBytes = temp.length() + 64L * 1024L * 1024L
            check(availableBytes >= requiredBytes) {
                "系统相册所在存储空间不足。当前可用 " + human(availableBytes) +
                    "，至少需要 " + human(requiredBytes) + " 才能保存压缩视频。临时压缩结果仍保留，可清理空间后重试。"
            }
        }

        val collection = if (outcome.outputMime.startsWith("video/")) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val relativePath = if (outcome.outputMime.startsWith("video/")) {
            Environment.DIRECTORY_MOVIES + "/MediaSqueeze"
        } else {
            Environment.DIRECTORY_PICTURES + "/MediaSqueeze"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, outcome.outputName)
            put(MediaStore.MediaColumns.MIME_TYPE, outcome.outputMime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val outputUri = context.contentResolver.insert(collection, values)
            ?: error("系统相册拒绝创建文件，请检查手机剩余空间")
        try {
            context.contentResolver.openOutputStream(outputUri, "w").use { stream ->
                requireNotNull(stream) { "无法写入系统相册" }
                temp.inputStream().use { input -> input.copyTo(stream) }
                stream.flush()
            }
            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            val updated = context.contentResolver.update(outputUri, published, null, null)
            check(updated > 0) { "压缩文件写入了相册，但发布状态更新失败" }
            verifyPublishedFile(outputUri, outcome.outputMime)
            temp.delete()
            outputUri
        } catch (t: Throwable) {
            runCatching { context.contentResolver.delete(outputUri, null, null) }
            throw t
        }
    }

    fun mediaStoreUriForDelete(uri: Uri): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null

        val mediaUri = when {
            uri.authority == MediaStore.AUTHORITY -> uri
            DocumentsContract.isDocumentUri(context, uri) -> runCatching {
                MediaStore.getMediaUri(context, uri)
            }.getOrNull()
            else -> null
        }

        return mediaUri?.takeIf { candidate ->
            candidate.authority == MediaStore.AUTHORITY &&
                candidate.pathSegments.none { it.equals("picker", ignoreCase = true) } &&
                candidate.lastPathSegment?.toLongOrNull() != null
        }
    }

    suspend fun deleteOriginal(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        if (DocumentsContract.isDocumentUri(context, uri)) {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } else {
            context.contentResolver.delete(uri, null, null) > 0
        }
    }

    suspend fun renameReplacement(outcome: CompressionOutcome): String = withContext(Dispatchers.IO) {
        val outputUri = outcome.savedUri ?: error("压缩版尚未保存到系统相册")
        val extension = when (outcome.outputMime) {
            "image/jpeg" -> ".jpg"
            "image/webp" -> ".webp"
            "video/mp4" -> ".mp4"
            else -> ""
        }
        val originalBase = outcome.source.name.substringBeforeLast('.', outcome.source.name)
            .replace(Regex("[\\\\/\\\\\\\\]"), "_")
        val replacementName = originalBase + extension
        val updated = context.contentResolver.update(
            outputUri,
            ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, replacementName) },
            null,
            null
        )
        check(updated > 0) { "压缩版已保存，但无法按原文件名更新相册文件名称" }
        replacementName
    }

    suspend fun replaceOriginal(outcome: CompressionOutcome): ReplaceOutcome {
        val outputUri = saveToGallery(outcome)
        return withContext(Dispatchers.IO) {
            val deleted = try {
                if (DocumentsContract.isDocumentUri(context, outcome.source.uri)) {
                    DocumentsContract.deleteDocument(context.contentResolver, outcome.source.uri)
                } else {
                    context.contentResolver.delete(outcome.source.uri, null, null) > 0
                }
            } catch (t: Throwable) {
                false
            }

            if (!deleted) {
                return@withContext ReplaceOutcome(
                    outputUri,
                    "压缩版已安全保存到相册，但安卓系统未允许删除原件。原文件仍保留，没有丢失数据。",
                    false
                )
            }

            val extension = when (outcome.outputMime) {
                "image/jpeg" -> ".jpg"
                "image/webp" -> ".webp"
                "video/mp4" -> ".mp4"
                else -> ""
            }
            val originalBase = outcome.source.name.substringBeforeLast('.', outcome.source.name)
                .replace(Regex("[\\\\/\\\\\\\\]"), "_")
            val replacementName = originalBase + extension
            runCatching {
                context.contentResolver.update(
                    outputUri,
                    ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, replacementName) },
                    null,
                    null
                )
            }
            ReplaceOutcome(
                outputUri,
                "替换完成：压缩版已保存在 MediaSqueeze 相册目录，原文件已删除。新文件名：" + replacementName,
                true
            )
        }
    }

    private fun verifyVideo(file: File, sourceDurationMs: Long) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            check(duration > 0L) { "视频完整性验证失败：无法读取时长" }
            val tolerance = (sourceDurationMs * 0.05f).toLong().coerceAtLeast(1500L)
            check(kotlin.math.abs(duration - sourceDurationMs) <= tolerance) {
                "视频时长校验不通过（原始 " + durationText(sourceDurationMs) +
                    "，输出 " + durationText(duration) + "）"
            }
        } finally {
            retriever.release()
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var hasVideo = false
            for (index in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) hasVideo = true
            }
            check(hasVideo) { "视频完整性验证失败：输出文件没有视频轨道" }
        } finally {
            extractor.release()
        }
    }

    private fun verifyPublishedFile(uri: Uri, mime: String) {
        if (mime.startsWith("image/")) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "已保存文件无法重新读取" }
                BitmapFactory.decodeStream(input, null, options)
            }
            check(options.outWidth > 0 && options.outHeight > 0) { "相册中的图片验证失败" }
            val decoded = context.contentResolver.openInputStream(uri).use { input ->
                BitmapFactory.decodeStream(input, null, BitmapFactory.Options().apply { inSampleSize = 8 })
            }
            check(decoded != null) { "相册中的图片无法解码" }
            decoded.recycle()
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                check(duration > 0L) { "相册中的视频无法读取时长" }
            } finally {
                retriever.release()
            }
        }
    }

    private data class VideoSourceInfo(
        val width: Int,
        val height: Int,
        val durationMs: Long,
        val frameRate: Float
    )

    companion object {
        fun describe(context: Context, uri: Uri): PickedMedia? {
            var name = "未命名媒体"
            var size = 0L
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    name = cursor.getString(0) ?: name
                    size = if (cursor.isNull(1)) 0L else cursor.getLong(1)
                }
            }
            val mime = context.contentResolver.getType(uri) ?: return null
            return PickedMedia(uri, name, mime, size)
        }

        fun human(bytes: Long): String {
            if (bytes <= 0L) return "未知"
            val mb = bytes / 1024.0 / 1024.0
            return if (mb >= 1024) String.format(Locale.CHINA, "%.2f GB", mb / 1024)
            else String.format(Locale.CHINA, "%.1f MB", mb)
        }

        private fun calculateSample(width: Int, height: Int, maxEdge: Int): Int {
            var sample = 1
            while (maxOf(width / (sample * 2), height / (sample * 2)) > maxEdge) {
                sample *= 2
            }
            return sample
        }

        private fun calculateVideoBitrate(
            sourceWidth: Int,
            sourceHeight: Int,
            frameRate: Float,
            maxShortSide: Int,
            quality: Float
        ): Int {
            val shortSide = minOf(sourceWidth, sourceHeight)
            val scale = minOf(1.0, maxShortSide.toDouble() / shortSide.toDouble())
            val targetPixels = sourceWidth.toDouble() * sourceHeight.toDouble() * scale * scale
            val normalized = ((quality - 0.4f) / 0.55f).coerceIn(0f, 1f)
            val bitsPerPixel = 0.045 + normalized.toDouble() * 0.055
            val bitrate = targetPixels * frameRate.coerceIn(15f, 60f).toDouble() * bitsPerPixel
            return bitrate.toLong().coerceIn(450_000L, 24_000_000L).toInt()
        }

        private fun humanBitrate(value: Int): String =
            String.format(Locale.CHINA, "%.1f Mbps", value / 1_000_000f)

        private fun durationText(ms: Long): String =
            String.format(Locale.CHINA, "%.1f 秒", ms / 1000f)

        private fun failed(item: PickedMedia, message: String) = CompressionOutcome(
            id = UUID.randomUUID().toString(),
            source = item,
            tempFile = null,
            outputName = "",
            outputMime = item.mime,
            beforeBytes = item.bytes,
            compressedBytes = 0L,
            error = message
        )

        private fun readableError(t: Throwable): String {
            var cursor: Throwable? = t
            while (cursor != null) {
                if (cursor is ExportException) {
                    val detail = cursor.cause?.message?.take(100)
                    val codec = cursor.codecInfo?.let { info ->
                        listOfNotNull(info.name, info.configurationFormat).joinToString(" / ")
                    }
                    val codeHint = when (cursor.errorCode) {
                        ExportException.ERROR_CODE_MUXING_FAILED ->
                            "MP4封装写入失败（7001）。可能是剩余存储空间不足、设备封装器兼容性或源视频音视频轨道异常。"
                        ExportException.ERROR_CODE_MUXING_TIMEOUT ->
                            "MP4封装等待音视频样本超时（7002）。设备编码器处理过慢或转码管线暂时卡住。"
                        ExportException.ERROR_CODE_MUXING_APPEND ->
                            "音视频轨道格式不匹配（7003），源视频的轨道组合可能不受当前设备支持。"
                        ExportException.ERROR_CODE_IO_UNSPECIFIED ->
                            "视频文件读写失败（2000），请检查存储空间和原视频是否可正常读取。"
                        ExportException.ERROR_CODE_IO_NO_PERMISSION ->
                            "读取或写入文件时权限不足（2006），请重新选择文件并检查媒体访问权限。"
                        ExportException.ERROR_CODE_ENCODER_INIT_FAILED ->
                            "设备视频编码器初始化失败（4001），请降低分辨率或稍后重试。"
                        ExportException.ERROR_CODE_ENCODING_FAILED ->
                            "设备视频编码失败（4002），可能超出当前硬件编码器的处理能力。"
                        ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
                            "源视频编码格式不受设备解码器支持（3003）。"
                        ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED ->
                            "视频画面处理失败（5001），可能是超高分辨率或特殊画面格式导致。"
                        else -> "视频转码失败（Media3代码 " + cursor.errorCode + "）。"
                    }
                    return buildString {
                        append(codeHint)
                        if (!codec.isNullOrBlank()) append(" 编解码器：").append(codec.take(140)).append("。")
                        if (!detail.isNullOrBlank()) append(" 底层信息：").append(detail)
                    }.take(500)
                }
                cursor = cursor.cause
            }

            val raw = t.message ?: t.cause?.message ?: t.javaClass.simpleName
            return raw
                .replace("java.lang.IllegalStateException:", "")
                .replace("androidx.media3.transformer.ExportException:", "")
                .take(350)
        }
    }
}
