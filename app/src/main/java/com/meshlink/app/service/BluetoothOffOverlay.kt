package com.meshlink.app.service

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.meshlink.app.BluetoothOffPopupActivity

/**
 * Displays a real, centered, dimmed-backdrop floating system popup over ANY app, Home screen,
 * or Quick Settings when Bluetooth is turned off while Always-on Emergency Mesh is active.
 * Uses Android 11+ WindowContext for TYPE_APPLICATION_OVERLAY and falls back to launching
 * [BluetoothOffPopupActivity] if WindowManager fails.
 */
object BluetoothOffOverlay {
    private const val TAG = "BluetoothOffOverlay"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeView: View? = null
    private var activeWm: WindowManager? = null

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun show(context: Context, isPreview: Boolean = false): Boolean {
        val appCtx = context.applicationContext
        if (!canShow(appCtx)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted; cannot draw system overlay")
            return false
        }
        mainHandler.post {
            showOnMain(appCtx, isPreview)
        }
        return true
    }

    fun dismiss(context: Context) {
        val appCtx = context.applicationContext
        mainHandler.post {
            dismissOnMain(appCtx)
        }
    }

    private fun overlayContext(appCtx: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = appCtx.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                return appCtx.createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            }
        }
        return appCtx
    }

    private fun showOnMain(appCtx: Context, isPreview: Boolean) {
        if (!canShow(appCtx)) return
        // Avoid flickering if the popup is already visible.
        if (activeView != null && !isPreview) return
        dismissOnMain(appCtx)

        val rawWinCtx = runCatching { overlayContext(appCtx) }.getOrDefault(appCtx)
        val winCtx = ContextThemeWrapper(rawWinCtx, android.R.style.Theme_DeviceDefault_Dialog)
        val wm = rawWinCtx.getSystemService(WindowManager::class.java)
            ?: appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm == null) {
            launchPopupActivityFallback(appCtx, isPreview)
            return
        }

        val density = winCtx.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val card = LinearLayout(winCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(22), dp(24), dp(20))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#181C20"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#2E3842"))
            }
            elevation = dp(12).toFloat()
        }

        val badge = TextView(winCtx).apply {
            text = if (isPreview) "EMERGENCY MESH ALERT (PREVIEW)" else "EMERGENCY MESH ALERT"
            setTextColor(Color.parseColor("#FF6B6B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
        }
        card.addView(badge)

        val title = TextView(winCtx).apply {
            text = "Bluetooth turned off — You left the mesh"
            setTextColor(Color.parseColor("#F5F7FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(8), 0, dp(10))
        }
        card.addView(title)

        val body = TextView(winCtx).apply {
            text = "Without Bluetooth, your phone is disconnected from MeshLink.\n\n" +
                "Keeping Bluetooth on is important in emergencies: your phone can receive urgent offline messages meant for you, and even when you are safe, it acts as a relay node forwarding messages for people nearby without internet or cell service."
            setTextColor(Color.parseColor("#C7D0D9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, 0, 0, dp(18))
        }
        card.addView(body)

        val enableBtn = Button(winCtx).apply {
            text = "Turn Bluetooth Back On"
            isAllCaps = false
            setTextColor(Color.parseColor("#081C1E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#38D9C0"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener {
                dismissOnMain(appCtx)
                if (!isPreview) {
                    val enableIntent = Intent(appCtx, BluetoothOffPopupActivity::class.java)
                        .putExtra(BluetoothOffPopupActivity.EXTRA_AUTO_ENABLE, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    runCatching { appCtx.startActivity(enableIntent) }
                }
            }
        }
        card.addView(
            enableBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val dismissBtn = Button(winCtx).apply {
            text = "Keep off for now"
            isAllCaps = false
            setTextColor(Color.parseColor("#A0ACB8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            setPadding(dp(12), dp(10), dp(12), dp(4))
            setOnClickListener { dismissOnMain(appCtx) }
        }
        card.addView(
            dismissBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        )

        val container = LinearLayout(winCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(20), dp(20), dp(20))
            addView(
                card,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val screenWidth = winCtx.resources.displayMetrics.widthPixels
        val dialogWidth = minOf(screenWidth - dp(24), dp(400))
        val params = WindowManager.LayoutParams(
            dialogWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.62f
        }

        try {
            wm.addView(container, params)
            activeView = container
            activeWm = wm
            Log.i(TAG, "Displayed system Bluetooth-off emergency popup")
        } catch (e: Exception) {
            Log.e(TAG, "WindowManager.addView failed; falling back to popup activity: ${e.message}", e)
            launchPopupActivityFallback(appCtx, isPreview)
        }
    }

    private fun launchPopupActivityFallback(appCtx: Context, isPreview: Boolean) {
        val intent = Intent(appCtx, BluetoothOffPopupActivity::class.java)
            .putExtra(BluetoothOffPopupActivity.EXTRA_PREVIEW, isPreview)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        runCatching { appCtx.startActivity(intent) }
            .onFailure { Log.e(TAG, "Popup activity fallback failed: ${it.message}", it) }
    }

    private fun dismissOnMain(appCtx: Context) {
        val view = activeView ?: return
        val wm = activeWm ?: appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        activeView = null
        activeWm = null
        if (wm != null) runCatching { wm.removeViewImmediate(view) }
    }
}
