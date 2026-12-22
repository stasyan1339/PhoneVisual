package lab.phonevisual.receiver

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class Tone { IDLE, BUSY, LIVE, WARN, ERROR }

/** The menu's tabs, in the rail's order. */
enum class Tab(val title: String) {
    CHANNEL("Channel"), ZASECHKA("Засечка"), SETTINGS("Settings")
}

/** A signal a scan found: analog, or HDZero ([hdz], on its channel). */
data class Found(val mhz: Double, val name: String, val snrDb: Float, val std: String, val hdz: Boolean = false)

/** What the menu shows about the adapter and the radio; everything else on it is a [Settings] value. */
data class MenuState(
    val tone: Tone = Tone.IDLE,
    /** Over the preview's top left, beside the dot; not while the picture is [locked]. */
    val headline: String = "",
    /** Along the top of the menu ([StatusLine]); with this and [action] both empty ([quiet]), the app's name instead. */
    val detail: String = "",
    /** What tapping the status does ("Try again"); null: nothing. */
    val action: String? = null,
    /** The picture is locked: the preview shows it, and the headline gives way to it (the dot stays). */
    val locked: Boolean = false,
    /** The radio is up: picking a channel and scanning do something now. */
    val radioReady: Boolean = false,
    val scanning: Boolean = false,
    val scanStep: Int = 0,
    val scanSteps: Int = 0,
    val found: List<Found> = emptyList(),
    /** The last scan has ended and saw nothing. */
    val scanFoundNothing: Boolean = false,
    /** A line of numbers for the Signal tab (USB speed, sample rate, CPU, drops). */
    val stats: String = "",
    /** The radio is sweeping for the Spectrum tab (the picture is paused meanwhile). */
    val sweeping: Boolean = false,
    /** What the Spectrum tab draws; null: nothing (it is not on screen, or there is no radio). */
    val spectrum: Spectrum? = null,
) {
    /** No words for the status line: the app's name stands in their place. */
    val quiet: Boolean get() = detail.isEmpty() && action == null

    /**
     * The status line has something to say over the picture, with the menu closed: about the picture or the adapter,
     * but not the figures of a picture that is fine ([Tone.LIVE]), which would sit over it for good.
     */
    val sayOverPicture: Boolean get() = !quiet && tone != Tone.LIVE
}

/**
 * The menu: everything the app has to offer, over a black screen. A rail on the left (the five tabs, and at its
 * foot the picture, small, with the status dot and headline over its top left: tapping it closes the menu), the
 * chosen tab's settings on the right, and a line of the status's words along the top, the whole width. It changes
 * [Settings] itself and tells the [Listener] which kind of thing changed; it knows nothing of the radio. The
 * preview is a hole: it tells the [Listener] where it is, and the native screen draws the picture there.
 *
 * Closed ([close]), the status line is all that is left of it: in its place, over the picture, while it has
 * something to say ([MenuState.sayOverPicture]). Touches then go through it to the picture, but for the line's action.
 */
@SuppressLint("ViewConstructor")
class MenuView(ctx: Context, private val s: Settings, private val on: Listener) : FrameLayout(ctx) {
    interface Listener {
        /** A channel was picked ([Settings.channelMhz] and [Settings.band] are already set). */
        fun racePage(): View
        fun raceControls(): View
        fun onTune()
        fun onScan()
        /** A view setting changed (aspect, scaling, size, screen brightness, goggles). */
        fun onView()
        /** A picture switch changed. */
        fun onPicture()
        /** A signal setting changed. */
        fun onSignal()
        /**
         * A view slider is being dragged ([on]) or was let go: while it is, the menu steps aside (all but that
         * slider) so the picture can be seen changing, and the picture should be shown full size.
         */
        fun onPeek(on: Boolean)
        /**
         * The Spectrum tab wants the radio sweeping ([on]: the tab was opened, or Sweep pressed), or no longer
         * does (another tab was opened). Picking a channel on it comes as [onTune], and ends the sweep too.
         */
        fun onSweep(on: Boolean) {}
        /** The Spectrum tab now shows another span (another band or system: [Plans.of] says which). */
        fun onSpectrumSpan() {}
        /** A finger has come down somewhere on the menu. */
        fun onTouched() {}
        fun onStatusAction()
        fun onClose()
        /**
         * The preview is now at [left], [top], [right], [bottom] (pixels, in the menu's own coordinates: the screen's,
         * as the menu fills it), its corners rounded by [radius]: the picture goes there while the menu is up.
         */
        fun onPreview(left: Int, top: Int, right: Int, bottom: Int, radius: Float) {}
    }

