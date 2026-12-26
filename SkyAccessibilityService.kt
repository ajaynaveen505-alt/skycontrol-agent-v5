package com.skycontrol.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class SkyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: SkyAccessibilityService? = null
        @Volatile var abortRequested: Boolean = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var pillContainer: LinearLayout? = null
    private var pillStatus: TextView? = null
    private var tapRingView: View? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        attachFloatingPill()
    }

    private fun attachFloatingPill() {
        if (pillContainer != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#DD0F172A"))
            cornerRadius = 48f
            setStroke(3, Color.parseColor("#38BDF8"))
        }

        val statusView = TextView(this).apply {
            text = "Sky v5: Ready"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(24, 12, 16, 12)
        }
        pillStatus = statusView

        val stopBtn = Button(this).apply {
            text = "STOP"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#DC2626"))
            setPadding(20, 8, 20, 8)
            setOnClickListener {
                abortRequested = true
                LiveForegroundService.stop(this@SkyAccessibilityService)
                AgentOrchestrator.stop()
            }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            addView(statusView)
            addView(stopBtn)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 20
            y = 140
        }

        runCatching {
            wm.addView(container, params)
            pillContainer = container
        }
    }

    fun updateOverlayStatus(text: String) {
        mainHandler.post { pillStatus?.text = text.take(30) }
    }

    private fun flashTapRing(x: Float, y: Float) {
        val wm = windowManager ?: return
        mainHandler.post {
            removeTapRing()
            val size = 80
            val ring = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#4438BDF8"))
                    setStroke(6, Color.parseColor("#38BDF8"))
                }
            }
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = (x - size / 2f).toInt()
                this.y = (y - size / 2f).toInt()
            }
            runCatching {
                wm.addView(ring, params)
                tapRingView = ring
                mainHandler.postDelayed({ removeTapRing() }, 420L)
            }
        }
    }

    private fun removeTapRing() {
        tapRingView?.let { runCatching { windowManager?.removeView(it) } }
        tapRingView = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() {
        abortRequested = true
        LiveForegroundService.stop(this)
    }

    override fun onDestroy() {
        removeTapRing()
        pillContainer?.let { runCatching { windowManager?.removeView(it) } }
        pillContainer = null
        instance = null
        super.onDestroy()
    }

    fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    fun dumpScreenSummary(maxNodes: Int = 80): String {
        val root = rootInActiveWindow ?: return "NO_WINDOW"
        val sb = StringBuilder()
        var count = 0
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || count >= maxNodes) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val label = node.text ?: node.contentDescription
            val id = node.viewIdResourceName?.substringAfterLast('/')
            if (!label.isNullOrBlank() || node.isClickable || node.isEditable) {
                sb.append("#$count ")
                if (node.isEditable) sb.append("[INPUT] ")
                if (node.isClickable) sb.append("[CLICK] ")
                if (!id.isNullOrBlank()) sb.append("id=$id ")
                sb.append("\"$label\" @(${rect.centerX()},${rect.centerY()})\n")
                count++
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return sb.toString().ifBlank { "EMPTY_TREE" }
    }

    suspend fun captureFrame(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return suspendCancellableCoroutine { cont ->
            runCatching {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hw = screenshot.hardwareBuffer
                            val bmp = Bitmap.wrapHardwareBuffer(hw, screenshot.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                            hw.close()
                            if (cont.isActive) cont.resume(bmp)
                        }
                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            }.onFailure { if (cont.isActive) cont.resume(null) }
        }
    }

    suspend fun tapAsync(x: Float, y: Float, durationMs: Long = 75L): Boolean {
        flashTapRing(x, y)
        return suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
            val ok = dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!ok && cont.isActive) cont.resume(false)
        }
    }

    suspend fun scrollAsync(down: Boolean): Boolean = suspendCancellableCoroutine { cont ->
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val startY = if (down) dm.heightPixels * 0.78f else dm.heightPixels * 0.25f
        val endY = if (down) dm.heightPixels * 0.22f else dm.heightPixels * 0.78f
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 280)
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null
        )
        if (!ok && cont.isActive) cont.resume(false)
    }

    fun typeIntoFocused(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
