package io.saipocket.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Size
import io.saipocket.core.isImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

private object FileLimit {
    fun read(input: InputStream, limit: Long): ByteArray = input.use {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = it.read(buffer)
            if (n < 0) break
            if (out.size() + n > limit) throw IOException("it is larger than ${limit / 1_000_000} MB")
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }
}

/** Copies what the user picked into the workspace, where the agent's tools can reach it. Blocking. */
object Attachments {
    private const val MAX_FILE_BYTES = 50_000_000L
    private const val MAX_SIDE = 1280 // a larger picture only wastes the model's context

    /** Throws IOException with a reason the user can read. */
    fun import(context: Context, uri: Uri, folder: File): File {
        val type = context.contentResolver.getType(uri).orEmpty()
        val name = displayName(context, uri)
        // some apps hand over a photo without telling its type
        if ((type.startsWith("image/") && "svg" !in type) || isImage(name)) return importPicture(context, uri, folder, name)
        val target = free(folder, name)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("$name cannot be opened")
            input.use { from ->
                target.outputStream().use { to ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = from.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_FILE_BYTES) throw IOException("$name is larger than ${MAX_FILE_BYTES / 1_000_000} MB")
                        to.write(buffer, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            target.delete()
            throw if (e is IOException) e else IOException("$name cannot be opened")
        }
        return target
    }

    /** Re-encoded on purpose: the copy is small, upright, and has no GPS position in it. */
    private fun importPicture(context: Context, uri: Uri, folder: File, name: String): File {
        val bitmap = try {
            // read whole first: not every gallery gives a real file to decode from
            val source = FileLimit.read(context.contentResolver.openInputStream(uri) ?: throw IOException("no data"), MAX_FILE_BYTES)
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(source))) { decoder, info, _ -> decoder.fit(info.size, MAX_SIDE) }
        } catch (e: Exception) {
            throw IOException("$name cannot be opened as a picture (${e.message})")
        }
        val target = free(folder, name.substringBeforeLast('.') + ".jpg")
        try {
            target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        } catch (e: IOException) {
            target.delete()
            throw e
        } finally {
            bitmap.recycle()
        }
        return target
    }

    private fun ImageDecoder.fit(size: Size, side: Int) {
        allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(size.width, size.height)
        if (longest > side) setTargetSize(maxOf(1, size.width * side / longest), maxOf(1, size.height * side / longest))
    }

    fun thumbnail(path: String, side: Int): Bitmap? = runCatching {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(File(path).readBytes()))) { decoder, info, _ -> decoder.fit(info.size, side) }
    }.getOrNull()

    /** The picture as the API takes it; null when the file is gone. */
    fun dataUrl(path: String): String? {
        val bitmap = thumbnail(path, MAX_SIDE) ?: return null
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        bitmap.recycle()
        return "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /** False for binary files: archives, programs, old Office formats. */
    fun isText(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(8192)
            val n = input.read(head)
            (0 until maxOf(n, 0)).none { head[it] == 0.toByte() }
        }
    }.getOrDefault(false)

    private fun displayName(context: Context, uri: Uri): String {
        val raw = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment ?: "file"
        return safeName(raw)
    }

    /** The name comes from another app: nothing in it may lead out of the folder. */
    fun safeName(raw: String): String =
        raw.substringAfterLast('/').replace(Regex("[^\\p{L}\\p{N}._ ()-]"), "_").trim().trimStart('.').takeLast(80).ifEmpty { "file" }

    private fun free(folder: File, name: String): File {
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The folder for attachments cannot be created")
        val stem = name.substringBeforeLast('.')
        val end = if ('.' in name) "." + name.substringAfterLast('.') else ""
        return generateSequence(1) { it + 1 }.map { File(folder, if (it == 1) name else "$stem-$it$end") }.first { it.createNewFile() }
    }
}
