package com.haz.settings

import android.animation.ValueAnimator
import android.app.Dialog
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Plugin settings: auto WebView switch, manual "Open WebView", clear cookies.
 * Built in code, no XML.
 *
 * ANDROID TV / remote friendly on purpose:
 *  - every row is focusable + clickable and paints a clearly visible focus
 *    highlight (accent stroke + tint + slight zoom),
 *  - the first row grabs focus as soon as the dialog opens on a TV,
 *  - D-pad UP/DOWN move the focus (manual fallback when the framework focus
 *    search finds nothing), OK / ENTER activate the focused row, BACK closes,
 *  - the toggle has no focus-stealing Switch widget - the whole card row
 *    toggles it, so the remote always has one big target per row.
 */
class SettingsDialog(context: Context, private val siteName: String, private val siteUrl: String) : Dialog(context) {

    private val accent = Color.parseColor("#4F8CFF")
    private val rowBg = Color.parseColor("#2A2A2D")
    private val focusBg = Color.parseColor("#2E3E62")
    private val subText = Color.parseColor("#A0A0A5")

    private lateinit var status: TextView
    private lateinit var toggle: ToggleView

    /** every interactive row, in visual order - drives the manual D-pad fallback */
    private val rows = mutableListOf<View>()

    private val isTv: Boolean = try {
        val uiMode = (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType
        uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
    } catch (e: Exception) {
        false
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    private fun round(color: Int, radius: Int, strokeColor: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (strokeColor != null) setStroke(dp(1), strokeColor)
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    /**
     * A remote-navigable row: visible focus highlight (swap-in drawable kept in tag)
     * + zoom, click via touch or OK button.
     */
    private fun focusableRow(resting: GradientDrawable, radius: Int, onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = resting
            tag = radius
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, focused ->
                val r = (v.tag as? Int) ?: 18
                v.background = if (focused) GradientDrawable().apply {
                    cornerRadius = dp(r).toFloat()
                    setColor(focusBg)
                    setStroke(dp(2), accent)
                } else {
                    resting
                }
                v.animate().scaleX(if (focused) 1.03f else 1f)
                    .scaleY(if (focused) 1.03f else 1f)
                    .setDuration(110).start()
            }
            rows.add(this)
        }
    }

    private fun centeredLabel(label: String, size: Float, color: Int) = text(label, size, color, true).apply {
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun ageLabel(ms: Long): String = when {
        ms < 60_000L -> "just now"
        ms < 3_600_000L -> "${ms / 60_000L}m ago"
        ms < 86_400_000L -> "${ms / 3_600_000L}h ago"
        else -> "${ms / 86_400_000L}d ago"
    }

    private fun refreshStatus() {
        val dlHost = "https://002.hindianimeszone.com/"
        val anySaved = CfStore.cookiesFor(siteUrl).isNotBlank() || CfStore.cookiesFor(dlHost).isNotBlank()
        val age = listOfNotNull(CfStore.cookieAgeMs(siteUrl), CfStore.cookieAgeMs(dlHost)).minOrNull()
        status.text = when {
            !anySaved -> "No cookies saved"
            age != null -> "Cookies saved - ${ageLabel(age)}"
            else -> "Cookies saved"
        }
        status.setTextColor(if (anySaved) Color.parseColor("#4CD964") else subText)
    }

    private fun openWebViewManually() {
        CoroutineScope(Dispatchers.Main).launch {
            val ok = CfBypass.showAndWait(siteUrl)
            refreshStatus()
            if (ok) Toast.makeText(context, "Cookies saved", Toast.LENGTH_SHORT).show()
        }
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(18))
            background = round(Color.parseColor("#1C1C1E"), 26)
        }
        root.addView(text(siteName.uppercase(), 12f, Color.parseColor("#9A9A9A")).apply { letterSpacing = 0.1f })
        root.addView(text("Settings", 22f, Color.WHITE, true))

        // ── Auto WebView card: the WHOLE row is the focus/click target ──
        toggle = ToggleView(context)
        toggle.checked = CfStore.autoWebView

        val card = focusableRow(round(rowBg, 18), 18) {
            toggle.flip()
            CfStore.autoWebView = toggle.checked
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(16), dp(16))
        }
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(text("Auto WebView", 17f, Color.WHITE, true))
        labels.addView(text("Opens automatically when a download page is bot-walled", 12.5f, subText))
        card.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(toggle, LinearLayout.LayoutParams(dp(60), dp(34)))
        root.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })

        status = text("", 13.5f, subText)
        root.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14); marginStart = dp(4) })
        refreshStatus()

        root.addView(focusableRow(round(accent, 16), 16) { openWebViewManually() }.apply {
            setPadding(dp(14), dp(13), dp(14), dp(13))
            addView(centeredLabel("Open WebView", 16.5f, Color.WHITE))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })

        root.addView(focusableRow(round(Color.TRANSPARENT, 16, Color.parseColor("#3A3A3C")), 16) {
            CfStore.clear()
            refreshStatus()
            Toast.makeText(context, "Cookies cleared", Toast.LENGTH_SHORT).show()
        }.apply {
            setPadding(dp(14), dp(13), dp(14), dp(13))
            addView(centeredLabel("Clear cookies", 16.5f, accent))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        root.addView(focusableRow(round(Color.TRANSPARENT, 16, Color.parseColor("#3A3A3C")), 16) {
            WvLogDialog(context).show()
        }.apply {
            setPadding(dp(14), dp(13), dp(14), dp(13))
            addView(centeredLabel("WebView log  (${WvLog.lineCount()})", 16.5f, Color.WHITE))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        root.addView(focusableRow(round(Color.TRANSPARENT, 16), 16) { dismiss() }.apply {
            setPadding(dp(14), dp(13), dp(14), dp(13))
            addView(centeredLabel("Close", 16.5f, accent))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })

        setContentView(root)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // never allow a non-focusable window - that would kill remote navigation
        window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    }

    override fun show() {
        super.show()
        window?.setLayout(
            minOf((context.resources.displayMetrics.widthPixels * 0.9).toInt(), dp(560)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        // TV: put the focus on the first row right away so the remote works immediately
        if (isTv) {
            val first = rows.firstOrNull()
            first?.post { first.requestFocus() }
        }
    }

    /** Manual focus order: next/previous row, wrapping around. */
    private fun moveFocus(delta: Int) {
        if (rows.isEmpty()) return
        val cur = rows.indexOfFirst { it.hasFocus() }
        val next = if (cur < 0) 0 else (cur + delta + rows.size) % rows.size
        rows[next].requestFocus()
    }

    /**
     * Fallback D-pad handling. Normal case: the framework focus search already
     * moved the focus and consumed the key before this runs. If it did not
     * (no focused view yet / no focusable found in that direction), we do it
     * ourselves so the remote can never get stuck.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { moveFocus(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { moveFocus(1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                rows.firstOrNull { it.hasFocus() }?.performClick()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Small drawn on/off switch (no Switch widget -> no focus quirks on TV). */
    private inner class ToggleView(ctx: Context) : View(ctx) {
        private val trackOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        private val trackOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#48484A") }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        var checked: Boolean = false
            set(value) {
                field = value
                animateThumb()
            }

        /** 0 = off, 1 = on - animated. */
        private var pos = 0f

        fun flip() {
            checked = !checked
        }

        private fun animateThumb() {
            val target = if (checked) 1f else 0f
            ValueAnimator.ofFloat(pos, target).apply {
                duration = 160
                addUpdateListener { a ->
                    pos = a.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat()
            val w = width.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h / 2f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, if (pos > 0.5f) trackOn else trackOff)
            val pad = dp(3)
            val thumbR = r - pad
            val cx = pad + thumbR + pos * (w - 2 * pad - 2 * thumbR)
            canvas.drawCircle(cx, r, thumbR, thumbPaint)
        }
    }
}
