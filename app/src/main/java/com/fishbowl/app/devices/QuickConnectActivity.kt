package com.fishbowl.app.devices

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Size
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.fishbowl.app.R
import com.fishbowl.app.jellyfin.JellyfinApiClient
import com.fishbowl.app.jellyfin.QuickConnectHelper
import com.fishbowl.app.ui.UiStyle
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-black OLED Connect Device screen with multi-mode CameraX + bundled ML Kit scanning:
 * - Reads 6-digit Quick Connect numbers directly from a TV/monitor screen (3-frame consensus OCR).
 * - Also scans Jellyfin Quick Connect QR codes simultaneously (never opens arbitrary URLs).
 * - Auto-zooms smoothly toward small distant codes/QR targets, plus manual pinch-to-zoom
 *   and a precision zoom slider (1.0x up to hardware max capped at 6.0x).
 * - Keeps manual code entry underneath and verifies real connection via `GET /Sessions`.
 *
 * Never persists or logs Quick Connect codes, OCR/QR payloads, or API tokens.
 */
class QuickConnectActivity : AppCompatActivity() {

    companion object {
        private const val SESSION_POLL_ATTEMPTS = 8
        private const val SESSION_POLL_INTERVAL_MS = 1000L
        private const val MAX_API_RETRY_ATTEMPTS = 2
        private const val API_RETRY_DELAY_MS = 900L
        private const val MAX_CAMERA_AUTO_RESCANS = 2
        private const val AUTO_RESCAN_DELAY_MS = 1600L
        private const val RETURN_HOME_DELAY_MS = 900L
        private const val AUTO_ZOOM_COOLDOWN_MS = 1200L
        private const val ZOOM_SETTLE_IGNORE_MS = 320L
        private const val AUTO_ZOOM_HUNT_IDLE_MS = 2800L
        private const val AUTO_ZOOM_MAX_CAP = 3.6f
        private const val INVALID_QR_DEBOUNCE_MS = 2000L
        private const val MAX_MANUAL_ZOOM_CAP = 6.0f
        private const val SLIDER_MAX_STEPS = 100
        private const val BRACKET_LEFT = 0.14f
        private const val BRACKET_RIGHT = 0.86f
        private const val BRACKET_TOP = 0.24f
        private const val BRACKET_BOTTOM = 0.76f
        private const val CROP_MARGIN_X = 0.04f
        private const val CROP_MARGIN_Y = 0.05f

        @JvmStatic
        fun createIntent(context: Context): Intent {
            return Intent(context, QuickConnectActivity::class.java)
        }
    }

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-quick-connect").apply { isDaemon = true }
    }
    private val analyzerExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-qc-scan").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isSubmitting = AtomicBoolean(false)
    private val scanLocked = AtomicBoolean(false)
    private val submissionSeq = AtomicInteger(0)
    private val consensusTracker = QuickConnectCodeExtractor.CodeConsensusTracker(
        requiredVotes = 3,
        windowMs = 3500L,
        exactRequiredVotes = 2
    )
    private val consensusLock = Any()

    private var textRecognizer: TextRecognizer? = null
    private var barcodeScanner: BarcodeScanner? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var activeCamera: Camera? = null
    private var activeAnalysis: ImageAnalysis? = null
    private val cameraStopped = AtomicBoolean(true)

    @Volatile private var currentZoomRatio = 1.0f
    @Volatile private var minZoomRatio = 1.0f
    @Volatile private var maxZoomRatio = 4.0f
    @Volatile private var autoZoomEnabled = true
    @Volatile private var lastAutoZoomMs = 0L
    @Volatile private var zoomSettleUntilMs = 0L
    @Volatile private var lastZoomHintSeenMs = 0L
    @Volatile private var lastConsensusVotes = 0
    @Volatile private var lastInvalidQrNoticeMs = 0L
    @Volatile private var previewWidthPx = 0
    @Volatile private var previewHeightPx = 0
    private var cameraAutoRescanCount = 0
    private var cameraRequested = false
    private var viewfinderBrackets: ViewfinderBracketsView? = null
    private val autoZoomHuntRunnable = object : Runnable {
        override fun run() {
            if (destroyed || isFinishing || isDestroyed || !autoZoomEnabled || scanLocked.get() || isSubmitting.get()) {
                return
            }
            val cam = activeCamera
            if (cam != null && maxZoomRatio > minZoomRatio + 0.15f) {
                val now = System.currentTimeMillis()
                val idleMs = now - lastZoomHintSeenMs
                if (lastConsensusVotes == 0 && idleMs >= AUTO_ZOOM_HUNT_IDLE_MS && now - lastAutoZoomMs >= AUTO_ZOOM_HUNT_IDLE_MS) {
                    val autoCap = minOf(maxZoomRatio, 3.0f)
                    val nextZoom = QuickConnectCodeExtractor.nextGentleHuntZoomRatio(currentZoomRatio, minZoomRatio, autoCap)
                    if (kotlin.math.abs(nextZoom - currentZoomRatio) >= 0.15f) {
                        lastAutoZoomMs = now
                        zoomSettleUntilMs = now + ZOOM_SETTLE_IGNORE_MS
                        applyZoomRatio(nextZoom, fromUser = false, camera = cam)
                        triggerCenterAutofocus(cam)
                        scanStatusText?.text = String.format(Locale.US, "Auto-zoom searching (%.1fX)...", nextZoom)
                        scanStatusText?.setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                    }
                }
            }
            mainHandler.postDelayed(this, 600L)
        }
    }
    private val autoRescanRunnable = Runnable {
        if (!destroyed && !isFinishing && !isDestroyed && !isSubmitting.get() && hasCameraPermission()) {
            scanLocked.set(false)
            synchronized(consensusLock) { consensusTracker.reset() }
            lastConsensusVotes = 0
            lastAutoZoomMs = 0L
            zoomSettleUntilMs = 0L
            lastZoomHintSeenMs = System.currentTimeMillis()
            viewfinderBrackets?.setHighlight(false)
            codeInput?.setText("")
            startCameraIfReady()
        }
    }
    private var updatingSliderProgrammatically = false
    private var scaleDetector: ScaleGestureDetector? = null

    @Volatile
    private var destroyed = false

    private var accountHintText: TextView? = null
    private var previewView: PreviewView? = null
    private var scannerPlaceholder: LinearLayout? = null
    private var scannerPlaceholderTitle: TextView? = null
    private var scannerPlaceholderSub: TextView? = null
    private var btnScannerPermission: Button? = null
    private var zoomControlsRow: LinearLayout? = null
    private var zoomSeekBar: SeekBar? = null
    private var zoomValueText: TextView? = null
    private var autoZoomToggle: TextView? = null
    private var scanStatusText: TextView? = null

    private var codeInput: EditText? = null
    private var btnAuthorize: Button? = null
    private var progressBar: ProgressBar? = null
    private var statusContainer: LinearLayout? = null
    private var statusTitleText: TextView? = null
    private var statusMessageText: TextView? = null
    private var btnReset: Button? = null
    private var devicesListContainer: LinearLayout? = null
    private var devicesMetaText: TextView? = null
    private val sessionsExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fishbowl-qc-devices").apply { isDaemon = true }
    }
    private val devicesPollRunnable = object : Runnable {
        override fun run() {
            if (destroyed || isFinishing || isDestroyed) return
            refreshConnectedDevices()
            mainHandler.postDelayed(this, 10_000L)
        }
    }

    private var currentState: QuickConnectHelper.State = QuickConnectHelper.State.IDLE

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCameraIfReady()
            } else {
                showCameraPermissionDenied()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        super.onCreate(savedInstanceState)
        setupSystemBars()
        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val qrOptions = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        barcodeScanner = BarcodeScanning.getClient(qrOptions)
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val cam = activeCamera ?: return false
                val target = (currentZoomRatio * detector.scaleFactor).coerceIn(minZoomRatio, maxZoomRatio)
                setAutoZoomActive(false)
                applyZoomRatio(target, fromUser = true, camera = cam)
                return true
            }
        })

        setContentView(buildView())
        loadActiveAccountHint()

        if (hasCameraPermission()) {
            cameraRequested = true
            startCameraIfReady()
        }
    }

    override fun onStart() {
        super.onStart()
        if (cameraRequested && hasCameraPermission() && !scanLocked.get() && !isSubmitting.get()) {
            startCameraIfReady()
        }
        mainHandler.removeCallbacks(devicesPollRunnable)
        mainHandler.post(devicesPollRunnable)
    }

    override fun onStop() {
        mainHandler.removeCallbacks(devicesPollRunnable)
        mainHandler.removeCallbacks(autoRescanRunnable)
        stopCamera()
        super.onStop()
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        stopCamera()
        runCatching { textRecognizer?.close() }
        runCatching { barcodeScanner?.close() }
        textRecognizer = null
        barcodeScanner = null
        analyzerExecutor.shutdownNow()
        sessionsExecutor.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun setupSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = false
        insetsController.isAppearanceLightNavigationBars = false
        window.statusBarColor = UiStyle.COLOR_BG
        window.navigationBarColor = UiStyle.COLOR_BG
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildView(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
        }

        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val nb = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(0, sb.top, 0, maxOf(nb.bottom, ime.bottom))
            insets
        }

        outer.addView(buildHeaderBar())

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            setBackgroundColor(UiStyle.COLOR_BG)
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(28))
        }

        content.addView(TextView(this).apply {
            text = "Point at the number or QR code on your TV, or enter it below."
            textSize = 13f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
        })

        accountHintText = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        content.addView(accountHintText)

        // Compact live multi-mode camera frame (OCR digits + QR code)
        val scannerFrame = FrameLayout(this).apply {
            background = UiStyle.borderedRoundedDrawable(0xFF09090B.toInt(), UiStyle.borderColor(), dp(1), dp(14))
            clipToOutline = true
        }

        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
                previewWidthPx = right - left
                previewHeightPx = bottom - top
            }
            setOnTouchListener { view, event ->
                val scaled = scaleDetector?.onTouchEvent(event) ?: false
                if (event.action == MotionEvent.ACTION_UP && scaleDetector?.isInProgress != true) {
                    val cam = activeCamera
                    if (cam != null) {
                        val point = meteringPointFactory.createPoint(event.x, event.y)
                        val action = FocusMeteringAction.Builder(
                            point,
                            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                        runCatching { cam.cameraControl.startFocusAndMetering(action) }
                        view.performClick()
                    }
                }
                scaled || true
            }
        }
        scannerFrame.addView(previewView, FrameLayout.LayoutParams(-1, -1))
        viewfinderBrackets = ViewfinderBracketsView(this)
        scannerFrame.addView(viewfinderBrackets, FrameLayout.LayoutParams(-1, -1))

        // Permission / idle placeholder overlay inside the scanner frame
        scannerPlaceholder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF09090B.toInt())
            setPadding(dp(24), dp(18), dp(24), dp(18))

            scannerPlaceholderTitle = TextView(this@QuickConnectActivity).apply {
                text = "NUMBER & QR SCANNER"
                textSize = 11f
                letterSpacing = 0.1f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
            addView(scannerPlaceholderTitle)

            scannerPlaceholderSub = TextView(this@QuickConnectActivity).apply {
                text = "Detects Quick Connect numbers or QR codes from your screen."
                textSize = 12f
                setTextColor(UiStyle.COLOR_MUTED_TEXT)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(14))
            }
            addView(scannerPlaceholderSub)

            btnScannerPermission = Button(this@QuickConnectActivity).apply {
                UiStyle.stylePrimaryButton(this@QuickConnectActivity, this, "SCAN SCREEN")
                setOnClickListener { requestOrOpenCamera() }
            }
            addView(btnScannerPermission, LinearLayout.LayoutParams(dp(170), dp(40)))
        }
        scannerFrame.addView(scannerPlaceholder, FrameLayout.LayoutParams(-1, -1))

        content.addView(scannerFrame, LinearLayout.LayoutParams(-1, dp(232)).apply {
            topMargin = dp(12)
        })

        // Sleek monochrome zoom bar (manual slider + AUTO toggle)
        zoomControlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(8), dp(2), 0)

            zoomValueText = TextView(this@QuickConnectActivity).apply {
                text = "1.0X"
                textSize = 10.5f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }
            addView(zoomValueText, LinearLayout.LayoutParams(dp(38), -2))

            zoomSeekBar = SeekBar(this@QuickConnectActivity).apply {
                max = SLIDER_MAX_STEPS
                progress = 0
                progressTintList = ColorStateList.valueOf(Color.WHITE)
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                progressBackgroundTintList = ColorStateList.valueOf(0xFF27272A.toInt())
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser || updatingSliderProgrammatically) return
                        val frac = progress / SLIDER_MAX_STEPS.toFloat()
                        val target = minZoomRatio + frac * (maxZoomRatio - minZoomRatio)
                        setAutoZoomActive(false)
                        applyZoomRatio(target, fromUser = true)
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {
                        setAutoZoomActive(false)
                    }

                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            addView(zoomSeekBar, LinearLayout.LayoutParams(0, -2, 1.0f))

            autoZoomToggle = TextView(this@QuickConnectActivity).apply {
                text = "AUTO"
                textSize = 9.5f
                letterSpacing = 0.08f
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = UiStyle.borderedRoundedDrawable(0xFF1C1C20.toInt(), Color.WHITE, dp(1), dp(6))
                setOnClickListener {
                    setAutoZoomActive(!autoZoomEnabled)
                    if (autoZoomEnabled) {
                        lastZoomHintSeenMs = System.currentTimeMillis()
                        lastAutoZoomMs = 0L
                        lastConsensusVotes = 0
                        applyZoomRatio(minZoomRatio, fromUser = false)
                        startAutoZoomHunt()
                    } else {
                        mainHandler.removeCallbacks(autoZoomHuntRunnable)
                    }
                }
            }
            addView(autoZoomToggle, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
        }
        content.addView(zoomControlsRow)

        scanStatusText = TextView(this).apply {
            text = "Camera ready when you tap Scan Screen."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        content.addView(scanStatusText)

        content.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
                topMargin = dp(16)
                bottomMargin = dp(14)
            }
        })

        content.addView(TextView(this).apply {
            text = "MANUAL CODE"
            textSize = 10.5f
            letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
            setPadding(0, 0, 0, dp(8))
        })

        codeInput = EditText(this).apply {
            hint = "Enter code"
            setHintTextColor(UiStyle.COLOR_MUTED_TEXT)
            setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
            textSize = 22f
            letterSpacing = 0.2f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                dp(1),
                dp(10)
            )
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submitCode(codeInput?.text?.toString().orEmpty(), fromScanner = false)
                    true
                } else {
                    false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (!isSubmitting.get() && isErrorState(currentState)) {
                        showIdle()
                    }
                }
            })
        }
        content.addView(codeInput, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(12)
        })

        btnAuthorize = Button(this).apply {
            UiStyle.stylePrimaryButton(this@QuickConnectActivity, this, "AUTHORIZE")
            setOnClickListener { submitCode(codeInput?.text?.toString().orEmpty(), fromScanner = false) }
        }
        content.addView(btnAuthorize, LinearLayout.LayoutParams(-1, dp(46)))

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
            visibility = View.GONE
        }
        content.addView(progressBar, LinearLayout.LayoutParams(-1, dp(4)).apply {
            topMargin = dp(12)
        })

        statusContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(16), 0, 0)
        }
        statusContainer?.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
                bottomMargin = dp(14)
            }
        })
        statusTitleText = TextView(this).apply {
            textSize = 11f
            letterSpacing = 0.1f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        statusContainer?.addView(statusTitleText)

        statusMessageText = TextView(this).apply {
            textSize = 13f
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(0, dp(6), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1.15f)
        }
        statusContainer?.addView(statusMessageText)

        btnReset = Button(this).apply {
            UiStyle.styleSecondaryButton(this@QuickConnectActivity, this, "SCAN AGAIN")
            visibility = View.GONE
            setOnClickListener { resetForNextScan() }
        }
        statusContainer?.addView(btnReset, LinearLayout.LayoutParams(-1, dp(40)).apply {
            topMargin = dp(16)
        })

        content.addView(statusContainer)

        content.addView(buildConnectedDevicesSection())
        scroll.addView(content)
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1.0f))
        return outer
    }

    private fun buildConnectedDevicesSection(): View {
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) }
        }
        section.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { bottomMargin = dp(14) }
        })

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        headerRow.addView(TextView(this).apply {
            text = "CONNECTED DEVICES"
            textSize = 10.5f
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(UiStyle.COLOR_MUTED_TEXT)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        devicesMetaText = TextView(this).apply {
            text = "REFRESH"
            textSize = 9.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            setPadding(dp(8), dp(2), 0, dp(2))
            setOnClickListener { refreshConnectedDevices() }
        }
        headerRow.addView(devicesMetaText)
        section.addView(headerRow)

        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        devicesListContainer = listContainer
        section.addView(listContainer)
        return section
    }

    private fun refreshConnectedDevices() {
        val ctx = applicationContext
        sessionsExecutor.execute {
            val res = runCatching { JellyfinApiClient.getSessions(ctx) }.getOrNull()
            if (destroyed || isFinishing || isDestroyed) return@execute
            mainHandler.post {
                if (destroyed || isFinishing || isDestroyed) return@post
                val container = devicesListContainer ?: return@post
                container.removeAllViews()
                if (res == null || !res.success || res.data == null) {
                    devicesMetaText?.text = "OFFLINE"
                    container.addView(TextView(this).apply {
                        text = "Start Jellyfin to view connected devices."
                        textSize = 11.5f
                        setTextColor(UiStyle.COLOR_MUTED_TEXT)
                        setPadding(0, dp(6), 0, dp(4))
                    })
                    return@post
                }
                val deduped = DeviceCapabilityAnalyzer.deduplicateSessions(res.data)
                devicesMetaText?.text = if (deduped.isEmpty()) "0 · REFRESH" else "${deduped.size} · REFRESH"
                if (deduped.isEmpty()) {
                    container.addView(TextView(this).apply {
                        text = "No devices connected yet."
                        textSize = 11.5f
                        setTextColor(UiStyle.COLOR_MUTED_TEXT)
                        setPadding(0, dp(6), 0, dp(4))
                    })
                    return@post
                }
                deduped.forEachIndexed { idx, session ->
                    if (idx > 0) container.addView(UiStyle.createHairlineDivider(this))
                    val pb = PlaybackSession.fromSession(session)
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(2), dp(9), dp(2), dp(9))
                        isClickable = true
                        isFocusable = true
                        UiStyle.rowRippleDrawable(this@QuickConnectActivity)?.let { background = it }
                        setOnClickListener {
                            runCatching { startActivity(DeviceDetailActivity.createIntent(this@QuickConnectActivity, session)) }
                        }
                    }
                    val statusColor = when {
                        !pb.hasActivePlayback -> PlaybackSession.COLOR_MUTED
                        pb.isPaused -> PlaybackSession.COLOR_TRANSCODING
                        else -> pb.overallMode.colorHex
                    }
                    val statusLabel = when {
                        !pb.hasActivePlayback -> "IDLE"
                        pb.isPaused -> "PAUSED"
                        else -> pb.overallMode.label.uppercase(Locale.ROOT)
                    }
                    val topLine = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    topLine.addView(TextView(this).apply {
                        text = pb.deviceName
                        textSize = 12.5f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setTextColor(UiStyle.COLOR_PRIMARY_TEXT)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, -2, 1.0f).apply { rightMargin = dp(8) })
                    topLine.addView(TextView(this).apply {
                        text = statusLabel
                        textSize = 9f
                        letterSpacing = 0.05f
                        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                        setTextColor(statusColor)
                    })
                    row.addView(topLine)

                    val meta = listOfNotNull(
                        pb.clientName.takeIf { it != "Unknown Client" },
                        pb.connectionType.takeIf { it != "Unknown" },
                        pb.ipAddress.takeIf { it != "Unknown" }
                    ).joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        row.addView(TextView(this).apply {
                            text = meta
                            textSize = 10f
                            typeface = Typeface.MONOSPACE
                            setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setPadding(0, dp(2), 0, 0)
                        })
                    }
                    if (pb.hasActivePlayback) {
                        row.addView(TextView(this).apply {
                            text = "${pb.mediaTitle} · ${pb.positionLabel} / ${pb.durationLabel}"
                            textSize = 10f
                            setTextColor(if (pb.isPaused) 0xFFF59E0B.toInt() else UiStyle.COLOR_MUTED_TEXT)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            setPadding(0, dp(2), 0, 0)
                        })
                    }
                    container.addView(row)
                }
            }
        }
    }

    private fun buildHeaderBar(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiStyle.COLOR_BG)
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val btnBack = ImageView(this).apply {
            setImageResource(R.drawable.ic_back)
            setColorFilter(UiStyle.COLOR_PRIMARY_TEXT)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(7), dp(7), dp(7))
            isClickable = true
            isFocusable = true
            background = UiStyle.borderedRoundedDrawable(
                UiStyle.COLOR_SURFACE_ELEVATED,
                UiStyle.borderColor(),
                dp(1),
                dp(10)
            )
            setOnClickListener { finish() }
        }
        row.addView(btnBack, LinearLayout.LayoutParams(dp(34), dp(34)).apply {
            rightMargin = dp(10)
        })

        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_fishbowl_logo)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        row.addView(logo, LinearLayout.LayoutParams(dp(24), dp(24)).apply {
            rightMargin = dp(10)
        })

        row.addView(TextView(this).apply {
            text = "CONNECT DEVICE"
            textSize = 13f
            letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(0, -2, 1.0f))

        wrap.addView(row)
        wrap.addView(UiStyle.createHairlineDivider(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
                topMargin = dp(10)
            }
        })
        return wrap
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestOrOpenCamera() {
        cameraRequested = true
        if (hasCameraPermission()) {
            startCameraIfReady()
            return
        }
        val shouldExplain = androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.CAMERA)
        val askedBefore = getPreferences(MODE_PRIVATE).getBoolean("qc_cam_asked", false)
        if (askedBefore && !shouldExplain) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            }
        } else {
            getPreferences(MODE_PRIVATE).edit().putBoolean("qc_cam_asked", true).apply()
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun showCameraPermissionDenied() {
        val permanentlyDenied = !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.CAMERA)
        scannerPlaceholder?.visibility = View.VISIBLE
        zoomControlsRow?.visibility = View.GONE
        scannerPlaceholderTitle?.text = "CAMERA PERMISSION NEEDED"
        scannerPlaceholderSub?.text = if (permanentlyDenied) {
            "Enable Camera in app settings to scan TV codes, or enter it below."
        } else {
            "Allow camera access to scan numbers or QR codes, or enter it below."
        }
        btnScannerPermission?.let { btn ->
            UiStyle.stylePrimaryButton(this, btn, if (permanentlyDenied) "OPEN SETTINGS" else "ALLOW CAMERA")
        }
        scanStatusText?.text = "Manual entry is ready below."
    }

    @Suppress("DEPRECATION")
    private fun startCameraIfReady() {
        if (destroyed || isFinishing || isDestroyed || !hasCameraPermission()) return
        previewView?.visibility = View.VISIBLE
        scannerPlaceholder?.visibility = View.GONE
        zoomControlsRow?.visibility = View.VISIBLE
        scanStatusText?.text = "Auto-detects numbers & QR · Pinch or slide to zoom."
        scanStatusText?.setTextColor(UiStyle.COLOR_MUTED_TEXT)

        val pv = previewView ?: return
        if (pv.width <= 0 || pv.height <= 0) {
            pv.post {
                if (!destroyed && !isFinishing && !isDestroyed && !scanLocked.get() && hasCameraPermission()) {
                    startCameraIfReady()
                }
            }
            return
        }
        previewWidthPx = pv.width
        previewHeightPx = pv.height
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            if (destroyed || isFinishing || isDestroyed || scanLocked.get()) return@addListener
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                val resolutionSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1920, 1080),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val previewSelector = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .build()

                val preview = Preview.Builder()
                    .setResolutionSelector(previewSelector)
                    .build()
                    .also { it.setSurfaceProvider(pv.surfaceProvider) }

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(analyzerExecutor, ::analyzeFrame) }
                activeAnalysis = analysis

                provider.unbindAll()
                val viewPort = pv.viewPort
                val cam = if (viewPort != null) {
                    val group = UseCaseGroup.Builder()
                        .setViewPort(viewPort)
                        .addUseCase(preview)
                        .addUseCase(analysis)
                        .build()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, group)
                } else {
                    provider.bindToLifecycle(
                        this,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis
                    )
                }
                activeCamera = cam
                cameraStopped.set(false)

                val zState = cam.cameraInfo.zoomState.value
                minZoomRatio = (zState?.minZoomRatio ?: 1.0f).coerceAtLeast(1.0f)
                maxZoomRatio = (zState?.maxZoomRatio ?: 4.0f).coerceIn(minZoomRatio, MAX_MANUAL_ZOOM_CAP)
                applyZoomRatio(currentZoomRatio.coerceIn(minZoomRatio, maxZoomRatio), fromUser = false, camera = cam)
                triggerCenterAutofocus(cam)
                lastZoomHintSeenMs = System.currentTimeMillis()
                zoomSettleUntilMs = 0L
                lastConsensusVotes = 0
                viewfinderBrackets?.setHighlight(false)
                startAutoZoomHunt()
            } catch (_: Throwable) {
                scannerPlaceholder?.visibility = View.VISIBLE
                zoomControlsRow?.visibility = View.GONE
                scannerPlaceholderTitle?.text = "CAMERA UNAVAILABLE"
                scannerPlaceholderSub?.text = "Could not open the camera. Enter the code manually below."
                btnScannerPermission?.visibility = View.GONE
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun setAutoZoomActive(enabled: Boolean) {
        autoZoomEnabled = enabled
        autoZoomToggle?.apply {
            setTextColor(if (enabled) Color.WHITE else UiStyle.COLOR_MUTED_TEXT)
            background = UiStyle.borderedRoundedDrawable(
                if (enabled) 0xFF1C1C20.toInt() else UiStyle.COLOR_BG,
                if (enabled) Color.WHITE else UiStyle.borderColor(),
                dp(1),
                dp(6)
            )
        }
        if (!enabled) {
            mainHandler.removeCallbacks(autoZoomHuntRunnable)
        }
    }

    private fun startAutoZoomHunt() {
        mainHandler.removeCallbacks(autoZoomHuntRunnable)
        if (autoZoomEnabled && !destroyed && !scanLocked.get() && !isSubmitting.get()) {
            mainHandler.postDelayed(autoZoomHuntRunnable, 600L)
        }
    }

    private fun triggerCenterAutofocus(cam: Camera) {
        val pv = previewView ?: return
        if (pv.width <= 0 || pv.height <= 0) return
        val point = pv.meteringPointFactory.createPoint(pv.width * 0.5f, pv.height * 0.5f)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).setAutoCancelDuration(2, TimeUnit.SECONDS).build()
        runCatching { cam.cameraControl.startFocusAndMetering(action) }
    }

    private fun applyZoomRatio(target: Float, fromUser: Boolean, camera: Camera? = activeCamera) {
        val clamped = target.coerceIn(minZoomRatio, maxZoomRatio)
        if (fromUser && kotlin.math.abs(clamped - currentZoomRatio) >= 0.05f) {
            zoomSettleUntilMs = System.currentTimeMillis() + ZOOM_SETTLE_IGNORE_MS
        }
        currentZoomRatio = clamped
        camera?.cameraControl?.setZoomRatio(clamped)
        zoomValueText?.text = String.format(Locale.US, "%.1fX", clamped)
        if (!fromUser) {
            val range = (maxZoomRatio - minZoomRatio).coerceAtLeast(0.01f)
            val progress = (((clamped - minZoomRatio) / range) * SLIDER_MAX_STEPS).toInt().coerceIn(0, SLIDER_MAX_STEPS)
            updatingSliderProgrammatically = true
            zoomSeekBar?.progress = progress
            updatingSliderProgrammatically = false
        }
    }

    private fun maybeAutoZoomForHint(hint: QuickConnectCodeExtractor.ZoomHint?) {
        if (!autoZoomEnabled || hint == null || scanLocked.get() || isSubmitting.get()) return
        val now = System.currentTimeMillis()
        lastZoomHintSeenMs = now
        if (lastConsensusVotes > 0) return
        if (now - lastAutoZoomMs < AUTO_ZOOM_COOLDOWN_MS) return

        val autoCap = minOf(maxZoomRatio, AUTO_ZOOM_MAX_CAP)
        val target: Float? = when (hint.kind) {
            QuickConnectCodeExtractor.ZoomHintKind.ANCHOR_TEXT -> QuickConnectCodeExtractor.computeAnchorZoomTarget(
                currentZoom = currentZoomRatio,
                anchorHeightRatioInView = hint.heightRatioInView,
                minZoom = minZoomRatio,
                maxZoom = autoCap
            )
            QuickConnectCodeExtractor.ZoomHintKind.QR -> QuickConnectCodeExtractor.computeProportionalZoomTarget(
                currentZoom = currentZoomRatio,
                heightRatioInView = hint.heightRatioInView,
                minZoom = minZoomRatio,
                maxZoom = autoCap,
                isQr = true
            )
            QuickConnectCodeExtractor.ZoomHintKind.CODE,
            QuickConnectCodeExtractor.ZoomHintKind.DIGIT_HINT -> QuickConnectCodeExtractor.computeProportionalZoomTarget(
                currentZoom = currentZoomRatio,
                heightRatioInView = hint.heightRatioInView,
                minZoom = minZoomRatio,
                maxZoom = autoCap,
                isQr = false
            )
        }
        if (target == null) return

        lastAutoZoomMs = now
        zoomSettleUntilMs = now + ZOOM_SETTLE_IGNORE_MS
        mainHandler.post {
            if (!destroyed && autoZoomEnabled && !scanLocked.get() && !isSubmitting.get()) {
                val cam = activeCamera ?: return@post
                val prevZoom = currentZoomRatio
                applyZoomRatio(target, fromUser = false, camera = cam)
                if (kotlin.math.abs(target - prevZoom) >= 0.25f) {
                    triggerCenterAutofocus(cam)
                }
                val label = if (target > prevZoom) "Auto-zooming" else "Refining zoom"
                scanStatusText?.text = String.format(Locale.US, "%s (%.1fX)...", label, target)
                scanStatusText?.setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
            }
        }
    }

    private fun stopCamera() {
        mainHandler.removeCallbacks(autoZoomHuntRunnable)
        if (!cameraStopped.compareAndSet(false, true)) return
        // Detach analyzer immediately (non-blocking) so no new frames enter ML Kit.
        val analysis = activeAnalysis
        activeAnalysis = null
        activeCamera = null
        runCatching { analysis?.clearAnalyzer() }
        val provider = cameraProvider
        if (provider != null) {
            // Unbind on next main-loop tick so any active lock callback returns smoothly without stalling UI.
            mainHandler.post {
                runCatching { provider.unbindAll() }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    private fun analyzeFrame(imageProxy: ImageProxy) {
        if (destroyed || scanLocked.get() || isSubmitting.get()) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        val recognizer = textRecognizer
        val qrScanner = barcodeScanner
        if (mediaImage == null || recognizer == null || qrScanner == null) {
            imageProxy.close()
            return
        }

        val nowStart = System.currentTimeMillis()
        if (nowStart < zoomSettleUntilMs) {
            imageProxy.close()
            return
        }

        val rotation = imageProxy.imageInfo.rotationDegrees
        val rawW = imageProxy.width
        val rawH = imageProxy.height
        val rotatedW = if (rotation == 90 || rotation == 270) rawH else rawW
        val rotatedH = if (rotation == 90 || rotation == 270) rawW else rawH
        val crop = imageProxy.cropRect
        val bounds = if (crop.width() in 1 until rawW || crop.height() in 1 until rawH) {
            QuickConnectCodeExtractor.computeVisibleBoundsFromCropRect(
                cropLeft = crop.left,
                cropTop = crop.top,
                cropRight = crop.right,
                cropBottom = crop.bottom,
                rawWidth = rawW,
                rawHeight = rawH,
                rotationDegrees = rotation
            )
        } else {
            QuickConnectCodeExtractor.computeVisibleBounds(
                viewWidth = previewWidthPx,
                viewHeight = previewHeightPx,
                frameWidth = rotatedW,
                frameHeight = rotatedH
            )
        }
        // Snapshot the centered bracket band from the Y (luminance) plane now so if pass-1 OCR
        // misses small/glary TV digits, pass-2 runs on a contrast-stretched, rainbow-free crop.
        val roiL = (bounds.leftFrac + (bounds.rightFrac - bounds.leftFrac) * (BRACKET_LEFT - CROP_MARGIN_X)).coerceIn(0f, 1f)
        val roiR = (bounds.leftFrac + (bounds.rightFrac - bounds.leftFrac) * (BRACKET_RIGHT + CROP_MARGIN_X)).coerceIn(roiL + 0.05f, 1f)
        val roiT = (bounds.topFrac + (bounds.bottomFrac - bounds.topFrac) * (BRACKET_TOP - CROP_MARGIN_Y)).coerceIn(0f, 1f)
        val roiB = (bounds.topFrac + (bounds.bottomFrac - bounds.topFrac) * (BRACKET_BOTTOM + CROP_MARGIN_Y)).coerceIn(roiT + 0.05f, 1f)
        val visibleCropHeightFrac = (roiB - roiT) / (bounds.bottomFrac - bounds.topFrac).coerceAtLeast(0.05f)
        val yCropBitmap = runCatching {
            extractContrastLuminanceCrop(imageProxy, roiL, roiT, roiR, roiB, rotation)
        }.getOrNull()

        val inputImage = InputImage.fromMediaImage(mediaImage, rotation)

        // Run QR detection first, then OCR sequentially on the same ImageProxy to avoid
        // concurrent YUV plane reads on strict OEM camera HALs; close strictly once at end.
        qrScanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                if (destroyed || scanLocked.get() || isSubmitting.get() || barcodes.isEmpty()) return@addOnSuccessListener

                var sawUnsupportedQr = false
                var bestQrHeightInView: Float? = null

                for (barcode in barcodes) {
                    val box = barcode.boundingBox
                    if (box != null && bounds.visibleHeightPx > 0f) {
                        val ratio = (box.height().toFloat() / bounds.visibleHeightPx).coerceIn(0.01f, 1.0f)
                        if (bestQrHeightInView == null || ratio > bestQrHeightInView) {
                            bestQrHeightInView = ratio
                        }
                    }
                    val extracted = QuickConnectCodeExtractor.extractCodeFromQr(barcode.rawValue)
                    if (extracted != null) {
                        if (scanLocked.compareAndSet(false, true)) {
                            mainHandler.post {
                                if (!destroyed && !isFinishing && !isDestroyed) {
                                    onCodeLockedFromCamera(extracted, sourceLabel = "QR")
                                }
                            }
                        }
                        return@addOnSuccessListener
                    } else if (!barcode.rawValue.isNullOrBlank()) {
                        sawUnsupportedQr = true
                    }
                }

                if (sawUnsupportedQr) {
                    lastZoomHintSeenMs = System.currentTimeMillis()
                    val now = System.currentTimeMillis()
                    if (now - lastInvalidQrNoticeMs >= INVALID_QR_DEBOUNCE_MS) {
                        lastInvalidQrNoticeMs = now
                        mainHandler.post {
                            if (!destroyed && !scanLocked.get() && !isSubmitting.get()) {
                                scanStatusText?.text = "Unsupported QR code. Scan a Jellyfin Quick Connect code."
                                scanStatusText?.setTextColor(0xFFF59E0B.toInt())
                            }
                        }
                    }
                } else if (bestQrHeightInView != null) {
                    maybeAutoZoomForHint(
                        QuickConnectCodeExtractor.ZoomHint(
                            QuickConnectCodeExtractor.ZoomHintKind.QR,
                            bestQrHeightInView
                        )
                    )
                }
            }
            .addOnCompleteListener {
                if (destroyed || scanLocked.get() || isSubmitting.get()) {
                    recycleQuietly(yCropBitmap)
                    imageProxy.close()
                    return@addOnCompleteListener
                }
                recognizer.process(inputImage)
                    .addOnSuccessListener { visionText ->
                        if (destroyed || scanLocked.get() || isSubmitting.get()) {
                            recycleQuietly(yCropBitmap)
                            return@addOnSuccessListener
                        }
                        val lines = collectOcrLines(visionText)
                        val candidate = QuickConnectCodeExtractor.extractBestCandidate(
                            lines = lines,
                            frameWidth = rotatedW,
                            frameHeight = rotatedH,
                            roiLeft = bounds.roiLeftFrac,
                            roiRight = bounds.roiRightFrac,
                            roiTop = bounds.roiTopFrac,
                            roiBottom = bounds.roiBottomFrac,
                            heightDenominatorPx = bounds.visibleHeightPx
                        )

                        // Fast path: pass-1 already found an exact 6-digit code.
                        if (candidate != null && candidate.exactDigits) {
                            recycleQuietly(yCropBitmap)
                            handleOcrResult(candidate, lines, rotatedW, rotatedH, bounds)
                            return@addOnSuccessListener
                        }

                        // Pass-2: run OCR on the contrast-enhanced luminance crop of the viewfinder
                        // when pass-1 missed or only found a lookalike candidate.
                        if (yCropBitmap != null && !yCropBitmap.isRecycled) {
                            val cropW = yCropBitmap.width
                            val cropH = yCropBitmap.height
                            val cropInput = InputImage.fromBitmap(yCropBitmap, 0)
                            recognizer.process(cropInput)
                                .addOnSuccessListener { cropText ->
                                    if (destroyed || scanLocked.get() || isSubmitting.get()) return@addOnSuccessListener
                                    val cropLines = collectOcrLines(cropText)
                                    val cropCandidateRaw = QuickConnectCodeExtractor.extractBestCandidate(
                                        lines = cropLines,
                                        frameWidth = cropW,
                                        frameHeight = cropH,
                                        roiLeft = 0f,
                                        roiRight = 1f,
                                        roiTop = 0f,
                                        roiBottom = 1f,
                                        heightDenominatorPx = cropH.toFloat()
                                    )
                                    val cropCandidate = cropCandidateRaw?.copy(
                                        heightRatio = (cropCandidateRaw.heightRatio * visibleCropHeightFrac).coerceIn(0.01f, 1.0f)
                                    )
                                    val best = chooseStrongerCandidate(candidate, cropCandidate)
                                    handleOcrResult(best, lines, rotatedW, rotatedH, bounds)
                                }
                                .addOnFailureListener {
                                    if (!destroyed && !scanLocked.get() && !isSubmitting.get()) {
                                        handleOcrResult(candidate, lines, rotatedW, rotatedH, bounds)
                                    }
                                }
                                .addOnCompleteListener {
                                    recycleQuietly(yCropBitmap)
                                }
                        } else {
                            handleOcrResult(candidate, lines, rotatedW, rotatedH, bounds)
                        }
                    }
                    .addOnFailureListener {
                        recycleQuietly(yCropBitmap)
                    }
                    .addOnCanceledListener {
                        recycleQuietly(yCropBitmap)
                    }
                    .addOnCompleteListener {
                        imageProxy.close()
                    }
            }
    }

    private fun collectOcrLines(visionText: com.google.mlkit.vision.text.Text): List<QuickConnectCodeExtractor.OcrLine> {
        val lines = ArrayList<QuickConnectCodeExtractor.OcrLine>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val b = line.boundingBox ?: continue
                lines.add(
                    QuickConnectCodeExtractor.OcrLine(
                        text = line.text,
                        box = QuickConnectCodeExtractor.Box(
                            b.left.toFloat(),
                            b.top.toFloat(),
                            b.right.toFloat(),
                            b.bottom.toFloat()
                        )
                    )
                )
            }
        }
        return lines
    }

    private fun chooseStrongerCandidate(
        fullFrame: QuickConnectCodeExtractor.Candidate?,
        cropped: QuickConnectCodeExtractor.Candidate?
    ): QuickConnectCodeExtractor.Candidate? {
        if (fullFrame == null) return cropped
        if (cropped == null) return fullFrame
        if (cropped.exactDigits && !fullFrame.exactDigits) return cropped
        if (fullFrame.exactDigits && !cropped.exactDigits) return fullFrame
        return if (cropped.score >= fullFrame.score) cropped else fullFrame
    }

    private fun handleOcrResult(
        candidate: QuickConnectCodeExtractor.Candidate?,
        fullFrameLines: List<QuickConnectCodeExtractor.OcrLine>,
        rotatedW: Int,
        rotatedH: Int,
        bounds: QuickConnectCodeExtractor.VisibleBounds
    ) {
        val now = System.currentTimeMillis()
        if (now < zoomSettleUntilMs) return

        if (candidate != null) {
            // Hold camera steady when exact 6 digits are already cleanly readable.
            if (!(candidate.exactDigits && candidate.heightRatio >= 0.06f)) {
                maybeAutoZoomForHint(
                    QuickConnectCodeExtractor.ZoomHint(
                        QuickConnectCodeExtractor.ZoomHintKind.CODE,
                        candidate.heightRatio
                    )
                )
            } else {
                lastZoomHintSeenMs = now
            }
        } else {
            val hint = QuickConnectCodeExtractor.findAutoZoomHint(fullFrameLines, rotatedW, rotatedH, bounds)
            maybeAutoZoomForHint(hint)
        }

        val progress = synchronized(consensusLock) {
            consensusTracker.submit(candidate, now)
        }
        if (progress == null) {
            if (candidate == null) {
                lastConsensusVotes = 0
                mainHandler.post {
                    if (!destroyed && !scanLocked.get() && !isSubmitting.get()) {
                        viewfinderBrackets?.setHighlight(false)
                    }
                }
            }
            return
        }
        lastConsensusVotes = progress.votes
        if (progress.locked) {
            if (scanLocked.compareAndSet(false, true)) {
                val lockedCode = progress.code
                mainHandler.post {
                    if (!destroyed && !isFinishing && !isDestroyed) {
                        viewfinderBrackets?.setHighlight(true)
                        onCodeLockedFromCamera(lockedCode, sourceLabel = "code")
                    }
                }
            }
        } else {
            mainHandler.post {
                if (destroyed || scanLocked.get() || isSubmitting.get()) return@post
                viewfinderBrackets?.setHighlight(true)
                val formatted = "${progress.code.take(3)} ${progress.code.drop(3)}"
                scanStatusText?.text = "Verifying $formatted (${progress.votes}/${progress.requiredVotes})..."
                scanStatusText?.setTextColor(0xFF22C55E.toInt())
            }
        }
    }

    /**
     * Extracts a compact contrast-stretched grayscale crop from the YUV luminance plane strictly
     * covering the centered viewfinder brackets, removing RGB TV subpixel moiré and bezel clutter.
     */
    private fun extractContrastLuminanceCrop(
        imageProxy: ImageProxy,
        rotLeftFrac: Float,
        rotTopFrac: Float,
        rotRightFrac: Float,
        rotBottomFrac: Float,
        rotationDegrees: Int
    ): Bitmap? {
        if (imageProxy.planes.isEmpty()) return null
        val yPlane = imageProxy.planes[0]
        val buffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val rawW = imageProxy.width
        val rawH = imageProxy.height
        val rect = QuickConnectCodeExtractor.mapRotatedFractionsToRawRect(
            rotLeftFrac, rotTopFrac, rotRightFrac, rotBottomFrac, rawW, rawH, rotationDegrees
        )
        val cw = rect.width
        val ch = rect.height
        if (cw < 24 || ch < 24) return null

        val total = cw * ch
        val lum = ByteArray(total)
        val hist = IntArray(256)
        var outIdx = 0
        val bufLimit = buffer.limit()
        for (y in rect.top until rect.bottom) {
            val rowOffset = y * rowStride
            for (x in rect.left until rect.right) {
                val pos = rowOffset + x * pixelStride
                val v = if (pos in 0 until bufLimit) (buffer.get(pos).toInt() and 0xFF) else 0
                lum[outIdx++] = v.toByte()
                hist[v]++
            }
        }

        // Percentile 2%..98% stretch so bright specular dots/black borders don't crush digits.
        val lowCut = (total * 0.02f).toInt()
        val highCut = (total * 0.98f).toInt()
        var acc = 0
        var pLow = 0
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= lowCut) {
                pLow = i
                break
            }
        }
        acc = 0
        var pHigh = 255
        for (i in 255 downTo 0) {
            acc += hist[i]
            if (total - acc <= highCut) {
                pHigh = i
                break
            }
        }

        val stretch = (pHigh - pLow) >= 24
        val span = (pHigh - pLow).coerceAtLeast(1)
        val pixels = IntArray(total)
        for (i in 0 until total) {
            val rawVal = lum[i].toInt() and 0xFF
            val g = if (stretch) {
                (((rawVal - pLow) * 255) / span).coerceIn(0, 255)
            } else {
                rawVal
            }
            pixels[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }

        val unrotated = Bitmap.createBitmap(pixels, cw, ch, Bitmap.Config.ARGB_8888)
        val normRot = ((rotationDegrees % 360) + 360) % 360
        val rotW = if (normRot == 90 || normRot == 270) ch else cw
        val scale = when {
            rotW < 420 -> minOf(2.4f, 840f / rotW.toFloat())
            rotW < 760 -> minOf(1.6f, 920f / rotW.toFloat())
            else -> 1.0f
        }
        if (normRot == 0 && scale == 1.0f) return unrotated

        val matrix = Matrix().apply {
            if (normRot != 0) postRotate(normRot.toFloat())
            if (scale != 1.0f) postScale(scale, scale)
        }
        val transformed = Bitmap.createBitmap(unrotated, 0, 0, cw, ch, matrix, true)
        if (transformed !== unrotated) unrotated.recycle()
        return transformed
    }

    private fun recycleQuietly(bitmap: Bitmap?) {
        if (bitmap != null && !bitmap.isRecycled) {
            runCatching { bitmap.recycle() }
        }
    }

    private fun onCodeLockedFromCamera(code: String, sourceLabel: String) {
        stopCamera()
        zoomControlsRow?.visibility = View.GONE
        scannerPlaceholder?.visibility = View.VISIBLE
        scannerPlaceholderTitle?.text = "CODE DETECTED"
        val displayCode = if (code.length == 6) "${code.take(3)} ${code.drop(3)}" else code
        scannerPlaceholderSub?.text = displayCode
        btnScannerPermission?.visibility = View.GONE
        previewView?.visibility = View.INVISIBLE
        previewView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        codeInput?.setText(code)
        codeInput?.setSelection(code.length)
        scanStatusText?.text = "Detected $sourceLabel $displayCode. Authorizing..."
        scanStatusText?.setTextColor(Color.WHITE)
        submitCode(code, fromScanner = true)
    }

    private fun resetForNextScan() {
        submissionSeq.incrementAndGet()
        isSubmitting.set(false)
        mainHandler.removeCallbacks(autoRescanRunnable)
        cameraAutoRescanCount = 0
        scanLocked.set(false)
        synchronized(consensusLock) { consensusTracker.reset() }
        lastConsensusVotes = 0
        lastAutoZoomMs = 0L
        zoomSettleUntilMs = 0L
        lastZoomHintSeenMs = System.currentTimeMillis()
        viewfinderBrackets?.setHighlight(false)
        setAutoZoomActive(true)
        currentZoomRatio = minZoomRatio
        codeInput?.setText("")
        codeInput?.isEnabled = true
        btnScannerPermission?.visibility = View.VISIBLE
        showIdle()
        if (hasCameraPermission()) {
            cameraRequested = true
            startCameraIfReady()
        } else {
            codeInput?.requestFocus()
        }
    }

    private fun loadActiveAccountHint() {
        val ctx = applicationContext
        worker.execute {
            val user = runCatching { JellyfinApiClient.resolveQuickConnectUser(ctx) }.getOrNull()
            if (destroyed || isFinishing || isDestroyed) return@execute
            mainHandler.post {
                if (destroyed || isFinishing || isDestroyed) return@post
                val name = user?.name?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    accountHintText?.text = "Authorizing as $name"
                    accountHintText?.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun submitCode(rawInput: String, fromScanner: Boolean) {
        if (!isSubmitting.compareAndSet(false, true)) return

        setBusy(true, QuickConnectHelper.State.VALIDATING, "VALIDATING", "Checking code...")
        val validation = QuickConnectHelper.validateCode(rawInput)
        if (!validation.valid) {
            isSubmitting.set(false)
            showOutcome(
                QuickConnectHelper.Outcome(
                    QuickConnectHelper.State.INVALID_CODE,
                    "Invalid code",
                    validation.message
                ),
                showReset = hasCameraPermission()
            )
            return
        }

        val mySeq = submissionSeq.incrementAndGet()
        if (!fromScanner) {
            cameraAutoRescanCount = 0
            hideKeyboard()
        }
        val normalizedCode = validation.normalizedCode
        setBusy(true, QuickConnectHelper.State.AUTHORIZING, "AUTHORIZING", "Sending authorization to Jellyfin...")

        val appCtx = applicationContext
        worker.execute {
            try {
                // Retry transient network/timeout/503 errors automatically (bounded to 2 total attempts).
                var enabledRes: JellyfinApiClient.ApiResult<Boolean>? = null
                for (attempt in 1..MAX_API_RETRY_ATTEMPTS) {
                    if (destroyed || mySeq != submissionSeq.get() || Thread.currentThread().isInterrupted) return@execute
                    val res = JellyfinApiClient.isQuickConnectEnabled(appCtx)
                    enabledRes = res
                    if (res.success || !isTransientRetryable(res.statusCode, res.authStatus) || attempt == MAX_API_RETRY_ATTEMPTS) {
                        break
                    }
                    postRetrying(mySeq, attempt + 1)
                    if (!sleepQuietly(API_RETRY_DELAY_MS)) return@execute
                }
                if (mySeq != submissionSeq.get()) return@execute
                val finalEnabledRes = enabledRes ?: return@execute
                if (!finalEnabledRes.success) {
                    postOutcome(
                        mySeq,
                        QuickConnectHelper.classifyFailure(
                            finalEnabledRes.statusCode,
                            finalEnabledRes.errorMessage,
                            finalEnabledRes.authStatus
                        ),
                        showReset = true,
                        fromScanner = fromScanner
                    )
                    return@execute
                }
                if (finalEnabledRes.data != true) {
                    postOutcome(
                        mySeq,
                        QuickConnectHelper.Outcome(
                            QuickConnectHelper.State.DISABLED,
                            "Quick Connect disabled",
                            "Enable Quick Connect in Jellyfin Dashboard -> General settings."
                        ),
                        showReset = true,
                        fromScanner = fromScanner
                    )
                    return@execute
                }

                val beforeRes = JellyfinApiClient.getSessions(appCtx)
                val beforeSessions = if (beforeRes.success) beforeRes.data.orEmpty() else emptyList()

                val targetUser = JellyfinApiClient.resolveQuickConnectUser(appCtx)
                val authorizedAtMs = System.currentTimeMillis()
                var authRes: JellyfinApiClient.ApiResult<Boolean>? = null
                for (attempt in 1..MAX_API_RETRY_ATTEMPTS) {
                    if (destroyed || mySeq != submissionSeq.get() || Thread.currentThread().isInterrupted) return@execute
                    val res = JellyfinApiClient.authorizeQuickConnect(appCtx, normalizedCode, targetUser?.id)
                    authRes = res
                    if (res.success || !isTransientRetryable(res.statusCode, res.authStatus) || attempt == MAX_API_RETRY_ATTEMPTS) {
                        break
                    }
                    postRetrying(mySeq, attempt + 1)
                    if (!sleepQuietly(API_RETRY_DELAY_MS)) return@execute
                }
                if (mySeq != submissionSeq.get()) return@execute
                val finalAuthRes = authRes ?: return@execute

                if (!finalAuthRes.success || finalAuthRes.data != true) {
                    postOutcome(
                        mySeq,
                        QuickConnectHelper.classifyFailure(
                            finalAuthRes.statusCode,
                            finalAuthRes.errorMessage,
                            finalAuthRes.authStatus
                        ),
                        showReset = true,
                        fromScanner = fromScanner
                    )
                    return@execute
                }

                // Unlock UI immediately once authorized so the screen never feels stuck during session polling!
                if (!destroyed && !isFinishing && !isDestroyed && mySeq == submissionSeq.get()) {
                    mainHandler.post {
                        if (destroyed || isFinishing || isDestroyed || mySeq != submissionSeq.get()) return@post
                        cameraAutoRescanCount = 0
                        codeInput?.setText("")
                        setBusyControls(busy = false)
                        setStatus(
                            QuickConnectHelper.State.AUTHORIZED_WAITING,
                            "AUTHORIZED",
                            "Waiting for the device to finish signing in...",
                            0xFFF59E0B.toInt(),
                            showReset = true
                        )
                        scanStatusText?.text = "Code authorized. Checking active sessions..."
                        scanStatusText?.setTextColor(0xFFF59E0B.toInt())
                    }
                }
                isSubmitting.set(false)

                var connected: JellyfinApiClient.SessionInfo? = null
                for (attempt in 0 until SESSION_POLL_ATTEMPTS) {
                    if (destroyed || mySeq != submissionSeq.get() || Thread.currentThread().isInterrupted) return@execute
                    val afterRes = JellyfinApiClient.getSessions(appCtx)
                    if (afterRes.success) {
                        connected = QuickConnectHelper.findNewlyConnectedSession(
                            beforeSessions,
                            afterRes.data.orEmpty(),
                            authorizedAtMs
                        )
                        if (connected != null) break
                    }
                    if (attempt < SESSION_POLL_ATTEMPTS - 1 && !sleepQuietly(SESSION_POLL_INTERVAL_MS)) {
                        return@execute
                    }
                }
                if (mySeq != submissionSeq.get()) return@execute

                if (connected != null) {
                    postOutcome(
                        mySeq,
                        QuickConnectHelper.Outcome(
                            QuickConnectHelper.State.CONNECTED,
                            "DEVICE CONNECTED",
                            "${connected.deviceName} · ${connected.client} is now signed in to Jellyfin.",
                            connected
                        ),
                        showReset = true,
                        fromScanner = false
                    )
                } else {
                    postOutcome(
                        mySeq,
                        QuickConnectHelper.Outcome(
                            QuickConnectHelper.State.AUTHORIZED_WAITING,
                            "CODE AUTHORIZED",
                            "Authorization succeeded, but the device has not appeared in active sessions yet. Check the TV screen to confirm sign-in."
                        ),
                        showReset = true,
                        fromScanner = false
                    )
                }
            } catch (_: Throwable) {
                postOutcome(
                    mySeq,
                    QuickConnectHelper.Outcome(
                        QuickConnectHelper.State.FAILED,
                        "Authorization failed",
                        "Could not complete Quick Connect authorization. Check that Jellyfin is running and retry."
                    ),
                    showReset = true,
                    fromScanner = fromScanner
                )
            } finally {
                if (mySeq == submissionSeq.get()) {
                    isSubmitting.set(false)
                }
            }
        }
    }

    private fun isTransientRetryable(statusCode: Int, authStatus: JellyfinApiClient.AuthStatus): Boolean {
        return statusCode == 408 || statusCode == 503 || statusCode == 504 ||
            (statusCode <= 0 && authStatus != JellyfinApiClient.AuthStatus.AUTH_REQUIRED)
    }

    private fun sleepQuietly(ms: Long): Boolean {
        return try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            false
        }
    }

    private fun postRetrying(seq: Int, nextAttempt: Int) {
        if (destroyed || isFinishing || isDestroyed || seq != submissionSeq.get()) return
        mainHandler.post {
            if (destroyed || isFinishing || isDestroyed || seq != submissionSeq.get()) return@post
            setBusy(
                true,
                QuickConnectHelper.State.AUTHORIZING,
                "RETRYING ($nextAttempt/$MAX_API_RETRY_ATTEMPTS)",
                "Temporary connection issue. Retrying automatically..."
            )
        }
    }

    private fun postOutcome(
        seq: Int,
        outcome: QuickConnectHelper.Outcome,
        showReset: Boolean,
        fromScanner: Boolean = false
    ) {
        if (destroyed || isFinishing || isDestroyed || seq != submissionSeq.get()) return
        mainHandler.post {
            if (destroyed || isFinishing || isDestroyed || seq != submissionSeq.get()) return@post
            showOutcome(outcome, showReset)
            if (outcome.state == QuickConnectHelper.State.CONNECTED) {
                setResult(RESULT_OK)
                scanStatusText?.text = "Connected. Returning to Home..."
                scanStatusText?.setTextColor(Color.WHITE)
                val capturedSeq = seq
                mainHandler.postDelayed({
                    if (!destroyed && !isFinishing && !isDestroyed && capturedSeq == submissionSeq.get()) {
                        finish()
                    }
                }, RETURN_HOME_DELAY_MS)
            } else if (fromScanner &&
                outcome.state == QuickConnectHelper.State.INVALID_CODE &&
                hasCameraPermission() &&
                cameraAutoRescanCount < MAX_CAMERA_AUTO_RESCANS
            ) {
                cameraAutoRescanCount++
                scanStatusText?.text = "Code rejected. Auto-rescanning ($cameraAutoRescanCount/$MAX_CAMERA_AUTO_RESCANS)..."
                scanStatusText?.setTextColor(0xFFF59E0B.toInt())
                mainHandler.removeCallbacks(autoRescanRunnable)
                mainHandler.postDelayed(autoRescanRunnable, AUTO_RESCAN_DELAY_MS)
            }
        }
    }

    private fun showOutcome(outcome: QuickConnectHelper.Outcome, showReset: Boolean) {
        setBusyControls(busy = false)
        val color = when (outcome.state) {
            QuickConnectHelper.State.CONNECTED -> Color.WHITE
            QuickConnectHelper.State.AUTHORIZED_WAITING,
            QuickConnectHelper.State.EXPIRED_CODE,
            QuickConnectHelper.State.ALREADY_AUTHORIZED,
            QuickConnectHelper.State.DISABLED -> 0xFFF59E0B.toInt()
            else -> UiStyle.COLOR_DANGER
        }
        setStatus(outcome.state, outcome.title.uppercase(), outcome.message, color, showReset)
        scanStatusText?.text = if (outcome.state == QuickConnectHelper.State.CONNECTED) {
            "Connected."
        } else if (outcome.state == QuickConnectHelper.State.AUTHORIZED_WAITING) {
            "Code authorized."
        } else {
            "Tap Scan Again to read a fresh code."
        }
        scanStatusText?.setTextColor(color)
    }

    private fun showIdle() {
        currentState = QuickConnectHelper.State.IDLE
        setBusyControls(busy = false)
        progressBar?.visibility = View.GONE
        statusContainer?.visibility = View.GONE
        btnReset?.visibility = View.GONE
    }

    private fun setBusy(busy: Boolean, state: QuickConnectHelper.State, title: String, message: String) {
        setBusyControls(busy)
        setStatus(state, title, message, Color.WHITE, showReset = false)
    }

    private fun setBusyControls(busy: Boolean) {
        codeInput?.isEnabled = !busy
        progressBar?.visibility = if (busy) View.VISIBLE else View.GONE
        btnAuthorize?.apply {
            isEnabled = !busy
            if (busy) {
                text = "AUTHORIZING..."
                setTextColor(UiStyle.COLOR_SECONDARY_TEXT)
                background = UiStyle.roundedDrawable(0xFF141417.toInt(), dp(10))
            } else {
                UiStyle.applySolidButtonStyle(this@QuickConnectActivity, this, "AUTHORIZE", Color.WHITE, Color.BLACK, true)
            }
        }
    }

    private fun setStatus(
        state: QuickConnectHelper.State,
        title: String,
        message: String,
        titleColor: Int,
        showReset: Boolean
    ) {
        currentState = state
        statusContainer?.visibility = View.VISIBLE
        statusTitleText?.text = title
        statusTitleText?.setTextColor(titleColor)
        statusMessageText?.text = message
        btnReset?.visibility = if (showReset) View.VISIBLE else View.GONE
    }

    private fun isErrorState(state: QuickConnectHelper.State): Boolean {
        return state == QuickConnectHelper.State.INVALID_CODE ||
            state == QuickConnectHelper.State.EXPIRED_CODE ||
            state == QuickConnectHelper.State.ALREADY_AUTHORIZED ||
            state == QuickConnectHelper.State.DISABLED ||
            state == QuickConnectHelper.State.NETWORK_ERROR ||
            state == QuickConnectHelper.State.UNAUTHORIZED ||
            state == QuickConnectHelper.State.TIMEOUT ||
            state == QuickConnectHelper.State.FAILED
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        codeInput?.windowToken?.let { token ->
            imm?.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun dp(value: Int): Int = UiStyle.dp(this, value)

    /**
     * Minimal white corner-bracket viewfinder overlay highlighting the centered scan band.
     */
    private class ViewfinderBracketsView(context: Context) : View(context) {
        private val dimPaint = Paint().apply {
            color = Color.argb(95, 0, 0, 0)
            style = Paint.Style.FILL
        }
        private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = UiStyle.dp(context, 2).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        private val cornerLen = UiStyle.dp(context, 18).toFloat()
        private var highlighted = false

        fun setHighlight(active: Boolean) {
            if (highlighted == active) return
            highlighted = active
            bracketPaint.color = if (active) 0xFF22C55E.toInt() else Color.WHITE
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val left = w * BRACKET_LEFT
            val right = w * BRACKET_RIGHT
            val top = h * BRACKET_TOP
            val bottom = h * BRACKET_BOTTOM

            canvas.drawRect(0f, 0f, w, top, dimPaint)
            canvas.drawRect(0f, bottom, w, h, dimPaint)
            canvas.drawRect(0f, top, left, bottom, dimPaint)
            canvas.drawRect(right, top, w, bottom, dimPaint)

            // Top-left
            canvas.drawLine(left, top, left + cornerLen, top, bracketPaint)
            canvas.drawLine(left, top, left, top + cornerLen, bracketPaint)
            // Top-right
            canvas.drawLine(right, top, right - cornerLen, top, bracketPaint)
            canvas.drawLine(right, top, right, top + cornerLen, bracketPaint)
            // Bottom-left
            canvas.drawLine(left, bottom, left + cornerLen, bottom, bracketPaint)
            canvas.drawLine(left, bottom, left, bottom - cornerLen, bracketPaint)
            // Bottom-right
            canvas.drawLine(right, bottom, right - cornerLen, bottom, bracketPaint)
            canvas.drawLine(right, bottom, right, bottom - cornerLen, bracketPaint)
        }
    }
}
