package com.mediasqueeze.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.coroutines.resume

class MediaCompressor(private val context: Context) {

    suspend fun compress(item: PickedMedia, quality: Float, maxEdge: Int): String =
        withContext(Dispatchers.IO) {
            try {
                if (item.mime.startsWith("image/")) compressImage(item, quality, maxEdge)
                else if (item.mime.startsWith("video/")) compressVideo(item)
                else "跳过：${item.name}（不支持的媒体类型）"
            } catch (t: Throwable) {
                "失败：${item.name}（${t.message ?: "未知错误"}）"
            }
        }

    private fun compressImage(item: PickedMedia, quality: Float, maxEdge: Int): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(item.uri).use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法读取图片" }

        val sample = calculateSample(bounds.outWidth, bounds.outHeight, maxEdge)
        val bitmap = context.contentResolver.openInputStream(item.uri).use { input ->
            BitmapFactory.decodeStream(
                input, null,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            )
        } ?: error("图片解码失败")

        val scaled = if (bitmap.width > maxEdge || bitmap.height > maxEdge) {
            val ratio = minOf(maxEdge.toFloat() / bitmap.width, maxEdge.toFloat() / bitmap.height)
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true
            ).also { if (it !== bitmap) bitmap.recycle() }
        } else bitmap

        val outDir = File(context.getExternalFilesDir(null), "压缩结果").apply { mkdirs() }
        val base = item.name.substringBeforeLast('.', item.name)
        val output = File(outDir, "${base}_compressed.jpg")
        FileOutputStream(output).use { stream ->
            check(scaled.compress(Bitmap.CompressFormat.JPEG, (quality * 100).toInt(), stream)) {
                "图片编码失败"
            }
            stream.fd.sync()
        }
        scaled.recycle()

        val verify = BitmapFactory.decodeFile(output.absolutePath)
        check(verify != null && verify.width > 0 && verify.height > 0) { "压缩结果验证失败" }
        verify.recycle()
        return "图片完成：${item.name} → ${output.name}；原始 ${human(item.bytes)}，结果 ${human(output.length())}"
    }

    private suspend fun compressVideo(item: PickedMedia): String {
        val outDir = File(context.getExternalFilesDir(null), "压缩结果").apply { mkdirs() }
        val base = item.name.substringBeforeLast('.', item.name)
        val output = File(outDir, "${base}_compressed.mp4")
        if (output.exists()) output.delete()

        val transformer = Transformer.Builder(context)
            .setVideoMimeType("video/avc")
            .setAudioMimeType("audio/mp4a-latm")
            .build()

        suspendCancellableCoroutine<Unit> { continuation ->
            transformer.addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (continuation.isActive) continuation.resume(Unit)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    if (continuation.isActive) continuation.resumeWith(Result.failure(exportException))
                }
            })
            transformer.start(MediaItem.fromUri(item.uri), output.absolutePath)
            continuation.invokeOnCancellation { transformer.cancel() }
        }

        check(output.exists() && output.length() > 0) { "视频输出为空" }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(output.absolutePath)
            check((retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L) > 0L) { "视频时长验证失败" }
        } finally {
            retriever.release()
        }
        return "视频完成：${item.name}；原始 ${human(item.bytes)}，结果 ${human(output.length())}"
    }

    companion object {
        fun describe(context: Context, uri: Uri): PickedMedia? {
            var name = "未命名媒体"
            var size = 0L
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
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
            val mb = bytes / 1024.0 / 1024.0
            return if (mb >= 1024) String.format(Locale.CHINA, "%.2f GB", mb / 1024)
            else String.format(Locale.CHINA, "%.1f MB", mb)
        }

        private fun calculateSample(width: Int, height: Int, maxEdge: Int): Int {
            var sample = 1
            while (maxOf(width / (sample * 2), height / (sample * 2)) >= maxEdge) sample *= 2
            return sample
        }
    }
}
