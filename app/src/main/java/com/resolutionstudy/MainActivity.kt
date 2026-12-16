package com.resolutionstudy

import android.app.Activity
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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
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
    private lateinit var scroll: ScrollView
    private lateinit var header: LinearLayout
    private lateinit var previews: LinearLayout
    private lateinit var originalPanel: LinearLayout
    private lateinit var processedPanel: LinearLayout
    private lateinit var originalView: PixelView
    private lateinit var processedView: PixelView
    private lateinit var originalCaption: TextView
    private lateinit var processedCaption: TextView
    private lateinit var secondary: LinearLayout
    private lateinit var resText: TextView
    private lateinit var seek: SeekBar
    private lateinit var pixelsVal: TextView
    private lateinit var reductionVal: TextView
    private lateinit var stepVal: TextView
    private lateinit var methodGroup: RadioGroup
    private lateinit var radioArea: RadioButton
    private lateinit var radioNearest: RadioButton
    private lateinit var openBtn: Button
    private lateinit var resetBtn: Button
    private lateinit var saveActualBtn: Button
    private lateinit var saveEnlargedBtn: Button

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
        updateReadouts()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
        loader.shutdownNow()
        writer.shutdownNow()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scroll.post { sizePreviews() }
    }

    // =====================================================================
    // UI construction
    // =====================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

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

    private fun makeButton(text: String): Button = Button(this).apply {
        this.text = text
        setAllCaps(false)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(cText)
        typeface = Typeface.MONOSPACE
        minWidth = 0
        minHeight = 0
        minimumWidth = 0
        minimumHeight = dp(44)
        setPadding(dp(6), dp(4), dp(6), dp(4))
        stateListAnimator = null
        val shape = GradientDrawable().apply {
            setColor(cSurface)
            setStroke(dp(1), cLine)
            cornerRadius = dp(4).toFloat()
        }
        background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), shape, null)
    }

    private fun statCell(title: String): Pair<LinearLayout, TextView> {
        val value = label("—", 13f, cText)
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 10f, cMuted, spacing = 0.12f))
            addView(value)
        }
        return cell to value
    }

    private fun panel(caption: TextView, view: PixelView): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(caption, LinearLayout.LayoutParams(matchParent, wrapContent).apply {
                bottomMargin = dp(6)
            })
            addView(view, LinearLayout.LayoutParams(matchParent, dp(160)))
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
            fitsSystemWindows = true
        }

        // ---- header ----
        header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("RESOLUTION STUDY", 18f, cText, bold = true, spacing = 0.18f))
            addView(
                label(
                    "An investigation into the limits of photographic information.",
                    12f, cMuted, mono = false
                ).apply { setPadding(0, dp(2), 0, 0) }
            )
        }

        // ---- previews ----
        originalView = PixelView(this).apply {
            smoothDownscale = true
            placeholder = "Tap to open an image\nJPEG · PNG · WebP"
            minimumHeight = dp(100)
            setOnClickListener { if (src == null) openPicker() }
        }
        processedView = PixelView(this).apply { minimumHeight = dp(100) }
        originalCaption = label("ORIGINAL", 11f, cMuted, spacing = 0.12f)
        processedCaption = label("PROCESSED", 11f, cMuted, spacing = 0.12f)
        originalPanel = panel(originalCaption, originalView)
        processedPanel = panel(processedCaption, processedView)
        previews = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(14))
            addView(originalPanel, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(processedPanel, LinearLayout.LayoutParams(matchParent, wrapContent))
        }

        // ---- method selector + buttons (scrolls with the previews) ----
        radioArea = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Area averaging"
            setTextColor(cText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            buttonTintList = ColorStateList.valueOf(cText)
        }
        radioNearest = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Nearest neighbour"
            setTextColor(cText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            buttonTintList = ColorStateList.valueOf(cText)
        }
        methodGroup = RadioGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(radioArea, RadioGroup.LayoutParams(0, wrapContent, 1f))
            addView(radioNearest, RadioGroup.LayoutParams(0, wrapContent, 1f))
            check(radioArea.id)
            setOnCheckedChangeListener { _, checkedId ->
                method = if (checkedId == radioNearest.id) Method.NEAREST else Method.AREA
                updateReadouts()
                requestRender()
            }
        }

        openBtn = makeButton("Open image").apply { setOnClickListener { openPicker() } }
        resetBtn = makeButton("Reset").apply { setOnClickListener { resetAll() } }
        saveActualBtn = makeButton("Save actual resolution").apply {
            setOnClickListener { startSave(enlarged = false) }
        }
        saveEnlargedBtn = makeButton("Save enlarged preview").apply {
            setOnClickListener { startSave(enlarged = true) }
        }

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(openBtn, LinearLayout.LayoutParams(0, wrapContent, 1f).apply { rightMargin = dp(4) })
            addView(resetBtn, LinearLayout.LayoutParams(0, wrapContent, 1f).apply { leftMargin = dp(4) })
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(saveActualBtn, LinearLayout.LayoutParams(0, wrapContent, 1f).apply { rightMargin = dp(4) })
            addView(saveEnlargedBtn, LinearLayout.LayoutParams(0, wrapContent, 1f).apply { leftMargin = dp(4) })
        }
        secondary = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("METHOD", 10f, cMuted, spacing = 0.12f))
            addView(methodGroup, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(row1, LinearLayout.LayoutParams(matchParent, wrapContent).apply { topMargin = dp(8) })
            addView(row2, LinearLayout.LayoutParams(matchParent, wrapContent).apply { topMargin = dp(8) })
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
            addView(header, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(previews, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(secondary, LinearLayout.LayoutParams(matchParent, wrapContent))
        }
        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(matchParent, wrapContent))
            addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
                if ((b - t) != (oldB - oldT) || (r - l) != (oldR - oldL)) {
                    post { sizePreviews() }
                }
            }
        }

        // ---- pinned bottom panel: resolution, slider, stats ----
        resText = label("— × —", 28f, cText, bold = true)

        seek = SeekBar(this).apply {
            max = 0
            progress = 0
            isEnabled = false
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(cText)
                setSize(dp(28), dp(28))
            }
            progressTintList = ColorStateList.valueOf(cText)
            progressBackgroundTintList = ColorStateList.valueOf(cLine)
            tickMark = GradientDrawable().apply {
                setColor(cMuted)
                setSize(dp(2), dp(10))
            }
            splitTrack = false
            setPadding(dp(16), 0, dp(16), 0)
            minimumHeight = dp(48)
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

        val (pixelsCell, pv) = statCell("PIXELS")
        val (reductionCell, rv) = statCell("REDUCTION")
        val (stepCell, sv) = statCell("STEP")
        pixelsVal = pv
        reductionVal = rv
        stepVal = sv
        val stats = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(pixelsCell, LinearLayout.LayoutParams(0, wrapContent, 1f))
            addView(reductionCell, LinearLayout.LayoutParams(0, wrapContent, 1.7f))
            addView(stepCell, LinearLayout.LayoutParams(0, wrapContent, 0.8f))
        }

        val pinned = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cSurface)
            setPadding(dp(16), dp(10), dp(16), dp(12))
            addView(resText, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(seek, LinearLayout.LayoutParams(matchParent, wrapContent).apply {
                leftMargin = -dp(16)
                rightMargin = -dp(16)
            })
            addView(stats, LinearLayout.LayoutParams(matchParent, wrapContent))
        }
        val divider = View(this).apply { setBackgroundColor(cLine) }

        root.addView(scroll, LinearLayout.LayoutParams(matchParent, 0, 1f))
        root.addView(divider, LinearLayout.LayoutParams(matchParent, dp(1)))
        root.addView(pinned, LinearLayout.LayoutParams(matchParent, wrapContent))
        setContentView(root)
    }

    /**
     * Sizes the two previews so that, on a phone, both are visible at once with the
     * slider pinned below them. Stacked in portrait, side by side in landscape.
     */
    private fun sizePreviews() {
        if (scroll.height == 0 || scroll.width == 0) return
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val gutter = dp(16)
        val width = scroll.width - 2 * gutter
        val caption = dp(22)
        val previewsPadding = dp(28)
        val available = scroll.height - dp(28) - header.height - secondary.height - previewsPadding

        val viewHeight = if (landscape) {
            min(max(available - caption, dp(120)), width / 2)
        } else {
            min(max(available / 2 - caption, dp(120)), width)
        }

        previews.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val panels = listOf(originalPanel, processedPanel)
        for ((index, p) in panels.withIndex()) {
            val lp = LinearLayout.LayoutParams(
                if (landscape) 0 else matchParent,
                wrapContent,
                if (landscape) 1f else 0f
            )
            if (landscape) {
                if (index == 0) lp.rightMargin = dp(8) else lp.leftMargin = dp(8)
            } else {
                if (index == 0) lp.bottomMargin = dp(10)
            }
            p.layoutParams = lp
            val view = p.getChildAt(1)
            val vlp = view.layoutParams as LinearLayout.LayoutParams
            vlp.width = matchParent
            vlp.height = viewHeight
            view.layoutParams = vlp
        }
    }

    private fun setControlsEnabled(on: Boolean) {
        seek.isEnabled = on && maxStep > 0
        for (b in listOf(resetBtn, saveActualBtn, saveEnlargedBtn)) {
            b.isEnabled = on
            b.alpha = if (on) 1f else 0.35f
        }
        radioArea.isEnabled = on
        radioNearest.isEnabled = on
    }

    // =====================================================================
    // Open / save
    // =====================================================================

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun openPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/jpeg", "image/png", "image/webp"))
        }
        startActivityForResult(intent, REQ_OPEN)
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
        processedCaption.text = "LOADING…"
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
        originalCaption.text = "ORIGINAL  ${l.w} × ${l.h}"
        seek.max = maxStep
        seek.progress = 0
        openBtn.text = "New image"
        setControlsEnabled(true)
        updateReadouts()
        requestRender()
    }

    private fun resetAll() {
        if (src == null) return
        step = 0
        seek.progress = 0
        if (method != Method.AREA) {
            methodGroup.check(radioArea.id)
        } else {
            updateReadouts()
            requestRender()
        }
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
            pixelsVal.text = "—"
            reductionVal.text = "—"
            stepVal.text = "—"
            processedCaption.text = "PROCESSED"
            return
        }
        val ow = Resampler.dim(srcW, step)
        val oh = Resampler.dim(srcH, step)
        val pixels = ow.toLong() * oh
        val ratio = (srcW.toLong() * srcH).toDouble() / pixels
        resText.text = "$ow × $oh"
        pixelsVal.text = intFmt.format(pixels)
        reductionVal.text = "÷${intFmt.format(1L shl step)}  (÷${fmtRatio(ratio)} px)"
        stepVal.text = "$step / $maxStep"
        val name = if (method == Method.AREA) "AREA AVERAGING" else "NEAREST NEIGHBOUR"
        processedCaption.text = "PROCESSED  $ow × $oh  ·  $name"
    }

    companion object {
        private const val REQ_OPEN = 1
        private const val REQ_SAVE = 2
        private const val DISPLAY_LONG_EDGE = 1600
        private const val EXPORT_LONG_EDGE = 2048
    }
}
