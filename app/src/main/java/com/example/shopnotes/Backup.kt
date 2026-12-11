package com.example.shopnotes

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/*
 * An export is a .zip holding shopnotes.json (every shop with its notes, plus the quick buttons, timing rules
 * and widget label) and the app's saved photos under photos/<shop id>/, with each shop's removed.txt list of
 * deleted photos. Photos still only in the camera folder
 * are not included. Restore also accepts a plain .json from before photos were saved in the app.
 */
object Backup {
    private const val FORMAT = 1
    private const val DATA = "shopnotes.json"
    private val PHOTO_ENTRY = Regex("""^photos/(\d+)/([A-Za-z0-9_.\-]+\.jpg)$""")
    // Each shop's list of photos deleted from it (see PhotoStore.remove), so they stay hidden after a restore.
    private val REMOVED_ENTRY = Regex("""^photos/(\d+)/(removed\.txt)$""")
    // Exports can take a few seconds with many photos, and should finish even if the app locks meanwhile.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    class Contents(
        val json: JSONObject, val created: Long, val shops: Int, val notes: Int,
        val photos: Int, val uri: Uri, val zip: Boolean
    )

    private fun keepPref(key: String) =
        key.startsWith("presets_") || key.startsWith("timings_") || key == "presets" || key == "label"

    fun build(c: Context, db: Db): String {
        val shops = JSONArray()
        db.shops().forEach { s ->
            val notes = JSONArray()
            db.notes(s.id).forEach { n -> notes.put(JSONObject().put("ts", n.ts).put("text", n.text)) }
            shops.put(JSONObject().put("id", s.id).put("name", s.name).put("category", s.category.name)
                .put("done", s.done).put("notes", notes))
        }
        val prefs = JSONObject()
        Prefs.all(c).forEach { (k, v) -> if (keepPref(k) && v is String) prefs.put(k, v) }
        return JSONObject().put("app", "ShopNotes").put("format", FORMAT)
            .put("created", System.currentTimeMillis()).put("shops", shops).put("prefs", prefs).toString(2)
    }

    /** Writes the zip and returns how many photos went into it. */
    private fun writeZip(c: Context, db: Db, out: OutputStream): Int {
        var photos = 0
        ZipOutputStream(out.buffered()).use { z ->
            z.setLevel(1) // photos are already compressed; a light level keeps exporting quick
            z.putNextEntry(ZipEntry(DATA))
            z.write(build(c, db).toByteArray(Charsets.UTF_8))
            z.closeEntry()
            PhotoStore.root(c).listFiles().orEmpty().filter { it.isDirectory }.forEach { shopDir ->
                shopDir.listFiles().orEmpty().forEach { f ->
                    val name = "photos/${shopDir.name}/${f.name}"
                    val isPhoto = PHOTO_ENTRY.matches(name)
                    if (f.isFile && (isPhoto || REMOVED_ENTRY.matches(name))) {
                        z.putNextEntry(ZipEntry(name))
                        f.inputStream().use { it.copyTo(z) }
                        z.closeEntry()
                        if (isPhoto) photos++
                    }
                }
            }
        }
        return photos
    }

    fun fileName(): String =
        "shopnotes-backup-" + SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date()) + ".zip"

    private fun toast(c: Context, msg: String) = Toast.makeText(c, msg, Toast.LENGTH_LONG).show()

    /** Writes the export to a location the user chose in the system "Save to" screen. */
    fun save(c: Context, uri: Uri) {
        val app = c.applicationContext
        toast(app, "Exporting…")
        scope.launch {
            val r = runCatching {
                val out = app.contentResolver.openOutputStream(uri, "wt") ?: error("Could not write to that location")
                writeZip(app, Db(app), out)
            }
            withContext(Dispatchers.Main) {
                r.onSuccess { toast(app, "Exported, with $it photos") }
                    .onFailure { toast(app, "Export failed: ${it.message}") }
            }
        }
    }

    /** Writes the export to a temporary file and opens the share sheet, to send it to any app or drive. */
    fun share(c: Context) {
        val app = c.applicationContext
        toast(app, "Preparing export…")
        scope.launch {
            val r = runCatching {
                val dir = File(app.cacheDir, "backups").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() } // only the newest export is kept on the phone
                File(dir, fileName()).also { f -> f.outputStream().use { writeZip(app, Db(app), it) } }
            }
            withContext(Dispatchers.Main) {
                r.onFailure { toast(app, "Export failed: ${it.message}") }.onSuccess { file ->
                    val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
                    val send = Intent(Intent.ACTION_SEND).setType("application/zip")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .putExtra(Intent.EXTRA_SUBJECT, file.name)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    send.clipData = ClipData.newRawUri(file.name, uri)
                    // Started from the app context, so the chooser needs its own task.
                    app.startActivity(Intent.createChooser(send, "Export all to").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }
    }

    private fun open(c: Context, uri: Uri): InputStream =
        c.contentResolver.openInputStream(uri) ?: error("Could not open the file")

    private fun isZip(c: Context, uri: Uri): Boolean = open(c, uri).use {
        val b = ByteArray(2)
        it.read(b) == 2 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() // zip files start with "PK"
    }

    private fun parse(text: String?): JSONObject {
        val json = runCatching { JSONObject(text ?: "") }.getOrElse { error("This is not a ShopNotes backup") }
        if (json.optString("app") != "ShopNotes" || !json.has("shops")) error("This is not a ShopNotes backup")
        if (json.optInt("format") > FORMAT) error("This backup is from a newer version of the app")
        return json
    }

    /** Reads and checks an export (.zip, or an older .json). Throws with a readable message if it is not one. */
    fun read(c: Context, uri: Uri): Contents {
        val zip = isZip(c, uri)
        var text: String? = null
        var photos = 0
        if (zip) {
            ZipInputStream(open(c, uri).buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.name == DATA) text = z.readBytes().toString(Charsets.UTF_8)
                    else if (PHOTO_ENTRY.matches(e.name)) photos++
                }
            }
        } else {
            text = open(c, uri).use { it.readBytes().toString(Charsets.UTF_8) }
        }
        val json = parse(text)
        val shops = json.getJSONArray("shops")
        val notes = (0 until shops.length()).sumOf { shops.getJSONObject(it).optJSONArray("notes")?.length() ?: 0 }
        return Contents(json, json.optLong("created"), shops.length(), notes, photos, uri, zip)
    }

    /**
     * Replaces every shop, note, saved photo and setting with the export's contents. Photos are unpacked to a
     * side folder first and only swapped in once the notes are restored, so a failure leaves the old ones in place.
     */
    fun restore(c: Context, db: Db, b: Contents) {
        val arr = b.json.getJSONArray("shops")
        val shops = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val notes = o.optJSONArray("notes") ?: JSONArray()
            Shop(o.getLong("id"), o.getString("name"), Category.of(o.optString("category")), o.optBoolean("done")) to
                (0 until notes.length()).map { j ->
                    val n = notes.getJSONObject(j)
                    Note(0, 0, n.getLong("ts"), n.getString("text"))
                }
        }
        val root = PhotoStore.root(c)
        val staging = File(c.filesDir, "photos_restore").apply { deleteRecursively() }
        try {
            if (b.zip) {
                ZipInputStream(open(c, b.uri).buffered()).use { z ->
                    while (true) {
                        val e = z.nextEntry ?: break
                        // Only names like photos/12/TimePhoto_x.jpg or photos/12/removed.txt are unpacked,
                        // so a file can't land outside the folder.
                        val m = PHOTO_ENTRY.matchEntire(e.name) ?: REMOVED_ENTRY.matchEntire(e.name) ?: continue
                        val dir = File(staging, m.groupValues[1]).apply { mkdirs() }
                        File(dir, m.groupValues[2]).outputStream().use { z.copyTo(it) }
                    }
                }
            }
            db.replaceAll(shops)
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
        if (b.zip) {
            root.deleteRecursively()
            if (staging.exists() && !staging.renameTo(root)) error("Notes restored, but photos could not be moved into place")
        } else {
            // An older .json has no photos: keep saved photos for shops that still exist, drop the rest.
            val ids = shops.map { it.first.id.toString() }.toSet()
            root.listFiles().orEmpty().filter { it.name !in ids }.forEach { it.deleteRecursively() }
        }
        val prefs = b.json.optJSONObject("prefs") ?: JSONObject()
        prefs.keys().forEach { k -> if (keepPref(k)) Prefs.put(c, k, prefs.getString(k)) }
    }
}
