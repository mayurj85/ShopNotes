package com.example.shopnotes

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.view.OrientationEventListener
import android.view.Surface
import android.os.Vibrator
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.io.File

/** What the Mark widget needs. Asked for in MainActivity, because a widget can't show a permission popup. */
val SNAP_PERMISSIONS = arrayOf(
    Manifest.permission.CAMERA,
    Manifest.permission.ACCESS_COARSE_LOCATION,
    Manifest.permission.ACCESS_FINE_LOCATION,
)

// Longest wait for the camera to focus before shooting anyway.
private const val FOCUS_WAIT_MS = 1000L
// After the shot, longest wait for a location fix before saving without one.
private const val LOCATION_WAIT_MS = 2500L
// A last-known location older than this is too stale to stamp on a photo.
private const val LAST_KNOWN_MAX_AGE_MS = 2 * 60_000L

/**
 * Opened by the Mark widget. It has no layout and a see-through theme, so nothing appears on screen.
 *  1. Starts finding the location and opening the camera at the same time.
 *  2. Focuses on the center, then takes one photo. A short buzz means the shot is done.
 *  3. Waits briefly for the location, then hands everything to PhotoStore.saveSnap and closes.
 *
 * Why an activity and not a background service: Android only allows camera and location use while
 * the app is in the foreground. An open activity counts, even an invisible one.
 */
class CaptureActivity : ComponentActivity() {
    private val main by lazy { ContextCompat.getMainExecutor(this) }
    private val handler = Handler(Looper.getMainLooper())
    private val cancelLocation = CancellationSignal()
    private var shopId = -1L

    private var fix: Location? = null      // best location so far
    private var located = false            // the fresh location request has answered
    private var afterLocated: (() -> Unit)? = null
    private var shot = false               // guards against shooting twice
    private var handedOff = false          // guards against saving twice

    // Which way the phone is held, from the motion sensor. The home screen may stay portrait while the
    // phone is sideways, so the screen's rotation can't be trusted; the sensor can.
    // CameraX uses this to save the photo upright (landscape photo when the phone is landscape).
    private var rotation = Surface.ROTATION_0
    private val tilt by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return // lying flat: keep the last reading
                rotation = when (degrees) {
                    in 45 until 135 -> Surface.ROTATION_270  // turned right (landscape)
                    in 135 until 225 -> Surface.ROTATION_180 // upside down
                    in 225 until 315 -> Surface.ROTATION_90  // turned left (landscape)
                    else -> Surface.ROTATION_0               // upright (portrait)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shopId = Prefs.activeId(this)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            quit("Open Notes once to allow the camera"); return
        }
        if (shopId == -1L || Db(this).shopName(shopId) == null) {
            quit("No active shop"); return
        }
        if (tilt.canDetectOrientation()) tilt.enable()
        startLocation()
        startCamera()
    }

    // ---- Location ----

    private fun hasLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startLocation() {
        if (!hasLocation()) { located = true; return }
        val lm = getSystemService(LocationManager::class.java)
        try {
            // Instant answer: the phone's last fix, if it's recent. Used if the fresh one is slow.
            val now = System.currentTimeMillis()
            fix = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                .filter { now - it.time < LAST_KNOWN_MAX_AGE_MS }
                .maxByOrNull { it.time }
            // Fresh answer. "fused" mixes GPS, Wi-Fi and cell, and is fastest indoors (Android 12+).
            val provider = when {
                lm.allProviders.contains("fused") -> "fused"
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                else -> LocationManager.NETWORK_PROVIDER
            }
            lm.getCurrentLocation(provider, cancelLocation, main) { loc ->
                if (loc != null) fix = loc
                located = true
                afterLocated?.invoke()
            }
        } catch (e: Exception) {
            located = true // location off or unavailable: save without it
        }
    }

    // ---- Camera ----

    private fun startCamera() {
        // getInstance returns a "future": the camera system isn't ready yet. addListener runs the
        // block once it is, on the main thread.
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                // Only the ImageCapture use case: no Preview, so there is no viewfinder.
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                provider.unbindAll()
                // Ties the camera to this activity: it opens now and closes when the activity finishes.
                val camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, capture)

                // Blur fix: shooting the instant the camera opens catches it before it has focused.
                // Ask it to focus and set exposure on the center, and shoot when that finishes,
                // or after FOCUS_WAIT_MS at most.
                val center = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
                val focus = camera.cameraControl.startFocusAndMetering(
                    FocusMeteringAction.Builder(center).disableAutoCancel().build()
                )
                focus.addListener({ shoot(capture) }, main)
                handler.postDelayed({ shoot(capture) }, FOCUS_WAIT_MS)
            } catch (e: Exception) {
                quit("Camera unavailable")
            }
        }, main)
    }

    private fun shoot(capture: ImageCapture) {
        if (shot || isFinishing) return
        shot = true
        capture.targetRotation = rotation // match how the phone is held right now
        val ts = System.currentTimeMillis()
        val file = File(cacheDir, "snap_$ts.jpg")
        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(), main,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    buzz() // the shot is done; safe to move the phone
                    handOff(ts, file)
                }
                override fun onError(e: ImageCaptureException) = quit("Photo failed")
            }
        )
    }

    // ---- Finish ----

    /** Waits up to LOCATION_WAIT_MS for the location, then saves in the background and closes. */
    private fun handOff(ts: Long, file: File) {
        val done = {
            if (!handedOff) {
                handedOff = true
                cancelLocation.cancel()
                PhotoStore.saveSnap(applicationContext, shopId, ts, file, fix)
                finish()
            }
        }
        if (located) done() else {
            afterLocated = done
            handler.postDelayed(done, LOCATION_WAIT_MS)
        }
    }

    @Suppress("DEPRECATION")
    private fun buzz() {
        runCatching {
            getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun quit(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        cancelLocation.cancel()
        tilt.disable()
        super.onDestroy()
    }
}
