package com.anikage.settings

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.type.TypeReference
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.WeakHashMap

data class ScheduleEntry(
    val episode: Int,
    val airingAt: Long,
    val slug: String?,
    val title: String?,
    val totalEps: Int?,
    val poster: String?
)

data class ScheduleDay(
    val name: String,
    val dateKey: String?,
    val entries: List<ScheduleEntry>
)

// ------------------------------------------------------------------
// REST schedule (/api/media/anime/schedule) — a JSON array whose first
// element is a header {id, weekStart, weekEnd} and the rest are weekday
// buckets {day, schedule:[{episode, airingAt, media}]}.
// ------------------------------------------------------------------
data class AniKageScheduleBucket(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("weekStart") val weekStart: Long? = null,
    @JsonProperty("weekEnd") val weekEnd: Long? = null,
    @JsonProperty("day") val day: String? = null,
    @JsonProperty("schedule") val schedule: List<AniKageScheduleAiring>? = null
)

data class AniKageScheduleAiring(
    @JsonProperty("episode") val episode: Int = 0,
    @JsonProperty("airingAt") val airingAt: Long = 0L,
    @JsonProperty("media") val media: AniKageScheduleMedia? = null
)

data class AniKageScheduleMedia(
    @JsonProperty("anilistId") val anilistId: Int? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("title") val title: AniKageScheduleTitle? = null,
    @JsonProperty("episodes") val episodes: Int? = null,
    @JsonProperty("coverImage") val coverImage: AniKageScheduleCover? = null
)

data class AniKageScheduleTitle(
    @JsonProperty("english") val english: String? = null,
    @JsonProperty("romaji") val romaji: String? = null,
    @JsonProperty("userPreferred") val userPreferred: String? = null
)

data class AniKageScheduleCover(
    @JsonProperty("extraLarge") val extraLarge: String? = null,
    @JsonProperty("large") val large: String? = null
)

private data class TvFocusSpec(val cornerRadius: Int, val scale: Float, val borderColor: Int)

class ScheduleScreen(context: Context) : Dialog(context, android.R.style.Theme_Black_NoTitleBar) {

    companion object {
        private const val SCHEDULE_URL = "https://anikage.cc/api/media/anime/schedule"
        private val ACCENT = Color.parseColor("#7C5CFF")
        private val ACCENT_SOFT = Color.parseColor("#241D3D")
        private val CARD = Color.parseColor("#17171A")
        private val CARD_2 = Color.parseColor("#1C1C21")
        private val CARD_FOCUSED = Color.parseColor("#262630")
        private val TEXT_PRIMARY = Color.WHITE
        private val TEXT_SECONDARY = Color.parseColor("#9C9CA5")
        private val TEXT_DIM = Color.parseColor("#6E6E78")
        private val RELEASED_GREEN = Color.parseColor("#5AD07A")
        private val RELEASED_BG = Color.parseColor("#1D3326")
        private val TODAY_BG = Color.parseColor("#2A2344")
        private val DAY_NAMES = mapOf(
            "Saturday" to Calendar.SATURDAY,
            "Sunday" to Calendar.SUNDAY,
            "Monday" to Calendar.MONDAY,
            "Tuesday" to Calendar.TUESDAY,
            "Wednesday" to Calendar.WEDNESDAY,
            "Thursday" to Calendar.THURSDAY,
            "Friday" to Calendar.FRIDAY
        )
    }

    private lateinit var listContainer: LinearLayout
    private lateinit var listScroll: ScrollView
    private lateinit var loaderBox: LinearLayout
    private lateinit var loader: ProgressBar
    private lateinit var errorBox: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var tabsScroll: HorizontalScrollView
    private lateinit var tabsRow: LinearLayout
    private lateinit var backButton: ImageView
    private lateinit var retryButton: TextView
    private lateinit var subtitleView: TextView

    private val tabViews = LinkedHashMap<String, TextView>()
    private var allDays: List<ScheduleDay> = emptyList()
    private var selectedDay: String? = null

