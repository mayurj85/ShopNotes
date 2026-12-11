package com.example.shopnotes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.location.Geocoder
import android.location.Location
import android.media.ExifInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

// The time format stamped on the photo, e.g. "Nov 24, 2026 9:30:15 PM".
private const val STAMP_TIME = "MMM d, yyyy h:mm:ss a"

/**
 * Street address for a location on one line, e.g. "123 Main St, Springfield, IL 62701".
 * Needs internet; returns null if there's no connection or no match. Runs on a background thread.
 */
@Suppress("DEPRECATION") // The newer callback version is Android 13+ only; this app supports Android 11+.
fun lookUpAddress(c: Context, loc: Location): String? = runCatching {
    Geocoder(c, Locale.getDefault()).getFromLocation(loc.latitude, loc.longitude, 1)
        ?.firstOrNull()?.getAddressLine(0)?.removeSuffix(", USA")
}.getOrNull()

/** Text lines stamped on the photo, top to bottom: date/time, coordinates, address. */
private fun stampLines(ts: Long, loc: Location?, address: String?): List<String> {
    val lines = mutableListOf(SimpleDateFormat(STAMP_TIME, Locale.US).format(Date(ts)))
    lines += if (loc == null) "Location unavailable"
             else String.format(Locale.US, "%.6f, %.6f", loc.latitude, loc.longitude)
    address?.let { lines += it }
    return lines
}

/**
 * Draws the date/time, address and coordinates in the top-right corner of src and saves the result
 * to dest, then writes the same time and GPS position into dest's EXIF data.
 */
fun stamp(src: File, dest: File, ts: Long, loc: Location?, address: String?) {
    // ImageDecoder turns the photo upright (cameras often save it sideways plus a "rotate me" tag),
    // so "top right" really is the top right. A mutable bitmap is one we're allowed to draw on.
    val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(src)) { d, _, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        d.isMutableRequired = true
    }
    val lines = stampLines(ts, loc, address)
    val canvas = Canvas(bmp)
    // Text size scales with the photo, so it looks the same on any camera.
    val size = minOf(bmp.width, bmp.height) / 32f
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        textSize = size
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(size / 6, 0f, 0f, android.graphics.Color.BLACK)
    }
    val margin = size
    // A long address on one line could run off a portrait photo: shrink the text until it fits.
    val widest = lines.maxOf { text.measureText(it) }
    val room = bmp.width - margin * 3
    if (widest > room) text.textSize = size * room / widest
    val lineGap = size * 1.3f
    val right = bmp.width - margin
    // A see-through dark box behind the text keeps it readable on bright backgrounds.
    val boxWidth = lines.maxOf { text.measureText(it) } + size
    val box = RectF(right - boxWidth, margin - size * 0.4f, right + size * 0.5f, margin + lineGap * lines.size + size * 0.2f)
    canvas.drawRoundRect(box, size / 2, size / 2, Paint().apply { color = 0x66000000 })
    lines.forEachIndexed { i, line -> canvas.drawText(line, right, margin + size + lineGap * i, text) }

    dest.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
    bmp.recycle()
    writeExif(dest, ts, loc)
}

/** Time taken and GPS position, in the photo's hidden EXIF data, where photo apps and maps can read it. */
private fun writeExif(file: File, ts: Long, loc: Location?) {
    val exif = ExifInterface(file)
    val time = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(ts))
    exif.setAttribute(ExifInterface.TAG_DATETIME, time)
    exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, time)
    if (loc != null) {
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, dms(loc.latitude))
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (loc.latitude >= 0) "N" else "S")
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, dms(loc.longitude))
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (loc.longitude >= 0) "E" else "W")
    }
    exif.saveAttributes()
}

/** EXIF stores coordinates as degrees/minutes/seconds fractions, e.g. 40.7128 -> "40/1,42/1,46080/1000". */
private fun dms(value: Double): String {
    val v = abs(value)
    val deg = v.toInt()
    val minutes = (v - deg) * 60
    val min = minutes.toInt()
    val secThousandths = ((minutes - min) * 60 * 1000).toLong()
    return "$deg/1,$min/1,$secThousandths/1000"
}
