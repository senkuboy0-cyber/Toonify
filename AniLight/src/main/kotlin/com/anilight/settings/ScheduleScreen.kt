package com.anilight.settings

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
    val poster: String?,
    val airType: String,
    val apiBadge: String?,
    val apiBadgeColor: String?,
    val isDelayed: Boolean,
    val delayedUntil: Long? = null,
    val format: String? = null,
    val studio: String? = null
)

data class ScheduleDay(
    val name: String,
    val dateKey: String?,
    val entries: List<ScheduleEntry>
)

// ------------------------------------------------------------------
// REST schedule (/api/schedule) — a JSON object with weekStart, weekEnd
// and a days[] array of weekday buckets {day, date, schedules:[...]}.
// Each schedule row carries airType (sub/dub), airingAt and a
// displayStatus {badge, color} used for delayed-release badges.
// ------------------------------------------------------------------
data class AniLightSchedule(
    @JsonProperty("weekStart") val weekStart: String? = null,
    @JsonProperty("weekEnd") val weekEnd: String? = null,
    @JsonProperty("days") val days: List<AniLightScheduleDay>? = null
)

data class AniLightScheduleDay(
    @JsonProperty("day") val day: String? = null,
    @JsonProperty("date") val date: String? = null,
    @JsonProperty("count") val count: Int? = null,
    @JsonProperty("schedules") val schedules: List<AniLightScheduleItem>? = null
)

data class AniLightScheduleItem(
    @JsonProperty("episode") val episode: Int? = null,
    @JsonProperty("episodeNumber") val episodeNumber: Int? = null,
    @JsonProperty("airType") val airType: String? = null,
    @JsonProperty("airingAt") val airingAt: Long? = null,
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("displayStatus") val displayStatus: AniLightDisplayStatus? = null,
    @JsonProperty("isDelayedSlot") val isDelayedSlot: Boolean? = null,
    @JsonProperty("delayed") val delayed: AniLightScheduleDelayed? = null,
    @JsonProperty("anime") val anime: AniLightScheduleAnime? = null
)

// Postponed release info: until = when the episode will actually arrive.
data class AniLightScheduleDelayed(
    @JsonProperty("from") val from: String? = null,
    @JsonProperty("until") val until: String? = null,
    @JsonProperty("reason") val reason: String? = null
)

data class AniLightDisplayStatus(
    @JsonProperty("badge") val badge: String? = null,
    @JsonProperty("color") val color: String? = null,
    @JsonProperty("isPlayable") val isPlayable: Boolean? = null
)

data class AniLightScheduleAnime(
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("anilistId") val anilistId: Int? = null,
    @JsonProperty("title") val title: AniLightScheduleTitle? = null,
    @JsonProperty("episodes") val episodes: Int? = null,
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("studios") val studios: AniLightScheduleStudios? = null,
    @JsonProperty("coverImage") val coverImage: AniLightScheduleCover? = null
)

data class AniLightScheduleStudio(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("name") val name: String? = null
)

data class AniLightScheduleStudios(
    @JsonProperty("nodes") val nodes: List<AniLightScheduleStudio>? = null
)

data class AniLightScheduleTitle(
    @JsonProperty("english") val english: String? = null,
    @JsonProperty("romaji") val romaji: String? = null,
    @JsonProperty("native") val native: String? = null
)

data class AniLightScheduleCover(
    @JsonProperty("extraLarge") val extraLarge: String? = null,
    @JsonProperty("large") val large: String? = null
)

private data class TvFocusSpec(val cornerRadius: Int, val scale: Float, val borderColor: Int)

class ScheduleScreen(context: Context) : Dialog(context, android.R.style.Theme_Black_NoTitleBar) {