    /** Epoch seconds of the single next episode to air across the whole
     *  schedule; the matching card is badged "UP NEXT", every other future
     *  episode is "UPCOMING". Null while loading or when nothing is pending. */
    private var upNextAiringAt: Long? = null

    private class TimerChip(val view: TextView, val targetMillis: Long)

    private val timerChips = mutableListOf<TimerChip>()
    private val tickHandler = Handler(Looper.getMainLooper())
    private val tickRunnable = object : Runnable {
        override fun run() {
            updateTimerChips()
            tickHandler.postDelayed(this, 1000L)
        }
    }

    private val tvFocusSpecs = WeakHashMap<View, TvFocusSpec>()
    private val tvFocusBase = WeakHashMap<View, Drawable>()

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    private fun round(color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
    }

    // ------------------------------------------------------------------
    // TV focus: every interactive view gets an accent outline + a slight
    // scale-up when focused, and tabs scroll themselves into view.
    // ------------------------------------------------------------------
    private fun enableTvFocus(view: View, cornerRadius: Int, scale: Float = 0f, borderColor: Int = ACCENT) {
        tvFocusSpecs[view] = TvFocusSpec(cornerRadius, scale, borderColor)
        view.isFocusable = true
        view.setOnFocusChangeListener { v, hasFocus ->
            if (v.isInTouchMode) return@setOnFocusChangeListener
            if (hasFocus) {
                applyTvFocus(v)
                onFocusGained(v)
            } else clearTvFocus(v)
        }
    }

    private fun applyTvFocus(view: View) {
        val spec = tvFocusSpecs[view] ?: return
        val base = tvFocusBase.getOrPut(view) { view.background }
        view.background = LayerDrawable(arrayOf(
            if (base == null) round(CARD_FOCUSED, spec.cornerRadius) else base,
            GradientDrawable().apply {
                cornerRadius = dp(spec.cornerRadius).toFloat()
                setStroke(dp(3), spec.borderColor)
            }
        ))
        if (spec.scale > 1f) {
            view.animate().scaleX(spec.scale).scaleY(spec.scale).setDuration(120).start()
        }
    }

