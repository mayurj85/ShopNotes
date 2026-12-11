package com.example.shopnotes

import android.Manifest
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.location.Location
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A shop photo. file is set when the app holds its own copy; otherwise uri points into the camera folder. */
data class Photo(val uri: Uri, val ts: Long, val name: String, val file: File? = null)

// Timestamp Camera saves to DCIM/Camera as TimePhoto_20261122_165345.jpg.
private const val PHOTO_PREFIX = "TimePhoto_"
// Photos taken this long before the first note or after the last note still count as part of the shop.
private const val PHOTO_MARGIN = 10 * 60_000L
// Saved copies are shrunk so the longest side is at most this many pixels; the stamped time stays readable.
private const val SAVED_MAX_SIDE = 1600
private const val SAVED_QUALITY = 85

/** Permissions to ask for. On Android 14+ the user may grant only selected photos, which also works. */
fun photoPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

fun hasPhotoAccess(c: Context): Boolean =
    photoPermissions().any { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

/** The time in the filename is when the photo was taken, so it is preferred over the media database's dates. */
private fun timeFromName(name: String): Long? = runCatching {
    SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(name.removePrefix(PHOTO_PREFIX).take(15))?.time
}.getOrNull()

/** The app's own copies of photos, in private storage: files/photos/<shop id>/<original name>. */
object PhotoStore {
    // Copying outlives the screen: the app locks when it goes to the background, and a half-done copy should still finish.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun root(c: Context) = File(c.filesDir, "photos")
    fun dir(c: Context, shopId: Long) = File(root(c), shopId.toString())

    fun saved(c: Context, shopId: Long): List<Photo> =
        dir(c, shopId).listFiles { f -> f.isFile && f.name.endsWith(".jpg") }.orEmpty().map { f ->
            Photo(FileProvider.getUriForFile(c, "${c.packageName}.files", f), timeFromName(f.name) ?: f.lastModified(), f.name, f)
        }

    fun count(c: Context): Int = root(c).walk().count { it.isFile && it.name.endsWith(".jpg") }

    fun deleteShop(c: Context, shopId: Long) { dir(c, shopId).deleteRecursively() }

    // Names (without .jpg) of photos removed from the shop, one per line. Kept in the shop's folder so it goes
    // away with the shop. Without it, a removed photo still in the camera folder would come back on the next refresh.
    private fun removedFile(c: Context, shopId: Long) = File(dir(c, shopId), "removed.txt")

    fun removed(c: Context, shopId: Long): Set<String> =
        removedFile(c, shopId).takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }?.toSet().orEmpty()

    /** Takes a photo out of the shop: deletes the app's copy and hides the camera original. The original is not touched. */
    fun remove(c: Context, shopId: Long, p: Photo) {
        dir(c, shopId).mkdirs()
        removedFile(c, shopId).appendText(p.name.substringBeforeLast('.') + "\n")
        p.file?.let { f -> f.delete(); Db(c).deletePhoto(f.path) }
    }

    /** Shrinks one camera photo into the shop's folder. */
    private fun copy(c: Context, p: Photo, dest: File) =
        shrink(ImageDecoder.createSource(c.contentResolver, p.uri), dest)

    /** Writes a shrunk copy of src to dest. Written to a temp file first, so a copy is never half-saved. */
    private fun shrink(src: ImageDecoder.Source, dest: File) {
        val bmp = ImageDecoder.decodeBitmap(src) { d, info, _ ->
            val w = info.size.width; val h = info.size.height
            val scale = minOf(1f, SAVED_MAX_SIDE.toFloat() / maxOf(w, h))
            d.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, SAVED_QUALITY, it) }
        bmp.recycle()
        if (!tmp.renameTo(dest)) { tmp.delete(); error("could not save ${dest.name}") }
    }

    /**
     * Saves a Mark photo, named like Timestamp Camera's (TimePhoto_yyyyMMdd_HHmmss.jpg) so both
     * cameras' photos merge into the same shop timeline.
     *  1. Looks up the street address, stamps date/time, coordinates and address in the top-right
     *     corner, and writes the same details into the file's EXIF data (see Stamp.kt).
     *  2. Saves it full size into DCIM/Camera, next to Timestamp Camera's photos (the backup).
     *  3. Saves a shrunk copy into the shop's private folder, like every other saved photo.
     * Because both copies share a name, the shop screen shows the photo once, not twice.
     * Success is silent (the capture buzz already told you); only problems show a message.
     */
    fun saveSnap(c: Context, shopId: Long, ts: Long, shot: File, loc: Location?) {
        val app = c.applicationContext
        scope.launch {
            val dir = dir(app, shopId).apply { mkdirs() }
            val base = PHOTO_PREFIX + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ts))
            // Two photos in the same second: the second becomes ..._1.jpg. The time is still read from the name.
            var name = "$base.jpg"
            var n = 1
            while (File(dir, name).exists()) name = "${base}_${n++}.jpg"
            val dest = File(dir, name)

            val address = loc?.let { lookUpAddress(app, it) }
            // If stamping fails, carry on with the unstamped photo rather than lose it.
            val stamped = File(shot.parentFile, "stamped_" + shot.name)
            val src = if (runCatching { stamp(shot, stamped, ts, loc, address) }.isSuccess) stamped else shot

            val gallery = runCatching { toGallery(app, src, name, ts) }.getOrNull()
            // If shrinking fails, keep the full-size photo instead of losing it.
            val kept = runCatching { shrink(ImageDecoder.createSource(src), dest) }.isSuccess || src.renameTo(dest)
            if (kept) {
                shot.delete(); stamped.delete()
                Db(app).addPhoto(shopId, ts, loc?.latitude, loc?.longitude, address, dest.path, gallery?.toString())
            }
            val problem = when {
                kept && gallery != null -> null
                kept -> "Saved in app only"
                gallery != null -> "Saved to Gallery only"
                else -> "Photo not saved"
            }
            if (problem != null) withContext(Dispatchers.Main) { Toast.makeText(app, problem, Toast.LENGTH_SHORT).show() }
        }
    }

    /** Copies a file into the phone's DCIM/Camera folder. IS_PENDING hides it until the copy is complete. */
    private fun toGallery(c: Context, src: File, name: String, ts: Long): Uri {
        val r = c.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            put(MediaStore.Images.Media.DATE_TAKEN, ts)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = r.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: error("Gallery refused the photo")
        try {
            r.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
            r.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            r.delete(uri, null, null)
            throw e
        }
        return uri
    }

    /** Copies the shop's camera photos that are not saved yet, then tells the user when it is safe to delete them. */
    fun saveShop(c: Context, shopId: Long, notes: List<Note>, onDone: () -> Unit) {
        val app = c.applicationContext
        scope.launch {
            val dir = dir(app, shopId).apply { mkdirs() }
            val gone = removed(app, shopId)
            val todo = cameraPhotos(app, notes).filter {
                !File(dir, savedName(it)).exists() && it.name.substringBeforeLast('.') !in gone
            }
            var failed = 0
            todo.forEach { p -> runCatching { copy(app, p, File(dir, savedName(p))) }.onFailure { failed++ } }
            withContext(Dispatchers.Main) {
                val msg = when {
                    todo.isEmpty() -> null
                    failed == 0 -> "Saved ${todo.size} photos in the app. Safe to delete them from the camera."
                    else -> "Saved ${todo.size - failed} of ${todo.size} photos. Keep the originals for now."
                }
                msg?.let { Toast.makeText(app, it, Toast.LENGTH_LONG).show() }
                onDone()
            }
        }
    }

    private fun savedName(p: Photo) = p.name.substringBeforeLast('.') + ".jpg"
}

