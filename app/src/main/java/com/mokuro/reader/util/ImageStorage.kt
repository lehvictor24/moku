package com.mokuro.reader.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

object ImageStorage {

    private fun volumeDir(context: Context, volumeId: String): File =
        File(context.filesDir, "images/$volumeId").also { it.mkdirs() }

    /** Copy an image from a content URI into app-private storage. Returns absolute path or null. */
    fun saveImage(context: Context, volumeId: String, pageIndex: Int, uri: Uri): String? {
        return try {
            val file = File(volumeDir(context, volumeId), "page_%04d.jpg".format(pageIndex))
            context.contentResolver.openInputStream(uri)?.use { input ->
                // Decode, scale down to max 1440px longest side, re-encode as JPEG 85%
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                val bytes = input.readBytes()
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                val maxSide = 1440
                val inSample = maxOf(1,
                    maxOf(opts.outWidth, opts.outHeight) / maxSide)
                val decOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)
                    ?: return null
                FileOutputStream(file).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
                bmp.recycle()
            }
            file.absolutePath
        } catch (_: Exception) { null }
    }

    /** Load a thumbnail (small) from a stored path. */
    fun loadThumbnail(path: String, targetWidth: Int = 200): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            val sample = maxOf(1, opts.outWidth / targetWidth)
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Exception) { null }
    }

    /** Load a full-size bitmap. */
    fun loadBitmap(path: String): Bitmap? =
        try { BitmapFactory.decodeFile(path) } catch (_: Exception) { null }

    /** Delete all images for a volume. */
    fun deleteVolume(context: Context, volumeId: String) {
        volumeDir(context, volumeId).deleteRecursively()
    }

    /** Decode and save raw image bytes (e.g. from a zip entry) into app-private storage. */
    fun saveImageBytes(context: Context, volumeId: String, pageIndex: Int, bytes: ByteArray): String? {
        return try {
            val file = File(volumeDir(context, volumeId), "page_%04d.jpg".format(pageIndex))
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            val inSample = maxOf(1, maxOf(opts.outWidth, opts.outHeight) / 1440)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = inSample }) ?: return null
            FileOutputStream(file).use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 85, out) }
            bmp.recycle()
            file.absolutePath
        } catch (_: Exception) { null }
    }

    /** Save a thumbnail as JPEG. Used for bookmarks. */
    fun saveThumbnail(context: Context, volumeId: String, page: Int, bmp: Bitmap): String? {
        return try {
            val dir = File(context.filesDir, "thumbs/$volumeId").also { it.mkdirs() }
            val file = File(dir, "bm_$page.jpg")
            FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 70, it) }
            file.absolutePath
        } catch (_: Exception) { null }
    }
}
