package com.haz.settings

import android.app.Dialog
import android.app.UiModeManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-memory logger that records ONLY WebView-decision events, so it can answer
 * "why did the WebView not open?" from inside Settings:
 *
 *   cfGet       every request: url, cookies sent, status, blocked verdict
 *   isBlocked   which marker / status triggered the block verdict
 *   solveOnce   EVERY reason the WebView was or was not opened (fresh-cookie
 *               guard, auto switch off, try budget, no activity, result)
 *   WebView     dialog lifecycle: opened, page loads, errors, verified, dismissed
 *   load        how many download links were parsed from the details page
 *   loadLinks   which download urls arrived and what each page contained
 *   Extractor   which server extractor ran on which url
 *
 * Ring buffer (last [MAX_LINES] lines), thread safe, mirrored to logcat under
 * the "WvLog" tag. Nothing else in the app logs here - the log stays clean.
 */
object WvLog {
    private const val MAX_LINES = 800
    private val buf = ArrayDeque<String>()
    private val lock = Any()
    private val fmt = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)

    fun i(tag: String, msg: String) = add("I", tag, msg)
    fun e(tag: String, msg: String) = add("E", tag, msg)

    private fun add(level: String, tag: String, msg: String) {
        val line = "${fmt.format(Date())} $level/$tag: $msg"
        synchronized(lock) {
            buf.addLast(line)
            while (buf.size > MAX_LINES) buf.removeFirst()
        }
        runCatching { android.util.Log.d("WvLog", "$level/$tag: $msg") }
    }

    fun dump(): String = synchronized(lock) { buf.joinToString("\n") }
    fun lineCount(): Int = synchronized(lock) { buf.size }
    fun clear() = synchronized(lock) { buf.clear() }

    /** Cookie header -> comma separated cookie NAMES only (values are never logged). */
    fun cookieNames(cookies: String): String =
        cookies.split(";")
            .map { it.trim().substringBefore("=").trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(", ")
            .ifBlank { "none" }
}

/**
 * Viewer for [WvLog]: scrollable monospace log + Copy / Clear / Close.
 * Built in code, no XML. TV/remote friendly: every button is a focusable
 * row with a visible focus highlight, D-pad UP/DOWN cycle them, OK/ENTER
 * activate, BACK closes.
 */
class WvLogDialog(context: Context) : Dialog(context) {

    private val accent = Color.parseColor("#4F8CFF")
    private val rowBg = Color.parseColor("#2A2A2D")
    private val focusBg = Color.parseColor("#2E3E62")
    private val subText = Color.parseColor("#A0A0A5")

    private lateinit var logText: TextView
    private lateinit var countLabel: TextView
    private lateinit var scroll: ScrollView

    /** every interactive button, in visual order - drives the manual D-pad fallback */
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

    private fun refresh() {
        val dump = WvLog.dump()
        logText.text = dump.ifBlank { "(empty - no WebView events yet.\nOpen a movie/episode first, then come back.)" }
        countLabel.text = "${WvLog.lineCount()} lines - Copy sends the whole log to the clipboard"
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun buttonRow(label: String, resting: GradientDrawable, onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = resting
            tag = resting
            setPadding(dp(10), dp(12), dp(10), dp(12))
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, focused ->
                v.background = if (focused) GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(focusBg)
                    setStroke(dp(2), accent)
                } else {
                    v.tag as GradientDrawable
                }
                v.animate().scaleX(if (focused) 1.04f else 1f)
                    .scaleY(if (focused) 1.04f else 1f)
                    .setDuration(110).start()
            }
            addView(TextView(context).apply {
                text = label
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
            })
            rows.add(this)
        }
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = round(Color.parseColor("#1C1C1E"), 26)
        }

        root.addView(TextView(context).apply {
            text = "DIAGNOSTICS"
            setTextColor(Color.parseColor("#9A9A9A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0.1f
        })
        root.addView(TextView(context).apply {
            text = "WebView log"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTypeface(typeface, Typeface.BOLD)
        })

        countLabel = TextView(context).apply {
            setTextColor(subText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        root.addView(countLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        logText = TextView(context).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#C9CDD6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = round(Color.parseColor("#121216"), 12)
        }
        scroll = ScrollView(context).apply { isFocusable = false }
        scroll.addView(logText)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(380)
        ).apply { topMargin = dp(12) })

        // ── buttons: Copy / Clear / Close ────────────────────────────────
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        btnRow.addView(
            buttonRow("Copy", round(accent, 14)) { copyLog() }, lp
        )
        btnRow.addView(
            buttonRow("Clear", round(Color.TRANSPARENT, 14, Color.parseColor("#3A3A3C"))) {
                WvLog.clear()
                refresh()
                Toast.makeText(context, "Log cleared", Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        )
        btnRow.addView(
            buttonRow("Close", round(rowBg, 14)) { dismiss() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(btnRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        setContentView(root)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        refresh()
    }

    private fun copyLog() {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("wvlog", WvLog.dump()))
            Toast.makeText(context, "Log copied (${WvLog.lineCount()} lines)", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(context, "Copy failed: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun show() {
        super.show()
        window?.setLayout(
            minOf((context.resources.displayMetrics.widthPixels * 0.92).toInt(), dp(640)),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (isTv) {
            val first = rows.firstOrNull()
            first?.post { first.requestFocus() }
        }
    }

    /** Manual focus order fallback (same approach as SettingsDialog). */
    private fun moveFocus(delta: Int) {
        if (rows.isEmpty()) return
        val cur = rows.indexOfFirst { it.hasFocus() }
        val next = if (cur < 0) 0 else (cur + delta + rows.size) % rows.size
        rows[next].requestFocus()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> { moveFocus(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> { moveFocus(1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                rows.firstOrNull { it.hasFocus() }?.performClick()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}
