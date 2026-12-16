package com.resolutionstudy

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private enum class Method { AREA, NEAREST }

    private class Loaded(
        val pixels: IntArray,
        val w: Int,
        val h: Int,
        val display: Bitmap,
        val name: String
    )

    // ---- palette ----
    private val cBg = Color.parseColor("#0D0E10")
    private val cSurface = Color.parseColor("#16181B")
    private val cLine = Color.parseColor("#2B2E33")
    private val cText = Color.parseColor("#ECEAE6")
    private val cMuted = Color.parseColor("#8A8E95")

    private val matchParent = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrapContent = ViewGroup.LayoutParams.WRAP_CONTENT

    // ---- views ----
    private lateinit var descView: TextView
    private lateinit var previews: LinearLayout
    private lateinit var originalView: PixelView
    private lateinit var processedView: PixelView
    private lateinit var resText: TextView
    private lateinit var infoText: TextView
    private lateinit var seek: SeekBar
    private lateinit var segArea: TextView
    private lateinit var segNearest: TextView
    private lateinit var galleryBtn: Button
    private lateinit var filesBtn: Button
    private lateinit var resetBtn: Button
    private lateinit var saveActualBtn: Button
    private lateinit var saveZoomBtn: Button

    // ---- state ----
    /** The original uploaded image. Written once on load, only ever read afterwards. */
    private var src: IntArray? = null
    private var srcW = 0
    private var srcH = 0
    private var maxStep = 0
    private var step = 0
    private var method = Method.AREA
    private var imageName = "image"
    private var current: Bitmap? = null
    private var loadToken = 0

    private var pendingSave: Bitmap? = null
    private var pendingEnlarged = false

    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val loader = Executors.newSingleThreadExecutor()
    private val writer = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger(0)
    private val intFmt: NumberFormat = NumberFormat.getIntegerInstance(Locale.US)

    private val cache = object : LruCache<Int, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        setControlsEnabled(false)
        paintSegments()
        updateReadouts()
        handleIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
        loader.shutdownNow()
        writer.shutdownNow()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        previews.post { applyPreviewLayout() }
    }

    /** Images shared or opened from Google Photos, Gallery or a file manager. */
    private fun handleIncoming(i: Intent?) {
        if (i == null) return
        val uri: Uri? = when (i.action) {
            Intent.ACTION_SEND ->
                if (i.type?.startsWith("image/") == true) {
                    if (Build.VERSION.SDK_INT >= 33) {
                        i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    }
                } else null
            Intent.ACTION_VIEW -> i.data
            else -> null
        }
        if (uri != null) loadImage(uri)
    }

    // =====================================================================
    // UI construction
    // =====================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    private fun label(
        text: String,
        sizeSp: Float,
        color: Int,
        bold: Boolean = false,
        mono: Boolean = true,
        spacing: Float = 0f
    ): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        val base = if (mono) Typeface.MONOSPACE else Typeface.DEFAULT
        typeface = Typeface.create(base, if (bold) Typeface.BOLD else Typeface.NORMAL)
        letterSpacing = spacing
    }

    private fun outline(fill: Int): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        setStroke(dp(1), cLine)
        cornerRadius = dp(4).toFloat()
    }

    private fun makeButton(text: String): Button = Button(this).apply {
        this.text = text
        setAllCaps(false)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(cText)
        maxLines = 1
        minWidth = 0
        minHeight = 0
        minimumWidth = 0
        minimumHeight = 0
        setPadding(dp(8), 0, dp(8), 0)
        stateListAnimator = null
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), outline(cSurface), null
        )
    }

    private fun makeSegment(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        maxLines = 1
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun paintSegments() {
        val pairs = listOf(segArea to Method.AREA, segNearest to Method.NEAREST)
        for ((tv, m) in pairs) {
            val selected = method == m
            tv.setTextColor(if (selected) cBg else cText)
            tv.background = outline(if (selected) cText else cSurface)
        }
    }

    private fun setMethod(m: Method) {
        if (m == method) return
        method = m
        paintSegments()
        updateReadouts()
        requestRender()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
            fitsSystemWindows = true
        }

        // ---- top bar: title and the two ways to pick an image ----
        descView = label(
            "An investigation into the limits of photographic information.",
            10f, cMuted, mono = false
        )
        val titleColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("RESOLUTION STUDY", 15f, cText, bold = true, spacing = 0.14f))
            addView(descView)
        }
        galleryBtn = makeButton("Gallery").apply { setOnClickListener { openGallery() } }
        filesBtn = makeButton("Files").apply { setOnClickListener { openFiles() } }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            addView(titleColumn, lp(0, wrapContent, 1f))
            addView(galleryBtn, lp(wrapContent, dp(34)).apply { rightMargin = dp(6) })
            addView(filesBtn, lp(wrapContent, dp(34)))
        }

        // ---- previews: use all remaining space ----
        originalView = PixelView(this).apply {
            smoothDownscale = true
            caption = "ORIGINAL"
            placeholder = "Tap to pick\nfrom Gallery or\nGoogle Photos"
            setOnClickListener { if (src == null) openGallery() }
        }
        processedView = PixelView(this).apply { caption = "PROCESSED" }
        previews = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
            addView(originalView, lp(0, matchParent, 1f))
            addView(processedView, lp(0, matchParent, 1f))
            addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
                if ((b - t) != (oldB - oldT) || (r - l) != (oldR - oldL)) {
                    post { applyPreviewLayout() }
                }
            }
        }

        // ---- bottom panel: resolution, slider, controls ----
        resText = label("— × —", 24f, cText, bold = true)
        infoText = label("", 10f, cMuted).apply { gravity = Gravity.END }
        val readoutRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(resText, lp(0, wrapContent, 1f))
            addView(infoText, lp(wrapContent, wrapContent))
        }

        seek = SeekBar(this).apply {
            max = 0
            progress = 0
            isEnabled = false
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(cText)
                setSize(dp(26), dp(26))
            }
            progressTintList = ColorStateList.valueOf(cText)
            progressBackgroundTintList = ColorStateList.valueOf(cLine)
            tickMark = GradientDrawable().apply {
                setColor(cMuted)
                setSize(dp(2), dp(9))
            }
            splitTrack = false
            setPadding(dp(14), 0, dp(14), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    step = progress
                    updateReadouts()
                    requestRender()
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        segArea = makeSegment("Area avg") { setMethod(Method.AREA) }
        segNearest = makeSegment("Nearest") { setMethod(Method.NEAREST) }
        resetBtn = makeButton("Reset").apply { setOnClickListener { resetAll() } }
        saveActualBtn = makeButton("Save actual").apply {
            setOnClickListener { startSave(enlarged = false) }
        }
        saveZoomBtn = makeButton("Save zoom").apply {
            setOnClickListener { startSave(enlarged = true) }
        }
        val controlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val h = dp(36)
            addView(segArea, lp(0, h, 1.1f).apply { rightMargin = dp(3) })
            addView(segNearest, lp(0, h, 1.0f).apply { rightMargin = dp(10) })
            addView(resetBtn, lp(0, h, 0.8f).apply { rightMargin = dp(3) })
            addView(saveActualBtn, lp(0, h, 1.3f).apply { rightMargin = dp(3) })
            addView(saveZoomBtn, lp(0, h, 1.2f))
        }

        val pinned = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cSurface)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(readoutRow, lp(matchParent, wrapContent))
            addView(seek, lp(matchParent, dp(40)).apply {
                leftMargin = -dp(14)
                rightMargin = -dp(14)
            })
            addView(controlRow, lp(matchParent, wrapContent).apply { topMargin = dp(2) })
        }
        val divider = View(this).apply { setBackgroundColor(cLine) }

        root.addView(topBar, lp(matchParent, wrapContent))
        root.addView(previews, lp(matchParent, 0, 1f))
        root.addView(divider, lp(matchParent, dp(1)))
        root.addView(pinned, lp(matchParent, wrapContent))
        setContentView(root)
    }

    /**
     * Picks whichever arrangement shows the photo larger: side by side for tall photos,
     * stacked for wide ones. Re-evaluated when an image loads and when the size changes.
     */
    private fun applyPreviewLayout() {
        val availW = previews.width - previews.paddingLeft - previews.paddingRight
        val availH = previews.height - previews.paddingTop - previews.paddingBottom
        if (availW <= 0 || availH <= 0) return
        val gap = dp(8)

        var sideBySide = true
        if (src != null) {
            val w = srcW.toDouble()
            val h = srcH.toDouble()
            val scaleSide = min(((availW - gap) / 2.0) / w, availH / h)
            val scaleStack = min(availW / w, ((availH - gap) / 2.0) / h)
            sideBySide = scaleSide >= scaleStack
        }

        previews.orientation = if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (sideBySide) {
            originalView.layoutParams = lp(0, matchParent, 1f).apply { rightMargin = gap / 2 }
            processedView.layoutParams = lp(0, matchParent, 1f).apply { leftMargin = gap / 2 }
        } else {
            originalView.layoutParams = lp(matchParent, 0, 1f).apply { bottomMargin = gap / 2 }
            processedView.layoutParams = lp(matchParent, 0, 1f).apply { topMargin = gap / 2 }
        }
    }

    private fun setControlsEnabled(on: Boolean) {
        seek.isEnabled = on && maxStep > 0
        for (v in listOf<View>(resetBtn, saveActualBtn, saveZoomBtn, segArea, segNearest)) {
            v.isEnabled = on
            v.alpha = if (on) 1f else 0.35f
        }
    }

    // =====================================================================
    // Open / save
    // =====================================================================

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /** Android photo picker on 13+ (includes Google Photos); chooser listing Gallery and Photos before that. */
    private fun openGallery() {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                val intent = Intent(MediaStore.ACTION_PICK_IMAGES).apply { type = "image/*" }
                startActivityForResult(intent, REQ_OPEN)
            } else {
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                }
                startActivityForResult(Intent.createChooser(intent, "Choose an image"), REQ_OPEN)
            }
        } catch (e: ActivityNotFoundException) {
            openFiles()
        }
    }

    /** Document picker: browse any storage, including Downloads and Drive. */
    private fun openFiles() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/jpeg", "image/png", "image/webp"))
        }
        try {
            startActivityForResult(intent, REQ_OPEN)
        } catch (e: ActivityNotFoundException) {
            toast("No file picker available")
        }
    }

    private fun startSave(enlarged: Boolean) {
        val bmp = current ?: return
        pendingSave = bmp
        pendingEnlarged = enlarged
        val suffix = if (enlarged) "_enlarged" else ""
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/png"
            putExtra(Intent.EXTRA_TITLE, "${imageName}_${bmp.width}x${bmp.height}$suffix.png")
        }
        startActivityForResult(intent, REQ_SAVE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_OPEN -> loadImage(uri)
            REQ_SAVE -> writePng(uri)
        }
    }

    private fun writePng(uri: Uri) {
        val bmp = pendingSave ?: return
        val enlarged = pendingEnlarged
        writer.execute {
            try {
                val out = if (enlarged) enlargeForExport(bmp) else bmp
                val stream = contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("Cannot write to that location")
                stream.use {
                    if (!out.compress(Bitmap.CompressFormat.PNG, 100, it)) {
                        throw IOException("PNG encoding failed")
                    }
                }
                ui.post { toast("Saved ${out.width} × ${out.height} PNG") }
            } catch (e: Exception) {
                ui.post { toast("Save failed: ${e.message}") }
            } catch (e: OutOfMemoryError) {
                ui.post { toast("Save failed: not enough memory") }
            }
        }
    }

    /** Integer nearest-neighbour enlargement so every pixel becomes an exact square. */
    private fun enlargeForExport(b: Bitmap): Bitmap {
        val factor = max(1, EXPORT_LONG_EDGE / max(b.width, b.height))
        if (factor == 1) return b
        return Bitmap.createScaledBitmap(b, b.width * factor, b.height * factor, false)
    }

    // =====================================================================
    // Loading the original
    // =====================================================================

    private fun loadImage(uri: Uri) {
        val token = ++loadToken
        processedView.caption = "LOADING…"
        loader.execute {
            try {
                val loaded = decode(uri)
                ui.post { if (token == loadToken) onLoaded(loaded) }
            } catch (e: OutOfMemoryError) {
                ui.post { toast("That image is too large for this device's memory") }
            } catch (e: Exception) {
                ui.post { toast("Could not open image: ${e.message}") }
            }
        }
    }

    private fun decode(uri: Uri): Loaded {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false // never rescale for screen density
        }
        val input = contentResolver.openInputStream(uri) ?: throw IOException("Cannot read file")
        var bmp = input.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IOException("Unsupported or corrupt image")

        // Apply the EXIF orientation so the image is upright. This is an exact
        // rotation or flip of whole pixels, not a resample.
        val orientation = try {
            contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        var transform = true
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> transform = false
        }
        if (transform) {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, false)
            if (rotated !== bmp) bmp.recycle()
            bmp = rotated
        }

        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        bmp.recycle()

        // A smaller copy used only to show the original on screen.
        val longest = max(w, h)
        val display = if (longest <= DISPLAY_LONG_EDGE) {
            Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        } else {
            val s = DISPLAY_LONG_EDGE.toDouble() / longest
            val dw = max(1, (w * s).roundToInt())
            val dh = max(1, (h * s).roundToInt())
            val small = Resampler.area(pixels, w, h, dw, dh) { false }!!
            Bitmap.createBitmap(small, dw, dh, Bitmap.Config.ARGB_8888)
        }

        return Loaded(pixels, w, h, display, displayName(uri))
    }

    private fun displayName(uri: Uri): String {
        val name: String? = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: Exception) {
            null
        }
        val base = (name ?: "image").substringBeforeLast('.')
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
        return if (base.isEmpty()) "image" else base
    }

    private fun onLoaded(l: Loaded) {
        generation.incrementAndGet()
        cache.evictAll()
        src = l.pixels
        srcW = l.w
        srcH = l.h
        imageName = l.name
        maxStep = Resampler.maxStep(l.w, l.h)
        step = 0
        current = null
        processedView.bitmap = null
        originalView.bitmap = l.display
        originalView.caption = "ORIGINAL ${l.w} × ${l.h}"
        descView.visibility = View.GONE
        seek.max = maxStep
        seek.progress = 0
        setControlsEnabled(true)
        applyPreviewLayout()
        updateReadouts()
        requestRender()
    }

    private fun resetAll() {
        if (src == null) return
        step = 0
        method = Method.AREA
        seek.progress = 0
        paintSegments()
        updateReadouts()
        requestRender()
    }

    // =====================================================================
    // Processing. Always from the original pixels, never from a reduced image.
    // =====================================================================

    private fun requestRender() {
        val pixels = src ?: return
        val w = srcW
        val h = srcH
        val k = step
        val m = method
        val ow = Resampler.dim(w, k)
        val oh = Resampler.dim(h, k)
        val key = m.ordinal * 64 + k

        val gen = generation.incrementAndGet() // invalidates any render still running
        val cached = cache.get(key)
        if (cached != null) {
            showProcessed(cached)
            return
        }

        worker.execute {
            if (gen != generation.get()) return@execute
            val stillCurrent = { gen != generation.get() }
            val out = when (m) {
                Method.AREA -> Resampler.area(pixels, w, h, ow, oh, stillCurrent)
                Method.NEAREST -> Resampler.nearest(pixels, w, h, ow, oh, stillCurrent)
            } ?: return@execute
            val bmp = Bitmap.createBitmap(out, ow, oh, Bitmap.Config.ARGB_8888)
            ui.post {
                if (gen == generation.get()) {
                    if (k != 0) cache.put(key, bmp)
                    showProcessed(bmp)
                }
            }
        }
    }

    private fun showProcessed(bmp: Bitmap) {
        current = bmp
        processedView.bitmap = bmp
    }

    private fun fmtRatio(r: Double): String =
        if (abs(r - r.roundToInt()) < 0.005) intFmt.format(r.roundToInt().toLong())
        else String.format(Locale.US, "%.1f", r)

    private fun updateReadouts() {
        if (src == null) {
            resText.text = "— × —"
            infoText.text = ""
            processedView.caption = "PROCESSED"
            return
        }
        val ow = Resampler.dim(srcW, step)
        val oh = Resampler.dim(srcH, step)
        val pixels = ow.toLong() * oh
        val ratio = (srcW.toLong() * srcH).toDouble() / pixels
        resText.text = "$ow × $oh"
        infoText.text = "STEP $step/$maxStep  ·  ${intFmt.format(pixels)} px\n" +
            "÷${intFmt.format(1L shl step)} side  ·  ÷${fmtRatio(ratio)} px"
        val methodName = if (method == Method.AREA) "AREA AVERAGING" else "NEAREST NEIGHBOUR"
        processedView.caption = "PROCESSED $ow × $oh\n$methodName"
    }

    companion object {
        private const val REQ_OPEN = 1
        private const val REQ_SAVE = 2
        private const val DISPLAY_LONG_EDGE = 1600
        private const val EXPORT_LONG_EDGE = 2048
    }
}