/** Timestamp Camera photos in the camera folder taken during the shop, judged from its first and last notes. */
private fun cameraPhotos(c: Context, notes: List<Note>): List<Photo> {
    if (notes.isEmpty() || !hasPhotoAccess(c)) return emptyList()
    val from = notes.minOf { it.ts } - PHOTO_MARGIN
    val to = notes.maxOf { it.ts } + PHOTO_MARGIN
    val out = mutableListOf<Photo>()
    val cols = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.DATE_ADDED)
    c.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cols,
        "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?", arrayOf("$PHOTO_PREFIX%"), null
    )?.use {
        while (it.moveToNext()) {
            val name = it.getString(1) ?: continue
            val ts = timeFromName(name)
                ?: it.getLong(2).takeIf { t -> t > 0 }
                ?: (it.getLong(3) * 1000)
            if (ts in from..to) {
                out += Photo(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, it.getLong(0)), ts, name)
            }
        }
    }
    return out
}

/** Saved copies, plus any camera photos from the shop that have not been saved yet. */
fun shopPhotos(c: Context, shopId: Long, notes: List<Note>): List<Photo> {
    val gone = PhotoStore.removed(c, shopId)
    val saved = PhotoStore.saved(c, shopId).filter { it.name.substringBeforeLast('.') !in gone }
    val savedNames = saved.map { it.name.substringBeforeLast('.') }.toSet()
    val camera = cameraPhotos(c, notes).filter { it.name.substringBeforeLast('.').let { n -> n !in savedNames && n !in gone } }
    return (saved + camera).sortedBy { it.ts }
}

fun viewPhoto(c: Context, p: Photo) {
    c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(p.uri, "image/*")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
}

/** Opens the share sheet with the text and, if there are any, the photos attached. */
fun share(c: Context, title: String, text: String, photos: List<Photo>) {
    val send = if (photos.isEmpty()) {
        Intent(Intent.ACTION_SEND).setType("text/plain")
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*").apply {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(photos.map { it.uri }))
            clipData = ClipData.newRawUri(null, photos[0].uri).also { cd ->
                photos.drop(1).forEach { cd.addItem(ClipData.Item(it.uri)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    send.putExtra(Intent.EXTRA_TEXT, text)
    c.startActivity(Intent.createChooser(send, title))
}

@Composable
fun Thumb(p: Photo, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val bmp by produceState<ImageBitmap?>(null, p.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (p.file != null) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(p.file)) { d, info, _ ->
                        val s = 320f / maxOf(info.size.width, info.size.height)
                        if (s < 1f) d.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
                    }
                } else {
                    ctx.contentResolver.loadThumbnail(p.uri, Size(320, 320), null)
                }.asImageBitmap()
            }.getOrNull()
        }
    }
    val m = modifier.size(88.dp)
    bmp?.let { Image(it, contentDescription = p.name, modifier = m, contentScale = ContentScale.Crop) }
        ?: Box(m.background(MaterialTheme.colorScheme.surfaceVariant))
}
