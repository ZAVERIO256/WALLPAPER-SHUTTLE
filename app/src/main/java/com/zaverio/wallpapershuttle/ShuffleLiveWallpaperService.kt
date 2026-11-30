package com.zaverio.wallpapershuttle

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import androidx.documentfile.provider.DocumentFile
import java.util.concurrent.TimeUnit
import org.json.JSONArray

/**
 * System-managed live wallpaper renderer. Android owns this service while it
 * is selected as the active wallpaper, independently of MainActivity.
 */
class ShuffleLiveWallpaperService : WallpaperService() {
    override fun onCreateEngine(): Engine = RotationEngine()

    inner class RotationEngine : Engine() {
        private val handler = Handler(Looper.getMainLooper())
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private var bitmap: Bitmap? = null
        private var previousBitmap: Bitmap? = null
        private var transitionStartedAt = 0L
        private val transitionDurationMs = 650L
        private var imageUris: List<Uri> = emptyList()
        private var cachedFolderUri: String? = null
        private var lastImageScanAt = 0L
        private var imageLoadInProgress = false
        private var pendingManualUri: Uri? = null
        private var hasPendingManualRequest = false
        private var lastAutomaticImageRequestAt = 0L
        private var lastUri: Uri? = null
        private var surfaceWidth = 0
        private var surfaceHeight = 0
        private var destroyed = false
        private var surfaceReady = false

        private var lastManualRequest = 0L
        private var lastScheduleRefreshRequest = 0L
        private val manualRequestTask = object : Runnable {
            override fun run() {
                if (destroyed) return
                if (isVisible && rotationEnabled()) {
                    val prefs = preferences()
                    val request = prefs.getLong("manual_change_request", 0L)
                    if (request != lastManualRequest) {
                        lastManualRequest = request
                        val target = prefs.getString("manual_target_uri", null)?.let(Uri::parse)
                        showNextImage(target)
                        scheduleNextRotation()
                    }
                    val refreshRequest = prefs.getLong("schedule_refresh_request", 0L)
                    if (refreshRequest != lastScheduleRefreshRequest) {
                        lastScheduleRefreshRequest = refreshRequest
                        scheduleNextRotation()
                        prefs.edit().putString("last_rotation_status", "Rotation schedule updated").apply()
                    }
                    handler.postDelayed(this, 600L)
                }
            }
        }

        private val drawRetryTask = object : Runnable {
            override fun run() {
                if (destroyed || !surfaceReady) return
                if (bitmap == null) showNextImage() else drawFrame()
            }
        }

        private val fadeTask = object : Runnable {
            override fun run() {
                if (destroyed || !surfaceReady || previousBitmap == null) return
                drawFrame()
                if (previousBitmap != null) handler.postDelayed(this, 16L)
            }
        }

        private val rotateTask = object : Runnable {
            override fun run() {
                if (destroyed || !surfaceReady || !isVisible || !rotationEnabled()) return
                showNextImage()
                scheduleNextRotation()
            }
        }

        private fun preferences() =
            getSharedPreferences("shuffle_wallpaper", MODE_PRIVATE)

        private fun rotationEnabled() =
            preferences().getBoolean("rotation_enabled", false) &&
                preferences().getBoolean("live_wallpaper_mode", false)

        private fun intervalMillis(): Long {
            val prefs = preferences()
            val seconds = if (prefs.getBoolean("smart_schedule_enabled", false)) {
                when (java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)) {
                    in 5..10 -> 15 * 60
                    in 11..16 -> 30 * 60
                    in 17..21 -> 20 * 60
                    else -> 60 * 60
                }
            } else {
                prefs.getInt("interval_seconds", 5).coerceIn(5, 86400)
            }
            val batteryIntent = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val level = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            val plugged = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val batteryPercent = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
            val batteryAdjustedSeconds = if (plugged == 0) when {
                batteryPercent in 0..15 -> maxOf(seconds, 3600)
                batteryPercent in 16..25 -> maxOf(seconds, 1800)
                batteryPercent in 26..35 -> maxOf(seconds, 900)
                else -> seconds
            } else seconds
            return TimeUnit.SECONDS.toMillis(batteryAdjustedSeconds.toLong())
        }

