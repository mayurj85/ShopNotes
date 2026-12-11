package com.example.shopnotes

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Category { Restaurant, Bar, Hotel, Store;
    companion object {
        fun of(s: String?): Category = entries.firstOrNull { it.name == s } ?: Restaurant
    }
}

data class Shop(val id: Long, val name: String, val category: Category = Category.Restaurant, val done: Boolean = false)
data class Note(val id: Long, val shopId: Long, val ts: Long, val text: String)
data class Hit(val note: Note, val shop: Shop)

// Wraps the search text for LIKE, so typed % _ or \ are matched literally.
private fun like(q: String) =
    "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

fun fmt(ts: Long): String =
    SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()).format(Date(ts))

// Snap photos. Each is saved twice: a private copy (path) and a Gallery copy (gallery_uri).
// lat/lng/address stay NULL when no location fix is available; gallery_uri stays NULL if the copy failed.
private const val CREATE_PHOTOS =
    "CREATE TABLE photos(id INTEGER PRIMARY KEY AUTOINCREMENT, shop_id INTEGER NOT NULL, ts INTEGER NOT NULL, " +
        "lat REAL, lng REAL, address TEXT, path TEXT NOT NULL, gallery_uri TEXT)"

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "notes.db", null, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE shops(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, category TEXT NOT NULL DEFAULT 'Restaurant', done INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE notes(id INTEGER PRIMARY KEY AUTOINCREMENT, shop_id INTEGER NOT NULL, ts INTEGER NOT NULL, text TEXT NOT NULL)")
        db.execSQL(CREATE_PHOTOS)
    }
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {
        // v1 -> v2: shops get a category; existing shops become Restaurant.
        if (o < 2) db.execSQL("ALTER TABLE shops ADD COLUMN category TEXT NOT NULL DEFAULT 'Restaurant'")
        // v2 -> v3: shops can be marked complete.
        if (o < 3) db.execSQL("ALTER TABLE shops ADD COLUMN done INTEGER NOT NULL DEFAULT 0")
        // v3 -> v4: Snap photos.
        if (o < 4) db.execSQL(CREATE_PHOTOS)
    }

    fun addShop(name: String, category: Category): Long =
        writableDatabase.insert("shops", null, ContentValues().apply {
            put("name", name); put("category", category.name)
        })

    fun shops(): List<Shop> {
        val out = mutableListOf<Shop>()
        readableDatabase.rawQuery("SELECT id,name,category,done FROM shops ORDER BY id DESC", null).use {
            while (it.moveToNext()) out += Shop(it.getLong(0), it.getString(1), Category.of(it.getString(2)), it.getInt(3) == 1)
        }
        return out
    }

    fun shop(id: Long): Shop? =
        readableDatabase.rawQuery("SELECT id,name,category,done FROM shops WHERE id=?", arrayOf(id.toString())).use {
            if (it.moveToFirst()) Shop(it.getLong(0), it.getString(1), Category.of(it.getString(2)), it.getInt(3) == 1) else null
        }

    fun shopName(id: Long): String? =
        readableDatabase.rawQuery("SELECT name FROM shops WHERE id=?", arrayOf(id.toString())).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    fun renameShop(id: Long, name: String) {
        writableDatabase.update("shops", ContentValues().apply { put("name", name) }, "id=?", arrayOf(id.toString()))
    }

    fun setCategory(id: Long, category: Category) {
        writableDatabase.update("shops", ContentValues().apply { put("category", category.name) }, "id=?", arrayOf(id.toString()))
    }

    fun setDone(id: Long, done: Boolean) {
        writableDatabase.update("shops", ContentValues().apply { put("done", if (done) 1 else 0) }, "id=?", arrayOf(id.toString()))
    }

    fun searchShops(q: String): List<Shop> {
        val out = mutableListOf<Shop>()
        readableDatabase.rawQuery(
            "SELECT id,name,category,done FROM shops WHERE name LIKE ? ESCAPE '\\' ORDER BY id DESC", arrayOf(like(q))
        ).use {
            while (it.moveToNext()) out += Shop(it.getLong(0), it.getString(1), Category.of(it.getString(2)), it.getInt(3) == 1)
        }
        return out
    }

    fun searchNotes(q: String): List<Hit> {
        val out = mutableListOf<Hit>()
        readableDatabase.rawQuery(
            "SELECT n.id,n.shop_id,n.ts,n.text,s.name,s.category,s.done FROM notes n JOIN shops s ON s.id=n.shop_id " +
                "WHERE n.text LIKE ? ESCAPE '\\' ORDER BY n.ts DESC", arrayOf(like(q))
        ).use {
            while (it.moveToNext()) {
                val note = Note(it.getLong(0), it.getLong(1), it.getLong(2), it.getString(3))
                out += Hit(note, Shop(note.shopId, it.getString(4), Category.of(it.getString(5)), it.getInt(6) == 1))
            }
        }
        return out
    }

    fun deleteShop(id: Long) {
        writableDatabase.delete("notes", "shop_id=?", arrayOf(id.toString()))
        writableDatabase.delete("photos", "shop_id=?", arrayOf(id.toString()))
        writableDatabase.delete("shops", "id=?", arrayOf(id.toString()))
    }

    /** Records a Mark photo. lat/lng/address are null when there was no location fix. */
    fun addPhoto(shopId: Long, ts: Long, lat: Double?, lng: Double?, address: String?, path: String, galleryUri: String?) {
        writableDatabase.insert("photos", null, ContentValues().apply {
            put("shop_id", shopId); put("ts", ts)
            put("lat", lat); put("lng", lng); put("address", address)
            put("path", path); put("gallery_uri", galleryUri)
        })
    }

    /** Drops a Mark photo's record, matched by the path of the app's copy. */
    fun deletePhoto(path: String) {
        writableDatabase.delete("photos", "path=?", arrayOf(path))
    }

    fun addNote(shopId: Long, text: String, ts: Long = System.currentTimeMillis()) {
        writableDatabase.insert("notes", null, ContentValues().apply {
            put("shop_id", shopId); put("ts", ts); put("text", text)
        })
    }

    fun notes(shopId: Long): List<Note> {
        val out = mutableListOf<Note>()
        readableDatabase.rawQuery(
            "SELECT id,shop_id,ts,text FROM notes WHERE shop_id=? ORDER BY ts ASC",
            arrayOf(shopId.toString())
        ).use {
            while (it.moveToNext()) out += Note(it.getLong(0), it.getLong(1), it.getLong(2), it.getString(3))
        }
        return out
    }

    /** Deletes everything and inserts the given shops (keeping their ids) and notes, all or nothing. */
    fun replaceAll(shops: List<Pair<Shop, List<Note>>>) {
        val w = writableDatabase
        w.beginTransaction()
        try {
            w.delete("notes", null, null)
            w.delete("shops", null, null)
            for ((s, notes) in shops) {
                w.insertOrThrow("shops", null, ContentValues().apply {
                    put("id", s.id); put("name", s.name); put("category", s.category.name); put("done", if (s.done) 1 else 0)
                })
                notes.forEach { n ->
                    w.insertOrThrow("notes", null, ContentValues().apply {
                        put("shop_id", s.id); put("ts", n.ts); put("text", n.text)
                    })
                }
            }
            w.setTransactionSuccessful()
        } finally {
            w.endTransaction()
        }
    }

    fun updateNote(id: Long, text: String, ts: Long) {
        writableDatabase.update("notes", ContentValues().apply { put("text", text); put("ts", ts) }, "id=?", arrayOf(id.toString()))
    }

    fun deleteNote(id: Long) {
        writableDatabase.delete("notes", "id=?", arrayOf(id.toString()))
    }

    fun exportText(shop: Shop): String =
        shop.name + "\n" + notes(shop.id).joinToString("\n") { "${fmt(it.ts)} - ${it.text}" }
}

