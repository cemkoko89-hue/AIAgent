package com.example.aiagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import android.widget.Toast
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MyAccessibilityService? = null
            private set

        const val PREFS_NAME = "agent_prefs"
        const val KEY_API = "api_key"
        const val KEY_MODEL = "model"
        const val KEY_TASK = "task"
        const val DEFAULT_MODEL = "gemini-2.5-flash"

        private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
        private const val MAX_STEPS = 40
        private const val MAX_IMAGE_SIDE = 1280
        private const val STEP_DELAY_MS = 1500L
        private const val HISTORY_LIMIT = 10

        private const val SYSTEM_PROMPT = """You are an AI agent that controls an Android phone by looking at screenshots.
At every turn you receive the user's task, the list of actions already executed, and the current screenshot.
You must answer with exactly ONE JSON object and nothing else (no markdown, no explanation, no extra text).
Coordinates are in pixels of the screenshot you received: origin at the top-left corner, x grows to the right, y grows downward.

Allowed answers:
{"action": "click", "x": 500, "y": 1200}
{"action": "swipe", "x1": 100, "y1": 800, "x2": 100, "y2": 200, "duration": 500}
{"action": "long_press", "x": 500, "y": 1200, "duration": 1000}
{"action": "back"}
{"action": "home"}
{"action": "done"}

Rules:
- Choose the single best next action to make progress on the task.
- To scroll down the content, swipe from bottom to top (y1 larger than y2). To scroll up, swipe from top to bottom.
- Click at the center of the target element.
- If the previous action did not change the screen, try a different approach.
- When the task is fully completed, answer {"action": "done"}."""
    }

    private class AgentException(message: String) : Exception(message)
    private class RetryableException(message: String) : Exception(message)

    private class Shot(
        val base64: String,
        val sentW: Int,
        val sentH: Int,
        val realW: Int,
        val realH: Int
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var currentCall: Call? = null

    private lateinit var windowManager: WindowManager
    private var floatingView: TextView? = null
    private var floatingParams: WindowManager.LayoutParams? = null

    private var touchStartX = 0f
    private var touchStartY = 0f
    private var paramStartX = 0
    private var paramStartY = 0
    private var dragging = false

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        showOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // الخدمة تعتمد على لقطات الشاشة، لذلك لا نحتاج لمعالجة الأحداث.
    }

    override fun onInterrupt() {
        stopAgent()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopAgent()
        removeOverlayNow()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopAgent()
        removeOverlayNow()
        instance = null
        screenshotExecutor.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // الزر العائم
    // ------------------------------------------------------------------

    fun showOverlay() {
        mainHandler.post {
            if (floatingView != null) return@post
            val density = resources.displayMetrics.density
            val size = (56 * density).toInt()
            val slop = ViewConfiguration.get(this).scaledTouchSlop

            val tv = TextView(this).apply {
                text = "▶"
                setTextColor(Color.WHITE)
                textSize = 22f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#E61E88E5"))
                }
            }

            val type = if (Settings.canDrawOverlays(this)) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            }

            val params = WindowManager.LayoutParams(
                size,
                size,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (16 * density).toInt()
                y = (200 * density).toInt()
            }

            tv.setOnTouchListener { _, event ->
                val p = floatingParams
                if (p == null) {
                    false
                } else {
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            touchStartX = event.rawX
                            touchStartY = event.rawY
                            paramStartX = p.x
                            paramStartY = p.y
                            dragging = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.rawX - touchStartX
                            val dy = event.rawY - touchStartY
                            if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                            if (dragging) {
                                p.x = paramStartX + dx.toInt()
                                p.y = paramStartY + dy.toInt()
                                try {
                                    windowManager.updateViewLayout(tv, p)
                                } catch (e: Exception) {
                                    // تجاهل: قد يكون العرض أُزيل
                                }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!dragging) toggleAgent()
                            true
                        }
                        else -> false
                    }
                }
            }

            try {
                windowManager.addView(tv, params)
                floatingView = tv
                floatingParams = params
            } catch (e: Exception) {
                toast("تعذّر إظهار الزر العائم: ${e.message}")
            }
        }
    }

    fun hideOverlay() {
        stopAgent()
        mainHandler.post { removeOverlayNow() }
    }

    private fun removeOverlayNow() {
        val v = floatingView ?: return
        try {
            windowManager.removeView(v)
        } catch (e: Exception) {
            // تجاهل
        }
        floatingView = null
        floatingParams = null
    }

    private fun setOverlayVisible(visible: Boolean) {
        mainHandler.post {
            floatingView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun setLabel(label: String) {
        mainHandler.post { floatingView?.text = label }
    }

    private fun toast(message: String) {
        mainHandler.post { Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show() }
    }

    // ------------------------------------------------------------------
    // التحكم في تشغيل/إيقاف الوكيل
    // ------------------------------------------------------------------

    private fun toggleAgent() {
        if (running.get()) stopAgent() else startAgent()
    }

    private fun startAgent() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = prefs.getString(KEY_API, "").orEmpty().trim()
        val task = prefs.getString(KEY_TASK, "").orEmpty().trim()
        if (apiKey.isEmpty() || task.isEmpty()) {
            toast("افتح التطبيق وأدخل مفتاح API والمهمة أولاً")
            return
        }
        if (!running.compareAndSet(false, true)) return
        setLabel("■")
        val t = Thread({ runLoop() }, "ai-agent-loop")
        workerThread = t
        t.start()
    }

    private fun stopAgent() {
        running.set(false)
        currentCall?.cancel()
        workerThread?.interrupt()
        setLabel("▶")
        setOverlayVisible(true)
    }

    private fun active(): Boolean =
        running.get() && workerThread === Thread.currentThread()

    private fun finishAgent(message: String) {
        if (workerThread !== Thread.currentThread()) return
        running.set(false)
        setLabel("▶")
        setOverlayVisible(true)
        toast(message)
    }

    private fun pause(ms: Long) {
        Thread.sleep(ms)
    }

    // ------------------------------------------------------------------
    // حلقة الوكيل (Agent Loop)
    // ------------------------------------------------------------------

    private fun runLoop() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = prefs.getString(KEY_API, "").orEmpty().trim()
        val model = prefs.getString(KEY_MODEL, DEFAULT_MODEL).orEmpty().trim()
            .ifEmpty { DEFAULT_MODEL }
        val task = prefs.getString(KEY_TASK, "").orEmpty().trim()

        val history = ArrayList<String>()
        var captureFailures = 0
        var parseFailures = 0
        var step = 1
        var message = "تم إيقاف الوكيل"

        try {
            while (step <= MAX_STEPS && active()) {
                val shot = captureScreenshot()
                if (shot == null) {
                    captureFailures++
                    if (captureFailures >= 3) throw AgentException("تعذّر التقاط لقطة الشاشة")
                    pause(STEP_DELAY_MS)
                    continue
                }
                captureFailures = 0

                val reply = callGemini(apiKey, model, task, history, shot, step)
                if (!active()) break

                val action = parseAction(reply)
                if (action == null) {
                    parseFailures++
                    if (parseFailures >= 3) {
                        throw AgentException("رد Gemini ليس بصيغة JSON صالحة: ${reply.take(120)}")
                    }
                    pause(STEP_DELAY_MS)
                    continue
                }
                parseFailures = 0

                val type = action.optString("action").lowercase()
                if (type == "done") {
                    message = "اكتملت المهمة ✅"
                    break
                }

                val ok = executeAction(type, action, shot)
                history.add(action.toString() + if (ok) "" else " (failed to execute)")
                step++
                pause(STEP_DELAY_MS)
            }
            if (step > MAX_STEPS && active()) {
                message = "تم بلوغ الحد الأقصى للخطوات ($MAX_STEPS)"
            }
        } catch (e: InterruptedException) {
            // تم الإيقاف يدوياً
        } catch (e: AgentException) {
            if (active()) message = e.message ?: "حدث خطأ"
        } catch (e: Exception) {
            if (active()) message = "خطأ: ${e.message}"
        } finally {
            finishAgent(message)
        }
    }

    // ------------------------------------------------------------------
    // لقطة الشاشة
    // ------------------------------------------------------------------

    private fun captureScreenshot(): Shot? {
        setOverlayVisible(false)
        try {
            Thread.sleep(250)
            val latch = CountDownLatch(1)
            val holder = AtomicReference<Bitmap?>(null)

            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val buffer = screenshot.hardwareBuffer
                            val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hw != null) {
                                holder.set(hw.copy(Bitmap.Config.ARGB_8888, false))
                                hw.recycle()
                            }
                            buffer.close()
                        } catch (e: Exception) {
                            holder.set(null)
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )

            if (!latch.await(10, TimeUnit.SECONDS)) return null
            val bitmap = holder.get() ?: return null
            return encodeShot(bitmap)
        } finally {
            setOverlayVisible(true)
        }
    }

    private fun encodeShot(bitmap: Bitmap): Shot {
        val realW = bitmap.width
        val realH = bitmap.height
        val scale = min(1.0, MAX_IMAGE_SIDE.toDouble() / max(realW, realH).toDouble())
        val sentW = (realW * scale).roundToInt().coerceAtLeast(1)
        val sentH = (realH * scale).roundToInt().coerceAtLeast(1)
        val scaled = if (scale < 1.0) {
            Bitmap.createScaledBitmap(bitmap, sentW, sentH, true)
        } else {
            bitmap
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
        if (scaled !== bitmap) scaled.recycle()
        bitmap.recycle()
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return Shot(b64, sentW, sentH, realW, realH)
    }

    // ------------------------------------------------------------------
    // الاتصال بـ Gemini API
    // ------------------------------------------------------------------

    private fun callGemini(
        apiKey: String,
        model: String,
        task: String,
        history: List<String>,
        shot: Shot,
        step: Int
    ): String {
        val historyText = if (history.isEmpty()) {
            "(none yet)"
        } else {
            history.takeLast(HISTORY_LIMIT).joinToString("\n")
        }
        val userText = "Task: $task\n" +
            "Step: $step of $MAX_STEPS\n" +
            "Screenshot size: ${shot.sentW}x${shot.sentH} pixels.\n" +
            "Previously executed actions (oldest first):\n$historyText\n\n" +
            "Look at the current screenshot and reply with the single next action as JSON only."

        val body = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("text", userText))
                                .put(
                                    JSONObject().put(
                                        "inline_data",
                                        JSONObject()
                                            .put("mime_type", "image/jpeg")
                                            .put("data", shot.base64)
                                    )
                                )
                        )
                )
            )
            put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.2)
                    .put("responseMimeType", "application/json")
            )
        }

        val request = Request.Builder()
            .url("$ENDPOINT$model:generateContent")
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        var attempt = 0
        while (true) {
            attempt++
            try {
                return executeRequest(request)
            } catch (e: RetryableException) {
                if (attempt >= 3 || !active()) throw AgentException(e.message ?: "خطأ في الشبكة")
                pause(3000L * attempt)
            }
        }
    }

    private fun executeRequest(request: Request): String {
        val call = http.newCall(request)
        currentCall = call
        val response = try {
            call.execute()
        } catch (e: java.io.IOException) {
            if (!active()) throw InterruptedException()
            throw RetryableException("تعذّر الاتصال بالإنترنت: ${e.message}")
        }
        response.use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = try {
                    JSONObject(raw).getJSONObject("error").optString("message")
                } catch (e: Exception) {
                    raw.take(200)
                }
                val full = "خطأ من Gemini (${resp.code}): $msg"
                if (resp.code == 429 || resp.code >= 500) throw RetryableException(full)
                throw AgentException(full)
            }
            val json = JSONObject(raw)
            val candidates = json.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                throw AgentException("لم يرجع Gemini أي رد (ربما حُجب المحتوى)")
            }
            val parts = candidates.getJSONObject(0)
                .optJSONObject("content")
                ?.optJSONArray("parts")
                ?: throw AgentException("رد Gemini فارغ")
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                sb.append(parts.getJSONObject(i).optString("text"))
            }
            return sb.toString()
        }
    }

    private fun parseAction(text: String): JSONObject? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val obj = JSONObject(text.substring(start, end + 1))
            if (obj.has("action")) obj else null
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // تنفيذ الإيماءات
    // ------------------------------------------------------------------

    private fun mapX(v: Double, shot: Shot): Float =
        (v * shot.realW / shot.sentW).coerceIn(0.0, (shot.realW - 1).toDouble()).toFloat()

    private fun mapY(v: Double, shot: Shot): Float =
        (v * shot.realH / shot.sentH).coerceIn(0.0, (shot.realH - 1).toDouble()).toFloat()

    private fun executeAction(type: String, a: JSONObject, shot: Shot): Boolean {
        return try {
            when (type) {
                "click" -> {
                    val path = Path().apply {
                        moveTo(mapX(a.getDouble("x"), shot), mapY(a.getDouble("y"), shot))
                    }
                    performGesture(path, 50L)
                }
                "long_press" -> {
                    val duration = a.optInt("duration", 1000).coerceIn(500, 5000).toLong()
                    val path = Path().apply {
                        moveTo(mapX(a.getDouble("x"), shot), mapY(a.getDouble("y"), shot))
                    }
                    performGesture(path, duration)
                }
                "swipe" -> {
                    val duration = a.optInt("duration", 500).coerceIn(50, 5000).toLong()
                    val path = Path().apply {
                        moveTo(mapX(a.getDouble("x1"), shot), mapY(a.getDouble("y1"), shot))
                        lineTo(mapX(a.getDouble("x2"), shot), mapY(a.getDouble("y2"), shot))
                    }
                    performGesture(path, duration)
                }
                "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                else -> false
            }
        } catch (e: org.json.JSONException) {
            false
        }
    }

    private fun performGesture(path: Path, durationMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)

        setOverlayVisible(false)
        try {
            Thread.sleep(120)
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        completed.set(true)
                        latch.countDown()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        latch.countDown()
                    }
                },
                null
            )
            if (!dispatched) return false
            latch.await(durationMs + 5000L, TimeUnit.MILLISECONDS)
            return completed.get()
        } finally {
            setOverlayVisible(true)
        }
    }
}
