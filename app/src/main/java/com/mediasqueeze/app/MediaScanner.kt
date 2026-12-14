package com.mediasqueeze.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LargestMediaScan(
    val items: List<PickedMedia>,
    val accessDescription: String,
    val imageCount: Int,
    val videoCount: Int
)

object MediaScanner {

    fun permissionsToRequest(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    suspend fun scanLargest(context: Context, limit: Int = 100): LargestMediaScan =
        withContext(Dispatchers.IO) {
            val imageFull = hasPermission(context, Manifest.permission.READ_MEDIA_IMAGES, 33) ||
                (Build.VERSION.SDK_INT < 33 &&
                    hasPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE, 1))
            val videoFull = hasPermission(context, Manifest.permission.READ_MEDIA_VIDEO, 33) ||
                (Build.VERSION.SDK_INT < 33 &&
                    hasPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE, 1))
            val selectedAccess = Build.VERSION.SDK_INT >= 34 &&
                hasPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, 34)

            val canReadImages = imageFull || selectedAccess
            val canReadVideos = videoFull || selectedAccess
            require(canReadImages || canReadVideos) {
                "没有照片或视频读取权限。请在系统弹窗中允许访问媒体。"
            }

            val candidates = mutableListOf<PickedMedia>()
            if (canReadImages) {
                candidates += queryLargest(
                    context,
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Images.Media._ID,
                    limit
                )
            }
            if (canReadVideos) {
                candidates += queryLargest(
                    context,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media._ID,
                    limit
                )
            }

            val sorted = candidates
                .distinctBy { it.uri }
                .sortedByDescending { it.bytes }
                .take(limit)

            val accessDescription = when {
                imageFull && videoFull -> "已获得照片和视频完整读取权限，扫描共享媒体库"
                imageFull -> "当前可完整扫描照片；视频权限未开放"
                videoFull -> "当前可完整扫描视频；照片权限未开放"
                selectedAccess -> "当前为部分媒体访问，只扫描系统授权的照片和视频"
                else -> "当前媒体访问范围受限"
            }

            LargestMediaScan(
                items = sorted,
                accessDescription = accessDescription,
                imageCount = sorted.count { it.mime.startsWith("image/") },
                videoCount = sorted.count { it.mime.startsWith("video/") }
            )
        }

    private fun queryLargest(
        context: Context,
        collection: Uri,
        idColumn: String,
        limit: Int
    ): List<PickedMedia> {
        val projection = arrayOf(
            idColumn,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE
        )
        val items = mutableListOf<PickedMedia>()
        context.contentResolver.query(
            collection,
            projection,
            "\${MediaStore.MediaColumns.SIZE} > 0",
            null,
            "\${MediaStore.MediaColumns.SIZE} DESC"
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(idColumn)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val mimeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)

            while (cursor.moveToNext() && items.size < limit) {
                val id = cursor.getLong(idIndex)
                val name = cursor.getString(nameIndex) ?: "未命名媒体"
                val size = if (cursor.isNull(sizeIndex)) 0L else cursor.getLong(sizeIndex)
                if (size <= 0L) continue
                val uri = ContentUris.withAppendedId(collection, id)
                val mime = if (mimeIndex >= 0 && !cursor.isNull(mimeIndex)) {
                    cursor.getString(mimeIndex)
                } else {
                    context.contentResolver.getType(uri)
                } ?: continue
                items += PickedMedia(uri, name, mime, size)
            }
        }
        return items
    }

    private fun hasPermission(context: Context, permission: String, introducedApi: Int): Boolean {
        if (Build.VERSION.SDK_INT < introducedApi) return false
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}