    companion object {
        private const val SCHEDULE_URL = "https://api.anilight.live/api/schedule"
        private val ACCENT = Color.parseColor("#3DDCFF")
        private val ACCENT_SOFT = Color.parseColor("#122B36")
        private val CARD = Color.parseColor("#17171A")
        private val CARD_2 = Color.parseColor("#1C1C21")
        private val CARD_FOCUSED = Color.parseColor("#262630")
        private val TEXT_PRIMARY = Color.WHITE
        private val TEXT_SECONDARY = Color.parseColor("#9C9CA5")
        private val TEXT_DIM = Color.parseColor("#6E6E78")
        private val RELEASED_GREEN = Color.parseColor("#5AD07A")
        private val RELEASED_BG = Color.parseColor("#1D3326")
        private val TODAY_BG = Color.parseColor("#12303B")
        private val DELAYED_ORANGE = Color.parseColor("#FFA726")
        private val DELAYED_BG = Color.parseColor("#3A2A12")
        private val SUB_BLUE = Color.parseColor("#4FC3F7")
        private val DUB_PURPLE = Color.parseColor("#B39DDB")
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
    private lateinit var filterRow: LinearLayout
    private lateinit var backButton: ImageView
    private lateinit var retryButton: TextView
    private lateinit var subtitleView: TextView

    private val tabViews = LinkedHashMap<String, TextView>()
    private val filterViews = LinkedHashMap<String, TextView>()
    private var allDays: List<ScheduleDay> = emptyList()
    private var selectedDay: String? = null

    // Audio filter: All shows both sub and dub releases, Sub and Dub narrow
    // the list to a single release type. Default is All.
    private var audioFilter: String = "All"

    /** Epoch seconds of the single next episode to air across the whole
     *  filtered schedule; the matching card is badged "UP NEXT", every other
     *  future episode is "UPCOMING". Null while loading or nothing pending. */
    private var upNextAiringAt: Long? = null

    private class TimerChip(val view: TextView, val targetMillis: Long, val isDelayed: Boolean = false)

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

    /** Parses an ISO timestamp ("2027-01-06T00:00:00.000Z") to epoch seconds. */
    private fun isoToEpoch(iso: String?): Long? {
        val raw = iso?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            sdf.parse(raw.substringBefore('.').trimEnd('Z'))?.time?.div(1000)
        }.getOrNull()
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
                if (chip.isDelayed) {
                    // A delayed slot never turns green: until the API moves
                    // it, it simply reads as delayed again.
                    chip.view.text = "Delayed"
                    chip.view.setTextColor(DELAYED_ORANGE)
                    chip.view.background = round(DELAYED_BG, 8)
                } else {
                    chip.view.text = "Released"
                    chip.view.setTextColor(RELEASED_GREEN)
                    chip.view.background = round(RELEASED_BG, 8)
                }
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
                if (chip.isDelayed) {
                    chip.view.setTextColor(DELAYED_ORANGE)
                    chip.view.background = round(DELAYED_BG, 8)
                } else {
                    chip.view.setTextColor(ACCENT)
                    chip.view.background = round(ACCENT_SOFT, 8)
                }
            }
        }
    }

    private fun setLoading(loading: Boolean) {
        loaderBox.visibility = if (loading) View.VISIBLE else View.GONE
        errorBox.visibility = View.GONE
        if (loading) {
            listScroll.visibility = View.GONE
            tabsScroll.visibility = View.GONE
            filterRow.visibility = View.GONE
        } else {
            listScroll.visibility = View.VISIBLE
            tabsScroll.visibility = View.VISIBLE
            filterRow.visibility = View.VISIBLE
        }
    }

    private fun showError(message: String) {
        stopTicks()
        loaderBox.visibility = View.GONE
        listScroll.visibility = View.GONE
        tabsScroll.visibility = View.GONE
        filterRow.visibility = View.GONE
        errorText.text = message
        errorBox.visibility = View.VISIBLE
        retryButton.requestFocus()
        focusHook = null
    }

    // ------------------------------------------------------------------
    // Schedule data: the REST endpoint returns a JSON object whose days[]
    // array holds weekday buckets with sub/dub schedule rows. The server
    // buckets by UTC weekday; we re-bucket by the viewer's own weekday so
    // every tab and air time matches the local clock.
    // ------------------------------------------------------------------
    private fun parseSchedule(raw: String): List<ScheduleDay>? {
        val schedule = runCatching {
            mapper.readValue(raw, object : TypeReference<AniLightSchedule>() {})
        }.getOrNull() ?: return null

        val localFormat = SimpleDateFormat("MMM d", Locale.US)
        val byDow = mutableMapOf<Int, MutableList<ScheduleEntry>>()
        schedule.days.orEmpty().forEach { bucket ->
            bucket.schedules.orEmpty().forEach { item ->
                val anime = item.anime ?: return@forEach
                val airingAt = item.airingAt ?: return@forEach
                val titleMap = anime.title
                val cover = anime.coverImage
                val entry = ScheduleEntry(
                    episode = item.episode ?: item.episodeNumber ?: 1,
                    airingAt = airingAt,
                    slug = anime.slug,
                    title = titleMap?.english?.ifBlank { null }
                        ?: titleMap?.romaji
                        ?: titleMap?.native,
                    totalEps = anime.episodes,
                    poster = cover?.extraLarge ?: cover?.large,
                    airType = item.airType?.uppercase()?.ifBlank { "SUB" } ?: "SUB",
                    apiBadge = item.displayStatus?.badge?.ifBlank { null },
                    apiBadgeColor = item.displayStatus?.color?.ifBlank { null },
                    isDelayed = item.isDelayedSlot == true || item.status == "delayed",
                    delayedUntil = isoToEpoch(item.delayed?.until),
                    format = anime.format?.ifBlank { null },
                    studio = anime.studios?.nodes.orEmpty()
                        .firstOrNull { !it.name.isNullOrBlank() }?.name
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

    private fun apiBadgeColor(name: String?): Int = when (name?.lowercase()) {
        "orange" -> DELAYED_ORANGE
        "red" -> Color.parseColor("#FF5252")
        "yellow" -> Color.parseColor("#FFD54F")
        "green" -> RELEASED_GREEN
        "blue" -> SUB_BLUE
        "purple" -> DUB_PURPLE
        else -> DELAYED_ORANGE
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
            if (tab != null && (tab.parent === tabsRow || tab.parent === filterRow)) {
                val scroll = if (tab.parent === tabsRow) tabsScroll else filterRow.parent as? HorizontalScrollView
                scroll?.smoothScrollTo(maxOf(0, tab.left - scroll.width / 2 + tab.width / 2), 0)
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
                        "Referer" to "https://anilight.live/",
                        "Accept" to "application/json"
                    )
                ).text
            }.getOrNull()
            if (!isShowing) return@launch
            val days = raw?.let { runCatching { parseSchedule(it) }.getOrNull() }
            if (days.isNullOrEmpty() || days.all { it.entries.isEmpty() }) {
                showError("Could not load the schedule.\nCheck your connection and try again.")
            } else {
                // The week keeps all seven weekday tabs. Episodes whose slot
                // has already passed (days before today) roll forward to the
                // same weekday next week, so past days show the upcoming date
                // with live countdowns instead of a past date.
                val dayFormat = SimpleDateFormat("MMM d", Locale.US)
                val todayStart = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis / 1000
                val weekAhead = 7L * 24 * 60 * 60
                val filtered = days.map { day ->
                    val entries = day.entries
                        .map { entry ->
                            if (entry.airingAt < todayStart) {
                                entry.copy(airingAt = entry.airingAt + weekAhead)
                            } else entry
                        }
                        .sortedBy { it.airingAt }
                    day.copy(
                        entries = entries,
                        dateKey = entries.minOfOrNull { it.airingAt }
                            ?.let { dayFormat.format(Date(it * 1000)) }
                    )
                }
                if (filtered.isEmpty()) {
                    showError("Could not load the schedule.\nCheck your connection and try again.")
                } else {
                    allDays = filtered
                    buildDayTabs()
                    buildAudioFilterChips()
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

    private fun buildAudioFilterChips() {
        filterRow.removeAllViews()
        filterViews.clear()
        filterRow.addView(
            text("AUDIO", 9f, TEXT_DIM, true).apply {
                letterSpacing = 0.14f
                setPadding(0, dp(6), dp(8), 0)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER_VERTICAL }
        )
        listOf("All", "Sub", "Dub").forEach { option ->
            val chip = TextView(context).apply {
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(typeface, Typeface.BOLD)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    audioFilter = option
                    styleFilterChips()
                    showDay(selectedDay ?: allDays.firstOrNull()?.name ?: return@setOnClickListener)
                }
            }
            enableTvFocus(chip, 12, scale = 1.06f, borderColor = Color.WHITE)
            filterViews[option] = chip
            filterRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
        }
        styleFilterChips()
    }

    private fun styleFilterChips() {
        filterViews.forEach { (option, chip) ->
            val selected = option == audioFilter
            chip.text = option.uppercase()
            chip.setTextColor(if (selected) Color.BLACK else TEXT_SECONDARY)
            chip.background = when {
                selected -> round(ACCENT, 12)
                else -> round(CARD_2, 12)
            }
            chip.setPadding(dp(14), dp(6), dp(14), dp(6))
            if (chip.isFocused && !chip.isInTouchMode) {
                tvFocusBase[chip] = chip.background
                applyTvFocus(chip)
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

    private fun visibleEntries(day: ScheduleDay): List<ScheduleEntry> =
        if (audioFilter == "All") day.entries
        else day.entries.filter { it.airType.equals(audioFilter, ignoreCase = true) }

    private fun showDay(name: String) {
        val day = allDays.firstOrNull { it.name == name } ?: return
        selectedDay = name
        allDays.forEach { styleTab(it) }
        styleFilterChips()

        timerChips.clear()
        listContainer.removeAllViews()
        listScroll.scrollTo(0, 0)
        listScroll.visibility = View.VISIBLE

        val entries = visibleEntries(day)
        val isToday = name == todayName()

        // The single next episode to air across the whole filtered schedule.
        // Delayed slots never air, so they never become the UP NEXT marker.
        val nowSec = System.currentTimeMillis() / 1000
        upNextAiringAt = allDays.flatMap { visibleEntries(it) }
            .filter { it.airingAt > nowSec && !it.isDelayed }
            .minOfOrNull { it.airingAt }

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
            text("${entries.size} EP", 11f, TEXT_DIM, true)
        )
        listContainer.addView(headline)

        if (entries.isEmpty()) {
            listContainer.addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(28), dp(4), dp(28))
                    addView(text("No releases scheduled", 13f, TEXT_SECONDARY, true).apply {
                        gravity = Gravity.CENTER
                    })
                    addView(
                        text(
                            if (audioFilter == "All") "This day has no episodes on the calendar."
                            else "No ${audioFilter.uppercase()} releases on this day.",
                            11f, TEXT_DIM
                        ).apply {
                            gravity = Gravity.CENTER
                            setPadding(0, dp(5), 0, 0)
                        }
                    )
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        } else {
            entries.forEach { entry ->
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

        // Status strip on the left edge: green when released, orange while
        // delayed, accent while waiting.
        val stripColor = when {
            entry.isDelayed -> DELAYED_ORANGE
            released -> RELEASED_GREEN
            else -> ACCENT
        }
        card.addView(
            View(context).apply { background = round(stripColor, 3) },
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

        // Line 1: chip with EP number + live countdown (or Released/Delayed).
        // A delayed episode always reads as delayed, even once its original
        // slot has passed: it never falls back to a green Released chip.
        val chipLabel = when {
            entry.isDelayed -> "Delayed"
            released -> "Released"
            else -> "EP ${entry.episode}"
        }
        val chipFg = if (entry.isDelayed) DELAYED_ORANGE
            else if (released) RELEASED_GREEN else ACCENT
        val chipBg = if (entry.isDelayed) DELAYED_BG
            else if (released) RELEASED_BG else ACCENT_SOFT
        val timerView = TextView(context).apply {
            text = chipLabel
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(chipFg)
            background = round(chipBg, 8)
            setPadding(dp(7), dp(3), dp(7), dp(3))
        }
        // Live countdown: regular pending episodes tick toward their airing
        // time; delayed slots tick toward their postponed date (delayed.until)
        // in the same "Xd HH:MM:SS" format, never turning green.
        if (entry.isDelayed) {
            val until = entry.delayedUntil
            if (until != null && until * 1000 > System.currentTimeMillis()) {
                timerChips.add(TimerChip(timerView, until * 1000, isDelayed = true))
            }
        } else if (!released) {
            timerChips.add(TimerChip(timerView, entry.airingAt * 1000))
        }
        col.addView(timerView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(5) })

        // Line 2: title + UP NEXT / UPCOMING / delayed badge.
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(text(entry.title ?: "Unknown", 14.5f, TEXT_PRIMARY, true).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            lineHeight = dp(19)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (entry.isDelayed) {
            // New badge carrying the real return date, e.g. "DELAYED TO JAN 6",
            // built from the API's delayed.until; falls back to the API badge.
            val dateText = entry.delayedUntil?.let {
                SimpleDateFormat("MMM d", Locale.US).format(Date(it * 1000))
            }
            val label = dateText?.let { "Delayed to $it" }
                ?: (entry.apiBadge ?: "Delayed")
            titleRow.addView(
                badge(label.uppercase(Locale.US), DELAYED_BG, DELAYED_ORANGE),
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            )
        } else if (!released) {
            val b = if (isUpNext) badge("UP NEXT", ACCENT, Color.BLACK)
                    else badge("UPCOMING", ACCENT_SOFT, ACCENT)
            titleRow.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
        }
        col.addView(titleRow)

        // Line 3: episode progress + air time + SUB/DUB chip.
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
        val timeView = text(timeOf(entry.airingAt), 12f, ACCENT, true)
        if (entry.isDelayed) {
            // The original slot was canceled: cross the old air time out.
            timeView.paintFlags = timeView.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        }
        metaRow.addView(timeView)
        val typeColor = if (entry.airType.equals("DUB", true)) DUB_PURPLE else SUB_BLUE
        metaRow.addView(
            badge(entry.airType, ACCENT_SOFT, typeColor),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        )
        col.addView(metaRow)

        // Line 4: format • studio, matching the site card ("TV • E&H Production").
        val infoLine = buildString {
            entry.format?.takeIf { it.isNotBlank() }?.let { append(it.uppercase(Locale.US)) }
            entry.studio?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append("  •  ")
                append(it)
            }
        }
        if (infoLine.isNotBlank()) {
            col.addView(text(infoLine, 10f, TEXT_DIM).apply {
                setPadding(0, dp(3), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }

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
                intArrayOf(ACCENT, Color.parseColor("#17708A"), Color.BLACK)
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
        titleCol.addView(text("ANILIGHT", 9f, ACCENT, true).apply { letterSpacing = 0.16f })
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

        // Audio filter chips (All / Sub / Dub).
        val filterScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.BLACK)
        }
        filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        filterScroll.addView(filterRow)
        root.addView(filterScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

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