        private fun scheduleNextRotation() {
            handler.removeCallbacks(rotateTask)
            if (!destroyed && surfaceReady && isVisible && rotationEnabled()) {
                val delayMillis = intervalMillis()
                val nextAt = System.currentTimeMillis() + delayMillis
                preferences().edit()
                    .putLong("next_rotation_time", nextAt)
                    .putString("last_rotation_status", "Live wallpaper is active")
                    .apply()
                handler.postDelayed(rotateTask, delayMillis)
            }
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            handler.removeCallbacks(rotateTask)
            handler.removeCallbacks(manualRequestTask)
            if (visible && rotationEnabled()) {
                if (surfaceReady) showNextImage()
                lastManualRequest = preferences().getLong("manual_change_request", 0L)
                lastScheduleRefreshRequest = preferences().getLong("schedule_refresh_request", 0L)
                handler.post(manualRequestTask)
                scheduleNextRotation()
            } else {
                preferences().edit()
                    .putLong("next_rotation_time", 0L)
                    .putString(
                        "last_rotation_status",
                        if (!rotationEnabled()) "Rotation is paused" else "Wallpaper is waiting until the screen is visible"
                    )
                    .apply()
            }
        }

        override fun onSurfaceChanged(
            holder: SurfaceHolder,
            format: Int,
            width: Int,
            height: Int
        ) {
            super.onSurfaceChanged(holder, format, width, height)
            surfaceWidth = width
            surfaceHeight = height
            surfaceReady = width > 0 && height > 0 && holder.surface?.isValid == true
            if (surfaceReady) {
                if (bitmap == null && isVisible && rotationEnabled()) showNextImage()
                else drawFrame()
                // Surface recreation must restart the timer; otherwise a
                // destroyed surface could leave rotation permanently stalled.
                if (previousBitmap != null) handler.post(fadeTask)
                scheduleNextRotation()
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            handler.removeCallbacks(rotateTask)
            preferences().edit()
                .putLong("next_rotation_time", 0L)
                .putString("last_rotation_status", "Wallpaper surface is being recreated")
                .apply()
            super.onSurfaceDestroyed(holder)
        }

        override fun onDestroy() {
            destroyed = true
            surfaceReady = false
            loadGeneration++
            imageLoader.shutdownNow()
            pendingManualUri = null
            hasPendingManualRequest = false
            handler.removeCallbacksAndMessages(null)
            bitmap?.recycle()
            previousBitmap?.recycle()
            bitmap = null
            previousBitmap = null
            super.onDestroy()
        }

        private fun findImages(root: DocumentFile): List<Uri> {
            val found = LinkedHashSet<String>()
            val pending = ArrayDeque<DocumentFile>()
            val visitedFolders = HashSet<String>()
            pending.add(root)
            // Bound traversal so unusually large or cyclic provider trees cannot
            // monopolise the wallpaper engine or exhaust memory.
            while (pending.isNotEmpty() && visitedFolders.size < 2000 && found.size < 10000) {
                val folder = pending.removeFirst()
                if (!visitedFolders.add(folder.uri.toString())) continue
                val children = try { folder.listFiles() } catch (_: Exception) { continue }
                for (file in children) {
                    if (found.size >= 10000) break
                    try {
                        when {
                            file.isDirectory -> pending.addLast(file)
                            file.isFile -> {
                                val name = file.name?.lowercase().orEmpty()
                                val mime = file.type?.lowercase().orEmpty()
                                val imageExtension = listOf(
                                    ".jpg", ".jpeg", ".jpe", ".jfif", ".png", ".webp",
                                    ".bmp", ".gif", ".heic", ".heif", ".avif", ".tif", ".tiff"
                                ).any(name::endsWith)
                                if (mime.startsWith("image/") || imageExtension) found.add(file.uri.toString())
                            }
                        }
                    } catch (_: Exception) {
                        // Skip only the individual entry that the provider cannot expose.
                    }
                }
            }
            return found.map(Uri::parse)
        }
        private fun setStatus(message: String) {
            preferences().edit().putString("last_rotation_status", message).apply()
        }

        /**
         * Persistent shuffle bag: every eligible image is visited once before
         * a new random order is created. The bag survives wallpaper-engine
         * recreation and avoids immediate repeats at cycle boundaries.
         */
        private fun shuffleBagCandidates(eligible: List<Uri>): List<Uri> {
            val prefs = preferences()
            val current = eligible.map { it.toString() }.distinct()
            // Store a compact catalogue fingerprint instead of thousands of
            // URI characters in SharedPreferences on every shuffle refresh.
            val signature = "${current.size}:${current.sorted().hashCode()}"
            var bag = try {
                val saved = JSONArray(prefs.getString("shuffle_bag_uris", "[]"))
                (0 until saved.length()).map { saved.getString(it) }
            } catch (_: Exception) {
                emptyList()
            }
            var cursor = prefs.getInt("shuffle_bag_cursor", 0)
            val savedSignature = prefs.getString("shuffle_bag_signature", null)
            if (savedSignature != signature || bag.size != current.size || bag.toSet() != current.toSet()) {
                bag = current.shuffled().toMutableList()
                if (bag.size > 1 && bag.firstOrNull() == lastUri?.toString()) {
                    val swapIndex = (1 until bag.size).random()
                    val first = bag[0]
                    bag[0] = bag[swapIndex]
                    bag[swapIndex] = first
                }
                cursor = 0
                prefs.edit()
                    .putString("shuffle_bag_signature", signature)
                    .putString("shuffle_bag_uris", JSONArray(bag).toString())
                    .putInt("shuffle_bag_cursor", 0)
                    .apply()
            } else if (cursor >= bag.size) {
                bag = current.shuffled().toMutableList()
                if (bag.size > 1 && bag.firstOrNull() == lastUri?.toString()) {
                    val swapIndex = (1 until bag.size).random()
                    val first = bag[0]
                    bag[0] = bag[swapIndex]
                    bag[swapIndex] = first
                }
                cursor = 0
                prefs.edit()
                    .putString("shuffle_bag_uris", JSONArray(bag).toString())
                    .putInt("shuffle_bag_cursor", 0)
                    .apply()
            }
            return bag.drop(cursor).map(Uri::parse)
        }

        private data class LoadedImage(val bitmap: Bitmap?, val uri: Uri?, val failures: Int, val consumed: Int, val status: String? = null)
        private val imageLoader = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "WallpaperShuttle-ImageLoader").apply { isDaemon = true }
        }
        private var loadGeneration = 0

        private fun showNextImage(requestedUri: Uri? = null) {
            if (destroyed) return
            if (imageLoadInProgress) {
                if (requestedUri != null) { pendingManualUri = requestedUri; hasPendingManualRequest = true }
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (requestedUri == null && bitmap != null && now - lastAutomaticImageRequestAt < 1500L) return
            if (requestedUri == null) lastAutomaticImageRequestAt = now
            imageLoadInProgress = true
            val generation = loadGeneration
            val width = surfaceWidth.coerceAtLeast(1)
            val height = surfaceHeight.coerceAtLeast(1)
            try {
                imageLoader.execute {
                    val loaded = try { loadImageOffMainThread(requestedUri, width, height) }
                    catch (_: OutOfMemoryError) { LoadedImage(null, null, 0, 0, "Low memory. Previous wallpaper retained") }
                    catch (e: Exception) { LoadedImage(null, null, 0, 0, "Wallpaper load failed: ${e.message ?: "image unavailable"}") }
                    handler.post {
                        if (destroyed || generation != loadGeneration) { loaded.bitmap?.takeUnless { it.isRecycled }?.recycle(); return@post }
                        imageLoadInProgress = false
                        applyLoadedImage(loaded)
                        if (hasPendingManualRequest && !destroyed) {
                            val pending = pendingManualUri
                            pendingManualUri = null
                            hasPendingManualRequest = false
                            showNextImage(pending)
                        }
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                imageLoadInProgress = false
                setStatus("Wallpaper loader is unavailable")
            }
        }

        private fun loadImageOffMainThread(requestedUri: Uri?, width: Int, height: Int): LoadedImage {
            if (!rotationEnabled()) return LoadedImage(null, null, 0, 0, "Rotation is paused")
            val prefs = preferences()
            val folder = prefs.getString("folder_uri", null) ?: return LoadedImage(null, null, 0, 0, "Choose a wallpaper folder in the app")
            val root = try { DocumentFile.fromTreeUri(this@ShuffleLiveWallpaperService, Uri.parse(folder)) } catch (_: Exception) { null }
            if (root == null || !root.canRead()) return LoadedImage(null, null, 0, 0, "Folder access unavailable. Re-select the folder in the app")
            val scanTime = SystemClock.elapsedRealtime()
            if (cachedFolderUri != folder || scanTime - lastImageScanAt >= TimeUnit.MINUTES.toMillis(5)) {
                imageUris = findImages(root)
                cachedFolderUri = folder
                lastImageScanAt = scanTime
            }
            val excluded = prefs.getStringSet("excluded_uris", emptySet())?.toSet() ?: emptySet()
            val favourites = prefs.getStringSet("favourite_images", emptySet())?.toSet() ?: emptySet()
            val favouritesOnly = prefs.getBoolean("favourites_only_rotation", false)
            val eligible = imageUris.filterNot { it.toString() in excluded }.filter { !favouritesOnly || it.toString() in favourites }
            if (eligible.isEmpty()) return LoadedImage(null, null, 0, 0, if (imageUris.isEmpty()) "No supported images found" else "No eligible images found")
            val mode = prefs.getString("display_mode", "crop") ?: "crop"
            val bag = shuffleBagCandidates(eligible)
            val requestedInBag = requestedUri?.takeIf { it in bag }
            val candidates = when { requestedInBag != null -> listOf(requestedInBag) + bag.filter { it != requestedInBag }; requestedUri != null && requestedUri in eligible -> listOf(requestedUri) + bag; else -> bag }
            var failed = 0
            var consumed = 0
            for (candidate in candidates) {
                val image = try { decodeForWallpaper(candidate, width, height, mode) } catch (_: Exception) { null }
                val index = bag.indexOf(candidate)
                if (index >= 0 && (requestedUri == null || requestedInBag != null)) consumed = maxOf(consumed, index + 1)
                if (image != null) return LoadedImage(image, candidate, failed, consumed)
                failed++
            }
            val last = prefs.getString("last_image_uri", null)?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (last != null) {
                val recovery = try { decodeForWallpaper(last, width, height, mode) } catch (_: Exception) { null }
                if (recovery != null) return LoadedImage(recovery, last, failed, 0, "Previous wallpaper restored")
            }
            return LoadedImage(null, null, failed, 0, "No readable images found. Previous wallpaper retained")
        }

        private fun applyLoadedImage(loaded: LoadedImage) {
            val image = loaded.bitmap
            val uri = loaded.uri
            if (image == null || uri == null) {
                setStatus(loaded.status ?: "No readable image found")
                if (isVisible && rotationEnabled() && imageUris.isNotEmpty()) handler.postDelayed({ if (!destroyed && isVisible) showNextImage() }, 1800L)
                return
            }
            val prefs = preferences()
            if (loaded.consumed > 0) prefs.edit().putInt("shuffle_bag_cursor", prefs.getInt("shuffle_bag_cursor", 0) + loaded.consumed).apply()
            if (bitmap == null) {
                bitmap = image
                lastUri = uri
                prefs.edit().putString("last_image_uri", uri.toString()).putString("last_rotation_status", loaded.status ?: "Wallpaper image loaded").apply()
                drawFrame()
                return
            }
            handler.removeCallbacks(fadeTask)
            previousBitmap?.takeUnless { it.isRecycled }?.recycle()
            previousBitmap = bitmap
            bitmap = image
            transitionStartedAt = SystemClock.uptimeMillis()
            lastUri = uri
            prefs.edit().putString("last_image_uri", uri.toString())
                .putLong("last_rotation_time", System.currentTimeMillis())
                .putInt("total_rotation_count", prefs.getInt("total_rotation_count", 0) + 1)
                .putInt("unreadable_image_count", prefs.getInt("unreadable_image_count", 0) + loaded.failures)
                .putString("last_rotation_status", if (loaded.failures > 0) "Wallpaper changed; skipped ${loaded.failures} unreadable image(s)" else "Live wallpaper image changed successfully").apply()
            drawFrame()
            if (previousBitmap != null) handler.post(fadeTask)
        }

        /**
         * Decode only enough pixels for the current wallpaper surface. Large
         * camera images can otherwise consume tens of megabytes per bitmap,
         * especially while two images overlap during the crossfade.
         */

        private fun decodeForWallpaper(uri: Uri, targetWidth: Int, targetHeight: Int, mode: String): Bitmap? {
            val maxPixels = 2_500_000L
            val maxDimension = 2048
            val decoded = if (android.os.Build.VERSION.SDK_INT >= 28) {
                val source = ImageDecoder.createSource(contentResolver, uri)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.isMutableRequired = false
                    val sw = targetWidth.coerceAtLeast(1)
                    val sh = targetHeight.coerceAtLeast(1)
                    val sx = sw / info.size.width.toFloat()
                    val sy = sh / info.size.height.toFloat()
                    val renderScale = when (mode) { "fit" -> minOf(sx, sy); "stretch" -> 1f; else -> maxOf(sx, sy) }.coerceAtLeast(0.0001f)
                    val w = (sw / renderScale).toFloat().coerceAtMost(info.size.width.toFloat())
                    val h = (sh / renderScale).toFloat().coerceAtMost(info.size.height.toFloat())
                    val pixelScale = minOf(1f, kotlin.math.sqrt(maxPixels.toFloat() / (w * h)))
                    val dimensionScale = minOf(1f, maxDimension / maxOf(w, h))
                    val scale = minOf(pixelScale, dimensionScale)
                    decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
                }
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                val p = kotlin.math.sqrt(maxPixels.toDouble() / (bounds.outWidth.toDouble() * bounds.outHeight.toDouble())).coerceAtMost(1.0)
                val d = (maxDimension.toDouble() / maxOf(bounds.outWidth, bounds.outHeight)).coerceAtMost(1.0)
                val scale = minOf(p, d)
                val tw = (bounds.outWidth * scale).toInt().coerceAtLeast(1)
                val th = (bounds.outHeight * scale).toInt().coerceAtLeast(1)
                val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, minOf(bounds.outWidth / tw, bounds.outHeight / th)) }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            } ?: return null
            if (isFullyTransparent(decoded)) {
                decoded.recycle()
                Unit
                return null
            }
            return decoded
        }
        /**
         * Reject only images whose sampled pixels are all fully transparent.
         * Completely black photographs are valid wallpapers and must not be
         * mistaken for decoder failures.
         */
        private fun isFullyTransparent(image: Bitmap): Boolean {
            if (image.width < 2 || image.height < 2) return false
            val grid = 12
            for (row in 0 until grid) {
                for (column in 0 until grid) {
                    val x = ((column + 0.5f) * image.width / grid).toInt().coerceIn(0, image.width - 1)
                    val y = ((row + 0.5f) * image.height / grid).toInt().coerceIn(0, image.height - 1)
                    if (android.graphics.Color.alpha(image.getPixel(x, y)) > 0) return false
                }
            }
            return true
        }

        private fun drawImage(canvas: Canvas, image: Bitmap, alpha: Int) {
            val mode = preferences().getString("display_mode", "crop") ?: "crop"
            val scaleX = surfaceWidth.toFloat() / image.width.coerceAtLeast(1)
            val scaleY = surfaceHeight.toFloat() / image.height.coerceAtLeast(1)
            val scale = when (mode) {
                "fit" -> minOf(scaleX, scaleY)
                "stretch" -> 0f
                else -> maxOf(scaleX, scaleY)
            }
            val destination = if (mode == "stretch") {
                RectF(0f, 0f, surfaceWidth.toFloat(), surfaceHeight.toFloat())
            } else {
                val width = image.width * scale
                val height = image.height * scale
                val left = (surfaceWidth - width) / 2f
                val top = (surfaceHeight - height) / 2f
                RectF(left, top, left + width, top + height)
            }
            paint.alpha = alpha.coerceIn(0, 255)
            canvas.drawBitmap(image, null, destination, paint)
            paint.alpha = 255
        }

        private fun drawFrame() {
            val image = bitmap ?: previousBitmap ?: return
            if (!surfaceReady || destroyed) return
            val holder = surfaceHolder
            var canvas: Canvas? = null
            var shouldRetry = false
            try {
                canvas = holder.lockCanvas()
                if (canvas == null) {
                    shouldRetry = true
                } else {
                    // Always render a complete frame. A real black photograph is
                    // valid; the black fill is only the background for FIT images.
                    canvas.drawColor(Color.BLACK)
                    val old = previousBitmap
                    val elapsed = SystemClock.uptimeMillis() - transitionStartedAt
                    val progress = if (old == null) 1f
                        else (elapsed.toFloat() / transitionDurationMs).coerceIn(0f, 1f)
                    try {
                        if (old != null && progress < 1f) {
                            drawImage(canvas, old, 255)
                            drawImage(canvas, image, (progress * 255).toInt())
                        } else {
                            drawImage(canvas, image, 255)
                            if (old != null) {
                                previousBitmap = null
                                old.recycle()
                                handler.removeCallbacks(fadeTask)
                            }
                        }
                    } catch (drawError: Exception) {
                        // If the new frame fails, make one attempt to show the
                        // last known-good frame instead of leaving a blank canvas.
                        val fallback = old?.takeIf { !it.isRecycled }
                        if (fallback != null && fallback !== image) {
                            canvas.drawColor(Color.BLACK)
                            drawImage(canvas, fallback, 255)
                            setStatus("New wallpaper could not be drawn; previous wallpaper restored")
                        } else {
                            setStatus("Wallpaper image could not be drawn; retrying")
                            shouldRetry = true
                        }
                    }
                }
            } catch (error: OutOfMemoryError) {
                setStatus("Low memory while drawing wallpaper; keeping the last available image")
                shouldRetry = true
            } catch (error: Exception) {
                setStatus("Wallpaper display surface is temporarily unavailable")
                shouldRetry = true
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (_: Exception) {
                        shouldRetry = true
                    }
                }
            }
            if (shouldRetry && !destroyed && surfaceReady) {
                handler.removeCallbacks(drawRetryTask)
                handler.postDelayed(drawRetryTask, 500L)
            }
        }
    }
}