    private fun clearTvFocus(view: View) {
        tvFocusBase[view]?.let { view.background = it }
        val spec = tvFocusSpecs[view]
        if (spec != null && spec.scale > 1f) {
            view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
    }

    /** Hook for views that need side effects while focused (tab auto-scroll). */
    private var focusHook: ((View) -> Unit)? = null
    private fun onFocusGained(view: View) {
        focusHook?.invoke(view)
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun todayName(): String {
        val dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
        return DAY_NAMES.entries.firstOrNull { it.value == dow }?.key ?: ""
    }

    private fun timeOf(epochSec: Long): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = epochSec * 1000
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val amPm = if (hour < 12) "AM" else "PM"
        val h12 = if (hour % 12 == 0) 12 else hour % 12
        return String.format(Locale.US, "%d:%02d %s", h12, minute, amPm)
    }

    private fun startTicks() {
        stopTicks()
        tickHandler.post(tickRunnable)
    }

    private fun stopTicks() {
        tickHandler.removeCallbacks(tickRunnable)
    }

    private fun updateTimerChips() {
        val now = System.currentTimeMillis()
        timerChips.forEach { chip ->
            val seconds = (chip.targetMillis - now) / 1000
            if (seconds <= 0) {
                chip.view.text = "Released"
                chip.view.setTextColor(RELEASED_GREEN)
                chip.view.background = round(RELEASED_BG, 8)
            } else {
                val d = seconds / 86400
                val h = (seconds % 86400) / 3600
                val m = (seconds % 3600) / 60
                val s = seconds % 60
                chip.view.text = if (d > 0) {
                    String.format(Locale.US, "%dd %02d:%02d:%02d", d, h, m, s)
                } else {
                    String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
                }
                chip.view.setTextColor(ACCENT)
                chip.view.background = round(ACCENT_SOFT, 8)
            }
        }
    }

    private fun setLoading(loading: Boolean) {
        loaderBox.visibility = if (loading) View.VISIBLE else View.GONE
        errorBox.visibility = View.GONE
        if (loading) {
            listScroll.visibility = View.GONE
            tabsScroll.visibility = View.GONE
        } else {
            listScroll.visibility = View.VISIBLE
            tabsScroll.visibility = View.VISIBLE
        }
    }

    private fun showError(message: String) {
        stopTicks()
        loaderBox.visibility = View.GONE
        listScroll.visibility = View.GONE
        tabsScroll.visibility = View.GONE
        errorText.text = message
        errorBox.visibility = View.VISIBLE
        retryButton.requestFocus()
        focusHook = null
    }

    // ------------------------------------------------------------------
    // Schedule data: the REST endpoint returns a JSON array whose first
    // element is a header ({id:"schedule", weekStart, weekEnd}) and the
    // remaining elements are weekday buckets {day, schedule:[{episode,
    // airingAt, media}]}. The server buckets by JST weekday; we re-bucket
    // by the viewer's own weekday so every tab and air time matches the
    // local clock.
    // ------------------------------------------------------------------
    private fun parseSchedule(raw: String): List<ScheduleDay>? {
        val buckets = runCatching {
            mapper.readValue(raw, object : TypeReference<List<AniKageScheduleBucket>>() {})
        }.getOrNull() ?: return null

        val localFormat = SimpleDateFormat("MMM d", Locale.US)
        val byDow = mutableMapOf<Int, MutableList<ScheduleEntry>>()
        buckets.forEach { bucket ->
            if (bucket.day.isNullOrBlank()) return@forEach // skip the header element
            bucket.schedule.orEmpty().forEach { airing ->
                val media = airing.media ?: return@forEach
                val titleMap = media.title
                val cover = media.coverImage
                val entry = ScheduleEntry(
                    episode = airing.episode,
                    airingAt = airing.airingAt,
                    slug = media.slug,
                    title = titleMap?.english?.ifBlank { null }
                        ?: titleMap?.romaji
                        ?: titleMap?.userPreferred,
                    totalEps = media.episodes,
                    poster = cover?.extraLarge ?: cover?.large
                )
                val cal = Calendar.getInstance().apply { timeInMillis = entry.airingAt * 1000 }
                byDow.getOrPut(cal.get(Calendar.DAY_OF_WEEK)) { mutableListOf() }.add(entry)
            }
        }
        // Same tab order as the site: Saturday through Friday.
        val order = listOf(
            Calendar.SATURDAY, Calendar.SUNDAY, Calendar.MONDAY, Calendar.TUESDAY,
            Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY
        )
        return order.map { dow ->
            val name = DAY_NAMES.entries.firstOrNull { it.value == dow }?.key.orEmpty()
            val entries = byDow[dow].orEmpty().sortedBy { it.airingAt }
            ScheduleDay(
                name,
                entries.minOfOrNull { it.airingAt }?.let { localFormat.format(Date(it * 1000)) },
                entries
            )
        }
    }

    /** Epoch seconds of local midnight: episodes that aired before today are
     *  history, not schedule, so they are dropped from every day tab. */
    private fun startOfTodaySec(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis / 1000
    }

    /** Small pill badge rendered next to a card title. */
    private fun badge(label: String, bg: Int, fg: Int): TextView = TextView(context).apply {
        text = label
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        setTypeface(typeface, Typeface.BOLD)
        letterSpacing = 0.08f
        background = round(bg, 6)
        setPadding(dp(7), dp(2), dp(7), dp(2))
    }

    // ------------------------------------------------------------------
    // Day tabs: pill per weekday with date + episode count. Tabs keep
    // themselves centered while the D-pad walks across them.
    // ------------------------------------------------------------------
    private fun buildDayTabs() {
        tabsRow.removeAllViews()
        tabViews.clear()
        focusHook = { v ->
            val tab = v as? TextView
            if (tab != null && tab.parent === tabsRow) {
                tabsScroll.smoothScrollTo(maxOf(0, tab.left - tabsScroll.width / 2 + tab.width / 2), 0)
            }
        }
        allDays.forEach { day ->
            val tab = TextView(context).apply {
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(typeface, Typeface.BOLD)
                isClickable = true
                isFocusable = true
                setOnClickListener { showDay(day.name) }
            }
            enableTvFocus(tab, 12, scale = 1.06f, borderColor = Color.WHITE)
            tabViews[day.name] = tab
            tabsRow.addView(tab, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
        }
    }

    private fun loadSchedule() {
        setLoading(true)
        stopTicks()
        CoroutineScope(Dispatchers.Main).launch {
            val raw = runCatching {
                app.get(
                    SCHEDULE_URL,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to "https://anikage.cc/",
                        "Accept" to "application/json"
                    )
                ).text
            }.getOrNull()
            if (!isShowing) return@launch
            val days = raw?.let { runCatching { parseSchedule(it) }.getOrNull() }
            if (days.isNullOrEmpty() || days.all { it.entries.isEmpty() }) {
                showError("Could not load the schedule.\nCheck your connection and try again.")
            } else {
                // Keep only episodes that have not aired before today: upcoming
                // releases plus anything that aired today. Older entries are
                // history, not schedule — the site calendar shows everything,
                // which is what we do not want. Empty days are dropped so only
                // weekdays with pending releases get a tab.
                val nowSec = System.currentTimeMillis() / 1000
                val todayStart = startOfTodaySec()
                val dayFormat = SimpleDateFormat("MMM d", Locale.US)
                val filtered = days.mapNotNull { day ->
                    val kept = day.entries.filter { it.airingAt >= todayStart }
                    if (kept.isEmpty()) null else day.copy(
                        entries = kept,
                        // dateKey must reflect the first upcoming episode on this
                        // weekday, not the stale pre-filter minimum that could
                        // point at a date already in the past.
                        dateKey = kept.minOfOrNull { it.airingAt }
                            ?.let { dayFormat.format(Date(it * 1000)) }
                    )
                }
                if (filtered.isEmpty()) {
                    showError("No upcoming releases in the schedule window.")
                } else {
                    // The single next episode to air across the whole schedule.
                    upNextAiringAt = filtered.flatMap { it.entries }
                        .filter { it.airingAt > nowSec }
                        .minOfOrNull { it.airingAt }
                    allDays = filtered
                    buildDayTabs()
                    selectedDay = filtered.firstOrNull { it.name == todayName() }?.name
                        ?: filtered.first().name
                    setLoading(false)
                    showDay(selectedDay!!)
                    startTicks()
                    // D-pad users land on the selected day tab, ready to navigate.
                    tabViews[selectedDay]?.post {
                        tabViews[selectedDay]?.let { tv ->
                            tv.requestFocus()
                            tabsScroll.smoothScrollTo(maxOf(0, tv.left - tabsScroll.width / 2 + tv.width / 2), 0)
                        }
                    }
                }
            }
        }
    }

    private fun styleTab(day: ScheduleDay) {
        val tv = tabViews[day.name] ?: return
        val selected = day.name == selectedDay
        val isToday = day.name == todayName()
        tv.text = buildString {
            append(day.name.take(3).uppercase())
            day.dateKey?.let { append(" $it") }
        }
        tv.setTextColor(if (selected) Color.WHITE else if (isToday) ACCENT else TEXT_SECONDARY)
        tv.background = when {
            selected -> round(ACCENT, 12)
            isToday -> round(TODAY_BG, 12)
            else -> round(CARD_2, 12)
        }
        tv.setPadding(dp(12), dp(7), dp(12), dp(7))
        if (tv.isFocused && !tv.isInTouchMode) {
            tvFocusBase[tv] = tv.background
            applyTvFocus(tv)
        }
    }

    private fun showDay(name: String) {
        val day = allDays.firstOrNull { it.name == name } ?: return
        selectedDay = name
        allDays.forEach { styleTab(it) }

        timerChips.clear()
        listContainer.removeAllViews()
        listScroll.scrollTo(0, 0)
        listScroll.visibility = View.VISIBLE

        val isToday = name == todayName()

        // Day headline with a TODAY badge.
        val headline = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        headline.addView(
            text(
                buildString {
                    append(name.uppercase())
                    day.dateKey?.let { append(" $it") }
                },
                13f, if (isToday) ACCENT else TEXT_PRIMARY, true
            ).apply { letterSpacing = 0.08f }
        )
        if (isToday) {
            headline.addView(
                text("TODAY", 9f, ACCENT, true).apply {
                    letterSpacing = 0.14f
                    background = round(TODAY_BG, 8)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            )
        }
        headline.addView(View(context), LinearLayout.LayoutParams(0, 0, 1f))
        headline.addView(
            text("${day.entries.size} EP", 11f, TEXT_DIM, true)
        )
        listContainer.addView(headline)

        if (day.entries.isEmpty()) {
            listContainer.addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(28), dp(4), dp(28))
                    addView(text("No releases scheduled", 13f, TEXT_SECONDARY, true).apply {
                        gravity = Gravity.CENTER
                    })
                    addView(text("This day has no episodes on the calendar.", 11f, TEXT_DIM).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, dp(5), 0, 0)
                    })
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        } else {
            val nowSec = System.currentTimeMillis() / 1000
            day.entries.forEach { entry ->
                val released = entry.airingAt <= nowSec
                val isUpNext = !released && entry.airingAt == upNextAiringAt
                listContainer.addView(
                    scheduleCard(entry, released, isUpNext),
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                )
            }
        }
        updateTimerChips()
    }

    private fun scheduleCard(entry: ScheduleEntry, released: Boolean, isUpNext: Boolean): View {
        val card = FrameLayout(context).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = round(CARD_2, 16)
            isFocusable = true
        }

        // Status strip on the left edge: green when released, accent while waiting.
        card.addView(
            View(context).apply { background = round(if (released) RELEASED_GREEN else ACCENT, 3) },
            FrameLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
        )

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }
        card.addView(row, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val poster = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(8).toFloat())
                }
            }
            background = round(CARD, 8)
        }
        row.addView(poster, LinearLayout.LayoutParams(dp(52), dp(74)))

        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
        })

        // Line 1: chip with EP number + live countdown (or Released).
        val chipLabel = if (released) "Released" else "EP ${entry.episode}"
        val timerView = TextView(context).apply {
            text = chipLabel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (released) RELEASED_GREEN else ACCENT)
            background = round(if (released) RELEASED_BG else ACCENT_SOFT, 8)
            setPadding(dp(7), dp(3), dp(7), dp(3))
        }
        if (!released) timerChips.add(TimerChip(timerView, entry.airingAt * 1000))
        col.addView(timerView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(5) })

        // Line 2: title + UP NEXT / UPCOMING badge.
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(text(entry.title ?: "Unknown", 14.5f, TEXT_PRIMARY, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            lineHeight = dp(19)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (!released) {
            val b = if (isUpNext) badge("UP NEXT", ACCENT, Color.WHITE)
                    else badge("UPCOMING", ACCENT_SOFT, ACCENT)
            titleRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
        }
        col.addView(titleRow)

        // Line 3: episode progress + air time.
        val metaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, 0)
        }
        val epLine = buildString {
            append("EP ${entry.episode}")
            entry.totalEps?.takeIf { it > 0 }?.let { append("/$it") }
        }
        metaRow.addView(text(epLine, 11f, TEXT_SECONDARY))
        metaRow.addView(
            text("•", 11f, TEXT_DIM).apply { setPadding(dp(6), 0, dp(6), 0) }
        )
        metaRow.addView(text(timeOf(entry.airingAt), 12f, ACCENT, true))
        col.addView(metaRow)

        entry.poster?.let { loadPoster(it, poster) }
        enableTvFocus(card, 16, scale = 1.015f, borderColor = ACCENT)
        return card
    }

    private fun loadPoster(url: String, target: ImageView) {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val bytes = app.get(url).body.bytes()
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                withContext(Dispatchers.Main) {
                    if (isShowing && bitmap != null) target.setImageBitmap(bitmap)
                }
            }
        }
    }

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        // Thin accent strip across the very top.
        root.addView(View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(ACCENT, Color.parseColor("#4A3AA8"), Color.BLACK)
            )
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)))

        // Header: back button + title + date subtitle.
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(14), dp(8))
            setBackgroundColor(Color.BLACK)
        }
        backButton = ImageView(context).apply {
            setImageDrawable(BackIcon())
            background = round(CARD_2, 20)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(11), dp(11), dp(11), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener { dismiss() }
        }
        enableTvFocus(backButton, 20, scale = 1.08f, borderColor = Color.WHITE)
        bar.addView(backButton, LinearLayout.LayoutParams(dp(40), dp(40)))

        val titleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(text("ANIKAGE", 9f, ACCENT, true).apply { letterSpacing = 0.16f })
        titleCol.addView(text("Schedule", 18f, TEXT_PRIMARY, true))
        bar.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(12)
        })

        subtitleView = text("", 10f, TEXT_DIM)
        subtitleView.setPadding(0, dp(1), 0, 0)
        titleCol.addView(subtitleView)

        val todayDate = SimpleDateFormat("EEE, MMM d", Locale.US).format(Date())
        val tzLabel = TimeZone.getDefault().getDisplayName(false, TimeZone.SHORT, Locale.US)
        subtitleView.text = "Air times in your timezone ($tzLabel)  •  $todayDate"

        root.addView(bar)

        root.addView(View(context).apply { setBackgroundColor(Color.parseColor("#222226")) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        // Day tabs.
        tabsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.BLACK)
        }
        tabsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        tabsScroll.addView(tabsRow)
        root.addView(tabsScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(View(context).apply { setBackgroundColor(Color.parseColor("#222226")) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        val body = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }

        listScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(20))
        }
        listScroll.addView(listContainer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        body.addView(listScroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        loaderBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        loader = ProgressBar(context)
        loaderBox.addView(loader)
        loaderBox.addView(text("Loading schedule…", 12f, TEXT_SECONDARY).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        body.addView(loaderBox, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        errorBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        errorText = text("", 13f, TEXT_SECONDARY).apply { gravity = Gravity.CENTER }
        errorBox.addView(errorText)
        retryButton = text("Retry", 14f, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            background = round(ACCENT, 14)
            setPadding(dp(24), dp(11), dp(24), dp(11))
            isClickable = true
            isFocusable = true
            setOnClickListener { loadSchedule() }
        }
        enableTvFocus(retryButton, 14, scale = 1.06f, borderColor = Color.WHITE)
        errorBox.addView(retryButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })
        body.addView(errorBox, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
        setCancelable(true)
        setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismiss(); true
            } else keyCode == KeyEvent.KEYCODE_BACK
        }
    }

    override fun show() {
        super.show()
        window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
        }
        loadSchedule()
    }

    override fun dismiss() {
        stopTicks()
        focusHook = null
        super.dismiss()
    }
}

class BackIcon : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        paint.strokeWidth = b.width() * 0.09f
        canvas.drawPath(Path().apply {
            moveTo(b.width() * 0.62f, b.height() * 0.22f)
            quadTo(b.width() * 0.55f, b.height() * 0.44f, b.width() * 0.32f, b.height() * 0.5f)
            lineTo(b.width() * 0.62f, b.height() * 0.78f)
        }, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