val DEFAULT_PRESETS: Map<Category, List<String>> = mapOf(
    Category.Restaurant to listOf(
        "Entered", "Greeted", "Sat down", "Server", "Ordered Food", "Ordered Drink", "Food Arrived",
        "Drinks Arrived", "Checked on", "Requested check", "Check received", "Left"
    ),
    Category.Bar to listOf(
        "Entered", "Greeted", "Sat at bar", "Bartender", "ID checked", "Ordered Drink", "Drink Served",
        "Ordered Food", "Food Arrived", "Checked on", "Requested check", "Check received", "Left"
    ),
    Category.Hotel to listOf(
        "Arrived", "Greeted", "Check-in started", "Key received", "Entered room",
        "Called front desk", "Room service ordered", "Room service arrived", "Housekeeping",
        "Check-out", "Left"
    ),
    Category.Store to listOf(
        "Entered", "Greeted", "Approached by staff", "Asked question", "Product shown",
        "Fitting room", "Upsell offered", "In checkout line", "Paid", "Receipt received", "Left"
    ),
)

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("prefs", Context.MODE_PRIVATE)
    private fun parse(s: String?) = s?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }
    fun presets(c: Context, cat: Category): List<String> {
        val saved = p(c).getString("presets_${cat.name}", null)
            // Quick buttons saved before categories existed carry over to Restaurant.
            ?: if (cat == Category.Restaurant) p(c).getString("presets", null) else null
        return parse(saved) ?: DEFAULT_PRESETS.getValue(cat)
    }
    fun setPresets(c: Context, cat: Category, lines: String) =
        p(c).edit().putString("presets_${cat.name}", lines).apply()
    fun timingRules(c: Context, cat: Category): String =
        p(c).getString("timings_${cat.name}", null) ?: DEFAULT_TIMINGS.getValue(cat)
    fun setTimingRules(c: Context, cat: Category, text: String) =
        p(c).edit().putString("timings_${cat.name}", text).apply()
    fun all(c: Context): Map<String, *> = p(c).all
    fun put(c: Context, key: String, value: String) = p(c).edit().putString(key, value).apply()
    fun activeId(c: Context): Long = p(c).getLong("active", -1L)
    fun setActive(c: Context, id: Long) = p(c).edit().putLong("active", id).apply()
    fun label(c: Context): String = p(c).getString("label", "Notes") ?: "Notes"
    fun setLabel(c: Context, s: String) = p(c).edit().putString("label", s).apply()
}
