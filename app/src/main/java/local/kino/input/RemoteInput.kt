package local.kino.input

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import local.kino.DisplayScale
import local.kino.R
import local.kino.state.InputMode
import local.kino.web.SiteAdapter
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/** Видимый указатель с контрастной обводкой на светлом и тёмном фоне. */
class CursorOverlayView(context: Context) : View(context) {
    private val density = DisplayScale.uiDensity(context)
    private val dotRadius = 7f * density
    private val ringRadius = dotRadius + 2.5f * density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E53935")
    }

    var cursorX: Float = 0f
        private set
    var cursorY: Float = 0f
        private set

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        elevation = 100f
    }

    fun setCursorPosition(x: Float, y: Float) {
        if (x == cursorX && y == cursorY) return
        cursorX = x
        cursorY = y
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawCircle(cursorX, cursorY, ringRadius, borderPaint)
        canvas.drawCircle(cursorX, cursorY, dotRadius, fillPaint)
        canvas.drawCircle(cursorX, cursorY, dotRadius * 0.36f, dotPaint)
    }
}

/**
 * Управление пультом: экранный курсор с плавным разгоном, инерционным
 * замедлением и прокруткой у края, плюс резервный режим фокуса по DOM.
 * OK в курсоре передаёт одно касание в точку указателя.
 */