    private var state = MenuState()
    /** The tab chosen (whether or not the menu is open). */
    var tab = Tab.CHANNEL
        private set
    /** Open: the whole menu. Closed: the status line alone, while it has something to say. */
    var isOpen = true
        private set
    /** The Spectrum tab is on screen: only then is the spectrum worth reading for it. */
    val showsSpectrum get() = false
    /** The picture fills the screen: the menu is closed, or has stepped aside for a view slider being dragged. */
    val pictureFull get() = !isOpen || peeking != null
    private val group = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }   // status line, rail + card
    internal val body = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }   // the rail and the card
    private lateinit var rail: View
    private val workspace = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private lateinit var preview: PreviewTile
    private lateinit var previewBox: FrameLayout     // the preview and the status badge over it
    private val previewAt = Rect()                   // where the listener was last told the preview is
    private lateinit var card: FrameLayout
    private val pageBodies = ArrayList<LinearLayout>()
    private val pageScrollers = ArrayList<ScrollView>()
    private var peeking: View? = null
    private var peekBody: LinearLayout? = null   // the page whose other rows the peek has faded
    private var peekShade = 255                  // how much of the scrim and the card is showing, 0..255
    private var peekAnim: ValueAnimator? = null
    private var cutLeft = 0    // a camera cutout's share of either end of the screen, px
    private var cutRight = 0

    // status: the dot and the headline over the preview; the words along the top
    private val dot = View(ctx)
    internal val statusTitle = label(ctx, "", 13.5f, Skin.TEXT, medium = true).overPicture().apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    internal val statusLine = StatusLine(ctx) { on.onStatusAction() }

    // rail
    private val tabViews = ArrayList<TextView>()
    private val pages = ArrayList<View>()

    // channel page
    private lateinit var systemPicker: Segmented
    private lateinit var bandPicker: TextView
    // rows of TILES_PER_ROW: an analog band's 8 channels take two, HDZero's Raceband's 12 three
    private val tiles = List(12) { ChannelTile(ctx) }
    private val tileRows = ArrayList<LinearLayout>()
    private lateinit var scanButton: PillButton
    private val scanText = label(ctx, "", 12.5f, Skin.TEXT_2)
    private val foundRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private var foundShown: List<Found>? = null

    private lateinit var maxHzRow: SettingRow
    private lateinit var gainSlider: Slider
    private lateinit var gainMode: TextView
    private lateinit var gainValue: TextView
    private val previewStats = label(ctx, "", 13f, Skin.TEXT_2, medium = true).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    init {
        // no background: behind the menu the screen is black but for the picture in the preview
        isClickable = true   // touches stop here: nothing behind the menu reacts
        rail = buildPreview()
        rail.background = rounded(Skin.PANEL, dp(9f), Skin.STROKE, dpi(1f))   // the preview clears its own hole in it
        rail.setPadding(dpi(8f), dpi(8f), dpi(8f), dpi(8f))
        card = FrameLayout(ctx).apply {
            background = rounded(Skin.PANEL, dp(9f), Skin.STROKE, dpi(1f))
            clipToOutline = true
        }
        for (t in Tab.entries) pages += when (t) {
            Tab.CHANNEL -> scrolling(buildChannelPage())
            Tab.ZASECHKA -> {
                val body = scrolling(page().apply { addView(on.racePage()) })
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(on.raceControls(), LinearLayout.LayoutParams(-1, -2))
                    addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
                }
            }
            Tab.SETTINGS -> scrolling(buildSettingsPage())
        }
        for (p in pages) card.addView(p, LayoutParams(-1, -1))
        // along the top, the whole width: a line of the status's words, in from either end as far as the tabs' and
        // the card's words are; under it the rail and the card
        statusLine.setPadding(dpi(22f), 0, dpi(22f), 0)
        group.addView(statusLine, LinearLayout.LayoutParams(-1, dpi(STATUS_ROW_DP)))
        body.addView(card, LinearLayout.LayoutParams(0, -1, 1f))
        body.addView(rail, LinearLayout.LayoutParams(dpi(RAIL_DP), -2).apply { marginStart = dpi(10f) })
        workspace.addView(buildToolbar(), LinearLayout.LayoutParams(-1, dpi(42f)).apply { bottomMargin = dpi(10f) })
        workspace.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        group.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(group, LayoutParams(-1, -1, Gravity.CENTER))
        setOnApplyWindowInsetsListener { _, insets ->
            // keep clear of a camera cutout at either end (the picture runs under it, the menu does not)
            val cut = insets.displayCutout
            val left = cut?.safeInsetLeft ?: 0
            val right = cut?.safeInsetRight ?: 0
            if (left != cutLeft || right != cutRight) {
                cutLeft = left
                cutRight = right
                requestLayout()
            }
            insets
        }
        showTab(Tab.CHANNEL, animate = false)
        syncChannel()
        render(state)
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (isOpen && e.actionMasked == MotionEvent.ACTION_DOWN) on.onTouched()
        // While a slider is held and the rest has faded away, what cannot be seen must not be pressed: a second
        // finger (a thumb resting where the preview was) goes nowhere.
        if (peeking != null && e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) return true
        return super.dispatchTouchEvent(e)
    }

    /**
     * On a phone the menu takes the whole screen; on anything larger it stays a phone-sized group in the middle.
     * The channel tiles take what height the card can spare, within reason.
     */
    override fun onMeasure(w: Int, h: Int) {
        val lp = group.layoutParams
        lp.width = min(MeasureSpec.getSize(w), dpi(1010f))
        lp.height = min(MeasureSpec.getSize(h), dpi(470f))
        // the margin round the menu (the status's line inside it at the top): less of it on a short screen, where
        // every line counts, and above and below a third less again than at the sides
        val base = dpi(if (lp.height < dpi(SHORT_DP)) 12f else 18f)
        val ends = (base * VERTICAL_MARGIN).roundToInt()
        group.setPadding(max(base, cutLeft + dpi(8f)), ends, max(base, cutRight + dpi(8f)), ends)
        val cardHeight = lp.height - group.paddingTop - group.paddingBottom - dpi(STATUS_ROW_DP + 52f)
        val previewWidth = ((lp.width - group.paddingLeft - group.paddingRight) * .32f).roundToInt()
        rail.layoutParams.width = previewWidth
        previewBox.layoutParams.height = min(
            ((previewWidth - rail.paddingLeft - rail.paddingRight) / s.aspect).roundToInt(),
            cardHeight - dpi(43f)
        ).coerceAtLeast(dpi(PREVIEW_MIN_DP))
        // two rows, or three for HDZero's Raceband (lower, down to TILE_MIN_DP, so that the scan row still fits)
        val rows = tileRows.count { it.visibility == View.VISIBLE }
        val tileHeight = ((cardHeight - dpi(CHANNEL_PAGE_REST) - (rows - 1) * dpi(TILE_GAP_DP)) / rows)
            .coerceIn(dpi(if (rows > 2) TILE_MIN_DP else 56f), dpi(84f))
        for (r in tileRows) r.layoutParams.height = tileHeight
        super.onMeasure(w, h)
    }

    /**
     * The listener hears where the preview is (the picture is drawn there). Whatever moved it (another aspect ratio,
     * another screen), this runs after it.
     */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val at = Rect(0, 0, preview.width, preview.height)
        offsetDescendantRectToMyCoords(preview, at)
        if (at != previewAt) {
            previewAt.set(at)
            on.onPreview(at.left, at.top, at.right, at.bottom, preview.radius)
        }
    }

    // ------------------------------------------------------------------------------------------ open, closed
    /** The rail and the card come up under the status line (which stays where it is, if it was showing). */
    fun open() {
        if (isOpen) return
        isOpen = true
        isClickable = true   // touches stop here again: nothing behind the menu reacts
        render(state)        // the pages catch up with what they were not shown while it was closed
        workspace.animate().cancel()
        workspace.visibility = View.VISIBLE
        workspace.alpha = 0f
        workspace.translationY = dp(10f)
        workspace.animate().alpha(1f).translationY(0f).setDuration(OPEN_MS).setInterpolator(DecelerateInterpolator(1.5f))
            .withEndAction(null).start()
    }

    /** The rail and the card go; the status line stays in its place while it has something to say. */
    fun close() {
        if (!isOpen) return
        isOpen = false        // before the peek ends: the listener hears of that with the menu already closed
        endPeek()
        isClickable = false   // a tap anywhere but on the line's action is a tap on the picture
        render(state)
        workspace.animate().cancel()
        workspace.animate().alpha(0f).translationY(dp(10f)).setDuration(CLOSE_MS).setInterpolator(DecelerateInterpolator(1.5f))
            .withEndAction { workspace.visibility = View.INVISIBLE }.start()   // not GONE: the preview keeps its place
    }

    // ------------------------------------------------------------------------------------------ rail
    private fun buildToolbar(): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val title = label(context, "PhoneVisual", 19f, Skin.TEXT, medium = true)
        addView(title, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(8f); marginEnd = dpi(20f) })
        for (tab in Tab.entries) {
            val item = label(context, tab.title, 15f, Skin.TEXT_2, medium = true).apply {
                gravity = Gravity.CENTER
                setOnClickListener { showTab(tab) }
            }
            tabViews += item
            addView(item, LinearLayout.LayoutParams(dpi(102f), -1).apply { marginEnd = dpi(8f) })
        }
    }

    private fun buildPreview(): View {
        val whole = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        // the preview, with the status dot and headline over its top left (a finger there still closes the menu)
        val box = FrameLayout(context)
        previewBox = box
        preview = PreviewTile(context).apply { setOnClickListener { on.onClose() } }
        box.addView(preview, LayoutParams(-1, -1))
        val badge = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        dot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Skin.TEXT_3) }
        badge.addView(dot, LinearLayout.LayoutParams(dpi(8f), dpi(8f)))
        badge.addView(statusTitle, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dpi(7f) })
        box.addView(badge, LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            topMargin = dpi(10f)
            marginEnd = dpi(11f)
            marginStart = dpi(11f)
        })
        whole.addView(box, LinearLayout.LayoutParams(-1, dpi(PREVIEW_MIN_DP)))
        whole.addView(previewStats, LinearLayout.LayoutParams(-1, dpi(32f)))
        return whole
    }
    fun showTab(to: Tab, animate: Boolean = true) {
        endPeek()
        tab = to
        val index = to.ordinal
        for ((i, t) in tabViews.withIndex()) {
            val sel = i == index
            t.isSelected = sel
            t.background = rounded(if (sel) Skin.SELECTED else Skin.PANEL, dp(7f), if (sel) Skin.ACCENT else Skin.STROKE, dpi(1f))
            t.setTextColor(if (sel) Skin.TEXT else Skin.TEXT_2)
            t.typeface = if (sel) Skin.MEDIUM else Skin.REGULAR
        }
        for ((i, p) in pages.withIndex()) {
            p.animate().cancel()
            if (i == index) {
                p.visibility = View.VISIBLE
                if (animate) {
                    p.alpha = 0f
                    p.translationY = dp(6f)
                    p.animate().alpha(1f).translationY(0f).setDuration(160).start()
                } else {
                    p.alpha = 1f
                    p.translationY = 0f
                }
            } else {
                p.visibility = View.GONE
            }
        }
    }

    private fun scrolling(content: View) = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isFillViewport = true
        // a page taller than the card fades out at the edge it continues past: the only sign that it scrolls
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(dpi(28f))
        addView(content, ViewGroup.LayoutParams(-1, -2))
        pageScrollers += this
    }

    /** A row that has just appeared may be below the card's edge: bring it into view. */
    private fun reveal(row: View) {
        val scroller = pageScrollers.firstOrNull { row.isDescendantOf(it) } ?: return
        scroller.post {
            val bottom = row.bottom + dpi(16f)
            if (bottom > scroller.scrollY + scroller.height) scroller.smoothScrollTo(0, bottom - scroller.height)
        }
    }

    /**
     * Rows that come and go with a setting, each after the line above it: [views] in that order, so the last is a
     * row, brought into view as they appear. (Kept on the page itself, not in a group of their own: [peek] fades
     * the page's children one by one, all but the row being dragged.)
     */
    private fun showRows(on: Boolean, views: List<View>) {
        val appearing = on && views.last().visibility != View.VISIBLE
        for (v in views) v.visibility = if (on) View.VISIBLE else View.GONE
        if (appearing) reveal(views.last())
    }

    private fun View.isDescendantOf(group: ViewGroup): Boolean {
        var p = parent
        while (p != null) {
            if (p === group) return true
            p = p.parent
        }
        return false
    }

    private fun page() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpi(12f), dpi(PAGE_PAD_DP), dpi(12f), dpi(PAGE_PAD_DP))
        // a row being dragged gets a backing a little wider than itself, reaching into the padding (peek)
        clipChildren = false
        clipToPadding = false
        pageBodies += this
    }

    /**
     * While a view slider is dragged ([row], else null): everything but that row fades away, so the picture
     * can be seen changing under the finger, and comes back when the finger lifts.
     */
    private fun peek(row: View?) {
        if (row === peeking) return
        val was = peeking
        peeking = row
        val to = if (row == null) 1f else 0f
        rail.animate().alpha(to).setDuration(PEEK_MS).start()
        // a peek comes only with the menu open, where the line always shows: its own fade (StatusLine.show) runs
        // only between open and closed
        statusLine.animate().alpha(to).setDuration(PEEK_MS).start()
        // the page that is faded is the one the row is on, whatever tab is showing by the time it comes back
        val body = (if (row != null) pageBodies[tab.ordinal] else peekBody) ?: pageBodies[tab.ordinal]
        peekBody = if (row != null) body else null
        for (i in 0 until body.childCount) {
            val c = body.getChildAt(i)
            if (c !== (row ?: was)) c.animate().alpha(to).setDuration(PEEK_MS).start()
        }
        // a backing for the row left standing, a little wider than it. (A background with insets hands its
        // insets to the view as padding: the row keeps its own.)
        (row ?: was)?.let { r ->
            val pad = intArrayOf(r.paddingLeft, r.paddingTop, r.paddingRight, r.paddingBottom)
            r.background = if (row == null) null
            else InsetDrawable(rounded(Color.argb(176, 10, 12, 15), dp(18f)), -dpi(14f), 0, -dpi(14f), 0)
            r.setPadding(pad[0], pad[1], pad[2], pad[3])
        }
        peekAnim?.cancel()
        peekAnim = ValueAnimator.ofInt(peekShade, if (row == null) 255 else 0).apply {
            duration = PEEK_MS
            addUpdateListener {
                peekShade = it.animatedValue as Int
                card.background.alpha = peekShade
                rail.background?.alpha = peekShade
            }
            start()
        }
        on.onPeek(row != null)
    }

    /** Whatever was being dragged, the menu is whole again (the menu is closing, or another tab is wanted). */
    private fun endPeek() = peek(null)

    /** For a picture of the peek (the screenshot test): as if the size slider were held. */

    // ------------------------------------------------------------------------------------------ channel
    private fun buildChannelPage(): View {
        val p = page()
        // the system on the left, the band on the right, as on the Spectrum tab (BandPickers)
        val head = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        // what the channel is watched as: analog video, or HDZero (its VTX on some of the same channels: with it, the
        // band picker offers HDZero's two bands, HdzBand, and the tiles their channels)
        val systems = listOf("Analog", "HDZero")
        systemPicker = Segmented(context, systems, if (s.hdzero) 1 else 0) { i ->
            s.hdzero = i == 1
            syncChannel()
            if (s.channelMhz > 0) on.onTune()
        }.apply { label = "System" }
        bandPicker = PillButton(context, "").apply {
            contentDescription = "Channel band"
            setOnClickListener {
                val choices = if (s.hdzero) HdzBand.entries.map { it.title } else Channels.bands.map { "${it.first} · ${it.second}" }
                android.widget.PopupMenu(context, this).apply {
                    for ((i, title) in choices.withIndex()) menu.add(0, i, i, title)
                    setOnMenuItemClickListener { item ->
                        s.band = if (s.hdzero) HdzBand.entries[item.itemId].pickedOn(s.band) else Channels.bands[item.itemId].first
                        syncChannel()
                        true
                    }
                    show()
                }
            }
        }
        head.addView(bandPicker, LinearLayout.LayoutParams(0, dpi(42f), 1f).apply { marginEnd = dpi(10f) })
        head.addView(systemPicker, LinearLayout.LayoutParams(dpi(144f), dpi(42f)))
        p.addView(head)
        for (r in 0 until tiles.size / TILES_PER_ROW) {
            val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            tileRows += line
            for (c in 0 until TILES_PER_ROW) {
                val tile = tiles[r * TILES_PER_ROW + c]
                tile.setOnClickListener {
                    val ch = tile.channel ?: return@setOnClickListener
                    s.channelMhz = ch.mhz
                    s.band = ch.band
                    syncChannel()
                    on.onTune()
                }
                line.addView(tile, LinearLayout.LayoutParams(0, -1, 1f).apply { if (c > 0) marginStart = dpi(8f) })
            }
            p.addView(line, LinearLayout.LayoutParams(-1, dpi(60f)).apply { topMargin = dpi(if (r == 0) TILES_TOP_DP else TILE_GAP_DP) })
        }
        val scan = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        gainValue = label(context, "Gain", 14f, Skin.TEXT, medium = true)
        gainMode = PillButton(context, "Auto").apply {
            setPadding(dpi(6f), 0, dpi(6f), 0)
            maxLines = 1
            setOnClickListener {
                s.gainAuto = !s.gainAuto
                refreshGain()
                on.onSignal()
            }
        }
        gainSlider = Slider(context, 0f, Settings.GAIN_MAX, s.gainDb, 0f) { value, done ->
            s.gainDb = value
            s.gainAuto = false
            refreshGain()
            if (done) on.onSignal()
        }.apply { contentDescription = "Receiver gain" }
        scanButton = PillButton(context, "Scan").apply { setOnClickListener { on.onScan() } }
        scan.addView(gainValue, LinearLayout.LayoutParams(dpi(78f), -2))
        scan.addView(gainSlider, LinearLayout.LayoutParams(0, dpi(42f), 1f))
        scan.addView(gainMode, LinearLayout.LayoutParams(dpi(66f), dpi(42f)).apply { marginStart = dpi(8f) })
        scan.addView(scanButton, LinearLayout.LayoutParams(dpi(84f), dpi(42f)).apply { marginStart = dpi(8f) })
        p.addView(scan, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dpi(SCAN_TOP_DP) })
        p.addView(scanText)
        p.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(foundRow)
        })
        return p
    }

    /**
     * The pickers follow [Settings.band] / [Settings.channelMhz] / [Settings.hdzero] (after a tap here, or when a scan
     * chose a channel). With HDZero the band picker is HDZero's, and the tiles are its band's channels.
     */
    fun syncChannel() {
        systemPicker.select(if (s.hdzero) 1 else 0)
        bandPicker.text = if (s.hdzero) "${HdzBand.of(s.band).title}  ▾"
            else "${s.band} · ${Channels.bands[Channels.indexOf(s.band)].second}  ▾"
        refreshGain()
        val list = if (s.hdzero) HdzBand.of(s.band).channels else Channels.of(s.band)
        for ((i, tile) in tiles.withIndex()) {
            val ch = list.getOrNull(i)
            tile.channel = ch
            tile.chosen = ch?.mhz == s.channelMhz
            tile.bars = ch?.let { barsOn(it) } ?: 0
        }
        // a row with no channel goes, and the rows left share the height (onMeasure)
        for ((r, row) in tileRows.withIndex()) row.visibility = if (r * TILES_PER_ROW < list.size) View.VISIBLE else View.GONE
    }

    private fun refreshGain() {
        gainValue.text = if (s.gainAuto) "Gain" else "${s.gainDb.roundToInt()} dB"
        gainMode.text = if (s.gainAuto) "Auto" else "Manual"
        gainMode.isEnabled = !s.hdzero
        gainSlider.isEnabled = !s.hdzero
        gainMode.alpha = if (s.hdzero) .4f else 1f
        gainSlider.alpha = if (s.hdzero) .4f else 1f
    }
    private fun barsOn(ch: Channel): Int {
        val f = state.found.filter { abs(it.mhz - ch.mhz) < Channels.SAME_CHANNEL_MHZ }.maxByOrNull { it.snrDb } ?: return 0
        return barsFor(f.snrDb).coerceAtLeast(1)
    }

    private fun buildSettingsPage(): View {
        val p = page()
        val columns = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fun panel(title: String): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Skin.SURFACE, dp(8f), Skin.STROKE, dpi(1f))
            setPadding(dpi(10f), dpi(6f), dpi(10f), dpi(8f))
            addView(label(context, title, 16f, Skin.TEXT, medium = true),
                LinearLayout.LayoutParams(-1, dpi(32f)))
        }
        val view = panel("Video")
        val dvr = panel("DVR & OSD")
        columns.addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dpi(8f) })
        columns.addView(dvr, LinearLayout.LayoutParams(0, -2, 1f))
        p.addView(columns)

        fun segment(title: String, choices: List<String>, index: Int, change: (Int) -> Unit) {
            view.addView(label(context, title, 13f, Skin.TEXT_2))
            view.addView(Segmented(context, choices, index, change).apply { this.label = title },
                LinearLayout.LayoutParams(-1, dpi(42f)).apply { topMargin = dpi(4f); bottomMargin = dpi(8f) })
        }
        segment("Aspect ratio", listOf("4:3", "16:9"), if (s.wide) 1 else 0) { i ->
            s.wide = i == 1
            requestLayout()
            on.onView()
        }
        val brightness = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val brightnessLabel = label(context, "Brightness", 13f, Skin.TEXT_2)
        val automatic = PillButton(context, "Auto").apply { setPadding(dpi(6f), 0, dpi(6f), 0); maxLines = 1 }
        fun brightnessText() {
            brightnessLabel.text = if (s.brightnessSet) "Brightness ${(s.brightness * 100).roundToInt()}%" else "Brightness"
            automatic.isEnabled = s.brightnessSet
        }
        brightness.addView(brightnessLabel, LinearLayout.LayoutParams(0, -2, 1f))
        automatic.setOnClickListener {
            s.brightnessSet = false
            brightnessText()
            on.onView()
        }
        brightness.addView(automatic, LinearLayout.LayoutParams(dpi(58f), dpi(32f)))
        view.addView(brightness)
        brightnessText()
        view.addView(Slider(context, 0.05f, 1f, s.brightness, 1f) { value, _ ->
            s.brightness = value
            s.brightnessSet = true
            brightnessText()
            on.onView()
        }.apply { contentDescription = "Screen brightness" }, LinearLayout.LayoutParams(-1, dpi(38f)))
        segment("Analog sample rate", listOf("20 MS/s", "40 MS/s"), if (s.rate40) 1 else 0) { index ->
            s.rate40 = index == 1
            on.onSignal()
        }

        fun toggle(panel: LinearLayout, title: String, description: String, value: Boolean,
                   set: (Boolean) -> Unit): SettingRow {
            panel.addView(divider(context))
            return SettingRow(context, title, description, Toggle(context, value) { enabled ->
                set(enabled)
                on.onPicture()
            }).also { panel.addView(it) }
        }
        toggle(view, "Light filters · 20 MS/s", "Reduces CPU load but may show color fringes and jagged edges", s.fastAnalog20) { s.fastAnalog20 = it }
        maxHzRow = toggle(view, "Max screen Hz", MAX_HZ_WORDS, s.maxScreenHz) { s.maxScreenHz = it }
        toggle(dvr, "Auto DVR", "", s.autoDvr) { s.autoDvr = it }
        toggle(dvr, "HDZero OSD view", "", s.osd) { s.osd = it }
        toggle(dvr, "Record HDZero OSD", "", s.dvrHdzOsd) { s.dvrHdzOsd = it }
        toggle(dvr, "Record app OSD", "", s.dvrHud) { s.dvrHud = it }
        toggle(dvr, "Hide bad HDZero blocks", "", s.hdzHide) { s.hdzHide = it }
        return p
    }
    fun showScreenHz(now: Float, flying: Float) {
        fun hz(value: Float) = "%.2f Hz".format(value)
        maxHzRow.detailView.text = when {
            now <= 0 -> MAX_HZ_WORDS
            flying > 0 && hz(flying) != hz(now) -> "Screen: ${hz(now)} · video: ${hz(flying)}"
            else -> "Screen: ${hz(now)}"
        }
    }
    private fun <T : View> T.sized(width: Int): T = apply { layoutParams = LinearLayout.LayoutParams(width, dpi(38f)) }

    companion object {
        /** What Max screen Hz says of itself; the screen's rate now goes under it ([showScreenHz]). */
        const val MAX_HZ_WORDS = "Force max screen refresh rate, minimises latency"
        const val RAIL_DP = 204f
        /** A screen lower than this is short: most phones held sideways are, by a little. */
        const val SHORT_DP = 400f
        const val PEEK_MS = 150L
        const val OPEN_MS = 240L
        const val CLOSE_MS = 200L
        /** The preview is no lower than this (dp), and sits at least this far below the tabs. */
        const val PREVIEW_MIN_DP = 64f
        const val PREVIEW_GAP_DP = 8f
        /** Along the top, the whole width: one line of the status's words, with a gap under it (dp). */
        const val STATUS_ROW_DP = 24f
        /** The margin above and below the menu, against the one at its sides. */
        const val VERTICAL_MARGIN = 0.65f
        /** A page's padding above and below (dp). */
        const val PAGE_PAD_DP = 12f
        /** On the channel page (dp): the gap above the tiles, the one above the scan row, and the scan row's height. */
        const val TILES_TOP_DP = 12f
        const val SCAN_TOP_DP = 14f
        const val SCAN_ROW_DP = 40f
        /**
         * Height (dp) of everything on the channel page but its rows of tiles and the TILE_GAP_DP between them: its
         * padding, the row of the system and band pickers, the gap above the tiles and the scan row with its own.
         */
        const val CHANNEL_PAGE_REST = 2 * PAGE_PAD_DP + BandPickers.ROW_DP + TILES_TOP_DP + SCAN_TOP_DP + SCAN_ROW_DP
        /** The channel tiles: so many to a row, so far apart (dp), and no lower than this (dp) in a third row. */
        const val TILES_PER_ROW = 4
        const val TILE_GAP_DP = 8f
        const val TILE_MIN_DP = 42f
    }

    // ------------------------------------------------------------------------------------------ state
    fun render(new: MenuState) {
        state = new.copy(found = new.found.filter { it.mhz.isFinite() && it.mhz > 0 })   // nothing to tune otherwise
        statusLine.render(state, isOpen)
        if (isOpen) renderBody(state)   // closed, the rest is not on screen: open() catches it up
    }

    /** The rail (the dot and the headline over the preview) and the card's pages. */
    private fun renderBody(st: MenuState) {
        (dot.background as GradientDrawable).setColor(when (st.tone) {
            Tone.LIVE -> Skin.ACCENT
            Tone.BUSY -> Color.WHITE
            Tone.WARN -> Skin.WARN
            Tone.ERROR -> Skin.ERROR
            Tone.IDLE -> Skin.TEXT_3
        })
        previewStats.text = if (st.locked) st.detail else if (st.radioReady) "Waiting for video" else "USB receiver offline"
        // a locked picture speaks for itself: over it only the dot
        if (statusTitle.text.toString() != st.headline) statusTitle.text = st.headline
        statusTitle.visibility = if (st.locked || st.headline.isEmpty()) View.GONE else View.VISIBLE

        scanButton.isEnabled = st.radioReady && !st.scanning
        scanButton.text = if (st.scanning) "Scanning" else "Scan"
        val words = when {
            st.scanning -> "${st.scanStep} of ${st.scanSteps}"
            !st.radioReady -> ""
            st.scanFoundNothing -> "No video found on any channel"
            st.found.isEmpty() -> "Looks for video on every channel"
            else -> ""
        }
        if (scanText.text.toString() != words) scanText.text = words
        scanText.visibility = if (words.isEmpty()) View.GONE else View.VISIBLE
        if (st.found != foundShown) {
            foundShown = st.found
            foundRow.removeAllViews()
            for (f in st.found.sortedByDescending { it.snrDb }) {
                // a signal further than that from any channel is shown, saved and tuned by its own frequency; HDZero
                // found is on one of HDZero's own channels (R7, not F8)
                val ch = if (f.hdz) HdzBand.channelAt(f.mhz, Channels.SAME_CHANNEL_MHZ)
                    else Channels.nearest(f.mhz, s.band, Channels.SAME_CHANNEL_MHZ)
                val name = ch?.name ?: "${f.mhz.roundToInt()}"
                val chip = FoundChip(context, if (f.hdz) "HDZ $name" else name, barsFor(f.snrDb).coerceAtLeast(1))
                chip.setOnClickListener {
                    s.choose(ch, f.mhz, f.hdz)
                    syncChannel()
                    on.onTune()
                }
                foundRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dpi(8f) })
            }
            for (tile in tiles) tile.bars = tile.channel?.let { barsOn(it) } ?: 0
        }
    }
}