class RemoteInput(
    private val activity: Activity,
    private val webView: WebView,
    private val overlay: CursorOverlayView,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onModeChanged(mode: InputMode)
        fun isImeVisible(): Boolean
        fun isNativeFocusLayerActive(): Boolean
        fun focusToolbarModeButton(): Boolean
        fun focusBottomBar(): Boolean
        fun onCursorTapAt(x: Float, y: Float): Boolean
        fun onCursorDoubleTap(): Boolean
        fun shouldDeferCursorTap(x: Float, y: Float, onResult: (Boolean) -> Unit)
        fun onImeRequested()
        fun onPlayRestricted()
        fun saveMode(mode: InputMode)
    }

    var mode: InputMode = InputMode.CURSOR
        private set

    private val uiDensity: Float = DisplayScale.uiDensity(activity)
    private val choreographer = Choreographer.getInstance()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pressedKeys = LinkedHashSet<Int>()
    private var heldStartNanos = 0L
    private var lastFrameNanos = 0L
    private var velocityX = 0f
    private var velocityY = 0f
    private var frameScheduled = false
    private var cursorReady = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var scrollAccumX = 0f
    private var scrollAccumY = 0f
    private var lastScrollEval = 0L
    private var pendingTapActive = false
    private var tapInFlight = false
    private var pendingTapX = 0f
    private var pendingTapY = 0f
    private var lastOkDownMillis = 0L
    private var lastOkX = 0f
    private var lastOkY = 0f
    private var clickSequence = 0

    // В полноэкранном режиме курсор прячется, как элементы управления видео,
    // и появляется снова при любом вводе пульта (движение или OK).
    private var fullscreenActive = false
    private var cursorAutoHidden = false
    private val hideCursorRunnable = Runnable {
        if (fullscreenActive && mode == InputMode.CURSOR) {
            cursorAutoHidden = true
            applyCursorVisibility()
        }
    }

    private fun applyCursorVisibility() {
        overlay.visibility =
            if (mode == InputMode.CURSOR && !(fullscreenActive && cursorAutoHidden)) View.VISIBLE
            else View.GONE
    }

    private fun scheduleCursorAutoHide() {
        mainHandler.removeCallbacks(hideCursorRunnable)
        if (fullscreenActive && mode == InputMode.CURSOR) {
            mainHandler.postDelayed(hideCursorRunnable, CURSOR_FULLSCREEN_HIDE_MS)
        }
    }

    /** Вызывается оболочкой при входе/выходе из полноэкранного режима. */
    fun setFullscreen(active: Boolean) {
        if (fullscreenActive == active) return
        fullscreenActive = active
        cursorAutoHidden = false
        if (active) {
            applyCursorVisibility()
            scheduleCursorAutoHide()
        } else {
            mainHandler.removeCallbacks(hideCursorRunnable)
            applyCursorVisibility()
        }
    }

    private fun wakeCursor() {
        if (fullscreenActive && mode == InputMode.CURSOR) {
            cursorAutoHidden = false
            applyCursorVisibility()
            scheduleCursorAutoHide()
        }
    }

    private val pendingTapRunnable = Runnable {
        if (!pendingTapActive) return@Runnable
        pendingTapActive = false
        lastOkDownMillis = 0L
        if (mode == InputMode.CURSOR) callbacks.onCursorTapAt(pendingTapX, pendingTapY)
    }

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        onFrame(frameTimeNanos)
    }

    init {
        overlay.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
            val oldW = or_ - ol
            val oldH = ob - ot
            val newW = r - l
            val newH = b - t
            if (newW <= 0 || newH <= 0) return@addOnLayoutChangeListener
            if (cursorReady && oldW > 0 && oldH > 0 && (oldW != newW || oldH != newH)) {
                stopCursorMotion()
                cursorX = (cursorX * newW / oldW).coerceIn(0f, (newW - 1).coerceAtLeast(0).toFloat())
                cursorY = (cursorY * newH / oldH).coerceIn(0f, (newH - 1).coerceAtLeast(0).toFloat())
            } else if (!cursorReady) {
                cursorX = newW / 2f
                cursorY = newH / 2f
                cursorReady = true
            }
            overlay.setCursorPosition(cursorX, cursorY)
        }
    }

    fun initialize(savedMode: InputMode?, defaultMode: InputMode) {
        val startMode = when (savedMode) {
            InputMode.FOCUS, InputMode.CURSOR, InputMode.TOUCH -> savedMode
            null -> defaultMode
        }
        mode = startMode
        stopCursorMotion()
        if (mode == InputMode.CURSOR) {
            ensureCursor()
            clearNativeFocus()
        }
        applyCursorVisibility()
        scheduleCursorAutoHide()
    }

    fun onScriptsReady() {
        webView.evaluateJavascript(SiteAdapter.setInputModeJs(jsModeName(mode)), null)
        if (mode == InputMode.FOCUS) {
            if (!callbacks.isNativeFocusLayerActive()) {
                webView.requestFocus()
                webView.evaluateJavascript(SiteAdapter.ensureFocusJs(), null)
            }
        } else if (mode == InputMode.CURSOR) {
            ensureCursor()
            clearNativeFocus()
        }
        applyCursorVisibility()
        scheduleCursorAutoHide()
    }

    fun clearNativeFocus() {
        try {
            activity.currentFocus?.clearFocus()
        } catch (_: Exception) {
            // ignore
        }
    }

    fun setMode(newMode: InputMode) {
        if (newMode == mode) {
            applyModeVisuals()
            return
        }
        mode = newMode
        stopCursorMotion()
        applyModeVisuals()
        webView.evaluateJavascript(SiteAdapter.setInputModeJs(jsModeName(mode)), null)
        if (mode == InputMode.FOCUS) {
            if (!callbacks.isNativeFocusLayerActive()) {
                webView.requestFocus()
                webView.evaluateJavascript(SiteAdapter.ensureFocusJs(), null)
            }
        } else if (mode == InputMode.CURSOR) {
            ensureCursor()
        }
        callbacks.onModeChanged(mode)
        callbacks.saveMode(mode)
    }

    fun toggleMode() {
        val next = when (mode) {
            InputMode.FOCUS -> InputMode.CURSOR
            InputMode.CURSOR -> InputMode.FOCUS
            InputMode.TOUCH -> InputMode.CURSOR
        }
        setMode(next)
    }

    private fun applyModeVisuals() {
        if (mode == InputMode.CURSOR) {
            ensureCursor()
            clearNativeFocus()
        }
        applyCursorVisibility()
        scheduleCursorAutoHide()
        callbacks.onModeChanged(mode)
    }

    fun isCursorMode(): Boolean = mode == InputMode.CURSOR

    fun handleKeyEvent(event: KeyEvent): Boolean {
        val key = event.keyCode
        val isDpad = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN ||
            key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT
        val isOk = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER ||
            key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_BUTTON_A
        if (!isDpad && !isOk) return false
        if (callbacks.isImeVisible()) return false

        if (mode == InputMode.CURSOR) {
            return handleCursorKey(event, key, isDpad, isOk)
        }
        if (callbacks.isNativeFocusLayerActive()) return false
        if (mode == InputMode.TOUCH) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                setMode(InputMode.CURSOR)
                return handleCursorKey(event, key, isDpad, isOk)
            }
            return false
        }
        if (!webView.hasFocus()) return false
        return handleFocusKey(event, key, isDpad, isOk)
    }

    private fun handleFocusKey(event: KeyEvent, key: Int, isDpad: Boolean, isOk: Boolean): Boolean {
        if (isDpad) {
            val dir = directionFor(key) ?: return false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                webView.evaluateJavascript(SiteAdapter.moveFocusJs(dir)) { raw ->
                    if (raw != "true") {
                        if (dir == "up") callbacks.focusToolbarModeButton()
                        else if (dir == "down") callbacks.focusBottomBar()
                    }
                }
            }
            return true
        }
        if (isOk) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                activateFocusedElement()
            }
            return true
        }
        return false
    }

    private fun activateFocusedElement() {
        webView.evaluateJavascript(SiteAdapter.activateFocusJs()) { raw ->
            val result = SiteAdapter.unquote(raw) ?: return@evaluateJavascript
            when {
                result == "ime" -> showKeyboard()
                result == "restricted" -> callbacks.onPlayRestricted()
                result.startsWith("tap:") -> {
                    val parts = result.removePrefix("tap:").split(',')
                    if (parts.size == 2) {
                        val x = parts[0].toFloatOrNull() ?: return@evaluateJavascript
                        val y = parts[1].toFloatOrNull() ?: return@evaluateJavascript
                        tapWebViewAt(x, y)
                    }
                }
            }
        }
    }

    private fun showKeyboard() {
        callbacks.onImeRequested()
        webView.requestFocus()
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)
    }

    // ---------- Плавное движение курсора ----------

    private fun handleCursorKey(event: KeyEvent, key: Int, isDpad: Boolean, isOk: Boolean): Boolean {
        if (isDpad) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) {
                        ensureCursor()
                        wakeCursor()
                        if (pressedKeys.isEmpty()) {
                            heldStartNanos = System.nanoTime()
                        }
                        pressedKeys.add(key)
                        scheduleFrames()
                    }
                }
                KeyEvent.ACTION_UP -> {
                    val wasPressed = pressedKeys.remove(key)
                    if (wasPressed && pressedKeys.isEmpty()) {
                        val heldSeconds = (System.nanoTime() - heldStartNanos) / 1_000_000_000f
                        val vec = vectorFor(key)
                        if (vec != null && heldSeconds < TAP_IMPULSE_WINDOW_SEC) {
                            // Короткое нажатие пульта: мягкий короткий докат вместо
                            // мгновенного скачка указателя.
                            val glideSpeed = (TAP_GLIDE_DISTANCE_DP / TAP_GLIDE_TAU) * uiDensity
                            val currentAlong = velocityX * vec.first + velocityY * vec.second
                            if (currentAlong < glideSpeed) {
                                val add = glideSpeed - currentAlong
                                velocityX += vec.first * add
                                velocityY += vec.second * add
                            }
                        }
                        scheduleFrames()
                    } else if (wasPressed) {
                        scheduleFrames()
                    }
                }
            }
            return true
        }
        if (isOk) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                handleCursorOkPress()
            }
            return true
        }
        return false
    }

    /**
     * Короткое ожидание перед одиночным кликом по видео/фону позволяет
     * отличить его от двойного нажатия, переключающего полноэкранный режим.
     * Обычные ссылки, кнопки и поля срабатывают без задержки.
     */
    private fun handleCursorOkPress() {
        ensureCursor()
        wakeCursor()
        val now = SystemClock.uptimeMillis()
        val maxDist = DOUBLE_TAP_DISTANCE_DP * uiDensity
        val dx = cursorX - lastOkX
        val dy = cursorY - lastOkY
        val near = dx * dx + dy * dy <= maxDist * maxDist
        val withinWindow = lastOkDownMillis != 0L && now - lastOkDownMillis <= DOUBLE_TAP_WINDOW_MS
        if (withinWindow && near && (pendingTapActive || tapInFlight)) {
            mainHandler.removeCallbacks(pendingTapRunnable)
            pendingTapActive = false
            tapInFlight = false
            clickSequence++
            lastOkDownMillis = 0L
            callbacks.onCursorDoubleTap()
            return
        }
        if (pendingTapActive) {
            mainHandler.removeCallbacks(pendingTapRunnable)
            pendingTapActive = false
            if (mode == InputMode.CURSOR) callbacks.onCursorTapAt(pendingTapX, pendingTapY)
        }
        val tapX = cursorX
        val tapY = cursorY
        val seq = ++clickSequence
        tapInFlight = true
        lastOkDownMillis = now
        lastOkX = tapX
        lastOkY = tapY
        callbacks.shouldDeferCursorTap(tapX, tapY) { defer ->
            mainHandler.post {
                if (seq != clickSequence || mode != InputMode.CURSOR) return@post
                tapInFlight = false
                if (defer) {
                    if (pendingTapActive) {
                        mainHandler.removeCallbacks(pendingTapRunnable)
                        pendingTapActive = false
                    }
                    pendingTapX = tapX
                    pendingTapY = tapY
                    pendingTapActive = true
                    mainHandler.postDelayed(pendingTapRunnable, DOUBLE_TAP_WINDOW_MS)
                } else {
                    lastOkDownMillis = 0L
                    callbacks.onCursorTapAt(tapX, tapY)
                }
            }
        }
    }

    private fun scheduleFrames() {
        if (frameScheduled || mode != InputMode.CURSOR) return
        frameScheduled = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun onFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (mode != InputMode.CURSOR) {
            velocityX = 0f
            velocityY = 0f
            lastFrameNanos = 0L
            return
        }
        val dt = if (lastFrameNanos == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(1f / 240f, 0.05f)
        }
        lastFrameNanos = frameTimeNanos

        var dx = 0f
        var dy = 0f
        for (key in pressedKeys) {
            val vec = vectorFor(key) ?: continue
            dx += vec.first
            dy += vec.second
        }
        val len = sqrt(dx * dx + dy * dy)
        if (len > 0.001f) {
            dx /= len
            dy /= len
            val heldSeconds = ((frameTimeNanos - heldStartNanos).coerceAtLeast(0L)) / 1_000_000_000f
            val t = (heldSeconds / HOLD_RAMP_SECONDS).coerceIn(0f, 1f)
            val ramp = t * t * (3f - 2f * t) // плавный smoothstep-разгон
            val speedDp = BASE_SPEED_DP + (MAX_SPEED_DP - BASE_SPEED_DP) * ramp
            val targetX = dx * speedDp * uiDensity
            val targetY = dy * speedDp * uiDensity
            val alpha = 1f - exp((-dt / ACCEL_TAU).toDouble()).toFloat()
            velocityX += (targetX - velocityX) * alpha
            velocityY += (targetY - velocityY) * alpha
        } else {
            // Плавное инерционное торможение после отпускания кнопки.
            val decay = exp((-dt / DECEL_TAU).toDouble()).toFloat()
            velocityX *= decay
            velocityY *= decay
        }

        val speed = sqrt(velocityX * velocityX + velocityY * velocityY)
        val speedDp = speed / uiDensity
        if (speedDp < STOP_THRESHOLD_DP && (pressedKeys.isEmpty() || len <= 0.001f)) {
            velocityX = 0f
            velocityY = 0f
            lastFrameNanos = 0L
            flushScroll(frameTimeNanos / 1_000_000L, force = true)
            return
        }
        if (!cursorReady) ensureCursor()
        applyCursorStep(velocityX * dt, velocityY * dt, frameTimeNanos / 1_000_000L)
        scheduleFrames()
    }

    private fun applyCursorStep(stepX: Float, stepY: Float, now: Long) {
        if (mode != InputMode.CURSOR || overlay.width <= 0 || overlay.height <= 0) return
        val maxX = (overlay.width - 1).coerceAtLeast(0).toFloat()
        val maxY = (overlay.height - 1).coerceAtLeast(0).toFloat()
        val oldX = cursorX
        val oldY = cursorY
        cursorX = (cursorX + stepX).coerceIn(0f, maxX)
        cursorY = (cursorY + stepY).coerceIn(0f, maxY)
        overlay.setCursorPosition(cursorX, cursorY)
        val leftoverX = stepX - (cursorX - oldX)
        val leftoverY = stepY - (cursorY - oldY)
        if (abs(leftoverX) > 0.02f || abs(leftoverY) > 0.02f) {
            scrollAccumX += leftoverX
            scrollAccumY += leftoverY
            flushScroll(now, force = false)
        }
    }

    private fun flushScroll(now: Long, force: Boolean) {
        if (!force && now - lastScrollEval < SCROLL_FLUSH_INTERVAL_MS) return
        if (abs(scrollAccumX) < 0.05f && abs(scrollAccumY) < 0.05f) return
        val rect = webRectRelativeToOverlay() ?: return
        lastScrollEval = now
        val dx = scrollAccumX
        val dy = scrollAccumY
        scrollAccumX = 0f
        scrollAccumY = 0f
        // Указатель у края экрана продолжает плавно прокручивать содержимое под ним.
        val localX = (cursorX - rect[0]).coerceIn(0f, (webView.width - 1).coerceAtLeast(0).toFloat())
        val localY = (cursorY - rect[1]).coerceIn(0f, (webView.height - 1).coerceAtLeast(0).toFloat())
        webView.evaluateJavascript(
            SiteAdapter.scrollAtJs(localX.toDouble(), localY.toDouble(), dx.toDouble(), dy.toDouble()),
            null
        )
    }

    private fun stopCursorMotion() {
        pressedKeys.clear()
        velocityX = 0f
        velocityY = 0f
        lastFrameNanos = 0L
        heldStartNanos = 0L
        if (frameScheduled) {
            choreographer.removeFrameCallback(frameCallback)
            frameScheduled = false
        }
        scrollAccumX = 0f
        scrollAccumY = 0f
        mainHandler.removeCallbacks(pendingTapRunnable)
        pendingTapActive = false
        tapInFlight = false
        clickSequence++
        lastOkDownMillis = 0L
    }

    fun cancelKeys() {
        stopCursorMotion()
    }

    private fun ensureCursor() {
        val w = overlay.width
        val h = overlay.height
        if (w <= 0 || h <= 0) return
        if (!cursorReady) {
            cursorX = w / 2f
            cursorY = h / 2f
            cursorReady = true
        } else {
            cursorX = cursorX.coerceIn(0f, (w - 1).coerceAtLeast(0).toFloat())
            cursorY = cursorY.coerceIn(0f, (h - 1).coerceAtLeast(0).toFloat())
        }
        overlay.setCursorPosition(cursorX, cursorY)
    }

    /** Пересчёт позиции курсора после смены размеров или выхода из полноэкранного режима. */
    fun onContainerResized() {
        if (mode == InputMode.CURSOR) {
            stopCursorMotion()
            ensureCursor()
        }
    }

    /** Одно нажатие в точке WebView (локальные координаты View, пиксели). */
    fun tapWebViewAt(x: Float, y: Float) {
        tapViewAt(webView, x, y)
    }

    /** Одно нажатие в произвольный видимый View (WebView или полноэкранный слой). */
    fun tapViewAt(target: View, x: Float, y: Float) {
        if (target.width <= 0 || target.height <= 0) return
        if (x < 0f || y < 0f || x > target.width || y > target.height) return
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        down.source = InputDevice.SOURCE_TOUCHSCREEN
        val up = MotionEvent.obtain(now, now + 40L, MotionEvent.ACTION_UP, x, y, 0)
        up.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            target.dispatchTouchEvent(down)
        } finally {
            down.recycle()
        }
        target.postDelayed({
            try {
                target.dispatchTouchEvent(up)
            } catch (_: Exception) {
                // ignore
            } finally {
                up.recycle()
            }
        }, 40L)
    }

    private fun webRectRelativeToOverlay(): FloatArray? {
        if (webView.width <= 0 || webView.height <= 0) return null
        val wLoc = IntArray(2)
        val oLoc = IntArray(2)
        webView.getLocationInWindow(wLoc)
        overlay.getLocationInWindow(oLoc)
        val left = (wLoc[0] - oLoc[0]).toFloat()
        val top = (wLoc[1] - oLoc[1]).toFloat()
        return floatArrayOf(left, top, left + webView.width, top + webView.height)
    }

    fun release() {
        stopCursorMotion()
    }

    private fun directionFor(key: Int): String? = when (key) {
        KeyEvent.KEYCODE_DPAD_UP -> "up"
        KeyEvent.KEYCODE_DPAD_DOWN -> "down"
        KeyEvent.KEYCODE_DPAD_LEFT -> "left"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
        else -> null
    }

    private fun vectorFor(key: Int): Pair<Float, Float>? = when (key) {
        KeyEvent.KEYCODE_DPAD_UP -> 0f to -1f
        KeyEvent.KEYCODE_DPAD_DOWN -> 0f to 1f
        KeyEvent.KEYCODE_DPAD_LEFT -> -1f to 0f
        KeyEvent.KEYCODE_DPAD_RIGHT -> 1f to 0f
        else -> null
    }

    private fun jsModeName(mode: InputMode): String = when (mode) {
        InputMode.FOCUS -> "focus"
        InputMode.CURSOR -> "cursor"
        InputMode.TOUCH -> "touch"
    }

    companion object {
        private const val BASE_SPEED_DP = 165f
        private const val MAX_SPEED_DP = 600f
        private const val HOLD_RAMP_SECONDS = 1.0f
        private const val ACCEL_TAU = 0.05f
        // Короткая инерция: после отпускания указатель останавливается за ~0.1 с
        // (докат не более ~15 dp на максимальной скорости), чтобы не перескакивать цель.
        private const val DECEL_TAU = 0.025f
        private const val STOP_THRESHOLD_DP = 8f
        private const val TAP_IMPULSE_WINDOW_SEC = 0.055f
        private const val TAP_GLIDE_DISTANCE_DP = 8f
        private const val TAP_GLIDE_TAU = 0.05f
        private const val SCROLL_FLUSH_INTERVAL_MS = 24L
        private const val DOUBLE_TAP_WINDOW_MS = 300L
        private const val DOUBLE_TAP_DISTANCE_DP = 40f
        private const val CURSOR_FULLSCREEN_HIDE_MS = 3000L
    }
}
