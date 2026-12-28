package at.oeffimonitor

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.MetricAffectingSpan
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Farben der Anzeige: dunkle, warme Erdtöne, damit die Tafel im Vorzimmer ruhig wirkt und
 * nachts nicht blendet. Farbe trägt immer eine Bedeutung:
 * Moos = Echtzeit / nächste Fahrt / jetzt losgehen, Ocker = Verspätung / Störung / Warnung.
 */
object Palette {
    /** Hintergrund */
    val torf = 0xFF1C1A15.toInt()
    /** Tafeln */
    val rinde = 0xFF27241D.toInt()
    /** Trennflächen, Schaltflächen */
    val fuge = 0xFF37332A.toInt()
    /** Haupttext */
    val kalk = 0xFFEAE2CF.toInt()
    /** Nebentext */
    val stein = 0xFF9A917D.toInt()
    /** Vergangene Fahrten im Busplan */
    val verblasst = 0xFF5C564A.toInt()
    /** Echtzeit, nächste Fahrt, losgehen */
    val moos = 0xFFA6B77D.toInt()
    /** Verspätung, Störung, Warnung */
    val ocker = 0xFFD4A04C.toInt()
    /** Hintergrund der Störungsmeldung */
    val ockerGrund = 0xFF3A3020.toInt()
    /** Linienkennung */
    val ziegel = 0xFF8F4636.toInt()
}

/**
 * Schrift: Barlow Semi Condensed (SIL Open Font License, assets/fonts/OFL.txt). Eine schmale
 * Grotesk aus der Beschilderung: große Ziffern passen auch auf ein 8-Zoll-Tablet, und mit
 * Tabellenziffern (tnum) springen Uhr und Busplan nicht hin und her.
 * Fehlt die Datei, nimmt die App die Systemschrift.
 */
class Fonts(val light: Typeface, val regular: Typeface, val medium: Typeface, val semibold: Typeface) {
    companion object {
        fun load(assets: AssetManager): Fonts {
            fun f(name: String, fallback: Typeface): Typeface =
                try { Typeface.createFromAsset(assets, "fonts/BarlowSemiCondensed_$name.ttf") } catch (_: Exception) { fallback }
            val cond = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
            val condBold = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            return Fonts(f("300Light", cond), f("400Regular", cond), f("500Medium", condBold), f("600SemiBold", condBold))
        }
    }
}

/** Setzt innerhalb eines Textes eine andere Schrift (TypefaceSpan(Typeface) gibt es erst ab Android 9). */
private class FontSpan(private val face: Typeface) : MetricAffectingSpan() {
    override fun updateDrawState(tp: TextPaint) { tp.typeface = face }
    override fun updateMeasureState(tp: TextPaint) { tp.typeface = face }
}

/**
 * Hinterlegt eine Fahrt im Busplan mit abgerundeter Fläche. Die Breite bleibt die des Textes,
 * damit die Minutenspalten untereinander bleiben; die Fläche ragt in die Abstände daneben.
 */
private class ChipSpan(
    private val bg: Int,
    private val fg: Int,
    private val face: Typeface,
    private val padX: Float,
    private val radius: Float,
) : ReplacementSpan() {
    private val rect = RectF()

    private inline fun <T> withFace(paint: Paint, block: () -> T): T {
        val old = paint.typeface
        paint.typeface = face
        try { return block() } finally { paint.typeface = old }
    }

    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int =
        withFace(paint) {
            if (fm != null) paint.getFontMetricsInt(fm)
            Math.round(paint.measureText(text, start, end))
        }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        withFace(paint) {
            val w = paint.measureText(text, start, end)
            val m = paint.fontMetrics
            val oldColor = paint.color
            rect.set(x - padX, y + m.ascent * 0.78f, x + w + padX, y + m.descent * 0.9f)
            paint.color = bg
            canvas.drawRoundRect(rect, radius, radius, paint)
            paint.color = fg
            canvas.drawText(text, start, end, x, y.toFloat(), paint)
            paint.color = oldColor
        }
    }
}

/**
 * Spalte, die nur Zeilen zeichnet, die ganz hineinpassen. So steht unten nie eine halb
 * abgeschnittene Zeile (Busplan, weitere Abfahrten); was nicht passt, fällt einfach weg.
 */
private class FitRowsColumn(ctx: Context) : LinearLayout(ctx) {
    init { orientation = VERTICAL }

    /**
     * Zeilen in voller Höhe messen. Sonst drückt LinearLayout die letzte auf den Restplatz
     * zusammen, sie gilt dann als passend und wird mit abgeschnittener Schrift gezeichnet.
     */
    override fun measureChildWithMargins(child: View, parentWidthMeasureSpec: Int, widthUsed: Int, parentHeightMeasureSpec: Int, heightUsed: Int) =
        super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), 0)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val topBound = paddingTop
        val bottomBound = height - paddingBottom
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            // INVISIBLE verhindert auch Klicks auf abgeschnittene Schaltflächen (z. B. leavePill)
            val target = if (c.top >= topBound && c.bottom <= bottomBound) View.VISIBLE else View.INVISIBLE
            if (c.visibility != target) c.visibility = target
        }
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean =
        if (child.top < paddingTop || child.bottom > height - paddingBottom) false else super.drawChild(canvas, child, drawingTime)
}

/**
 * Spalte mit der großen Minutenzahl: Ist zu wenig Platz (viele Tafeln, Störungsmeldung,
 * Gehzeit-Zeile, „1 h 13 min“), wird die Zahl (und optional die Einheit) verkleinert statt abgeschnitten.
 */
private class ShrinkColumn(
    ctx: Context,
    private val shrink: TextView,
    private val minPx: Float,
    private val linked: TextView? = null,
) : LinearLayout(ctx) {
    private val basePx = shrink.textSize
    private val linkedBasePx = linked?.textSize ?: 0f
    private var lastWidthLimit = -1
    private var lastHeightLimit = -1
    private var lastShrinkText: String? = null
    private var lastLinkedText: String? = null
    private var lastSize = basePx

    init { orientation = VERTICAL }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
            MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED
        ) {
            val heightLimit = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
            val widthLimit = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val shrinkText = shrink.text.toString()
            val linkedText = linked?.text?.toString()
            val targetSize: Float
            if (widthLimit == lastWidthLimit &&
                heightLimit == lastHeightLimit &&
                shrinkText == lastShrinkText &&
                linkedText == lastLinkedText
            ) {
                targetSize = lastSize
            } else {
                val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                var size = basePx
                // Vor der Schleife auf Ausgangsgröße zurücksetzen, damit die Zahl bei mehr Platz wieder wächst
                if (kotlin.math.abs(shrink.textSize - size) > 0.01f) {
                    shrink.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
                    linked?.setTextSize(TypedValue.COMPLEX_UNIT_PX, linkedBasePx)
                }
                while (size * 0.9f >= minPx || size == basePx) {
                    var need = 0
                    var widest = 0
                    for (i in 0 until childCount) {
                        val c = getChildAt(i)
                        if (c.visibility == View.GONE) continue
                        c.measure(free, free)
                        need += c.measuredHeight
                        // Breite nur für die Zeile mit der Zahl; die Uhrzeit darunter darf umbrechen
                        if (i == 0) widest = c.measuredWidth
                    }
                    val next = size * 0.9f
                    if ((need <= heightLimit && widest <= widthLimit) || next <= 0f || next < minPx || next >= size) break
                    size = next
                    val ratio = if (basePx > 0f) size / basePx else 1f
                    shrink.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
                    linked?.setTextSize(TypedValue.COMPLEX_UNIT_PX, linkedBasePx * ratio)
                }
                lastWidthLimit = widthLimit
                lastHeightLimit = heightLimit
                lastShrinkText = shrinkText
                lastLinkedText = linkedText
                lastSize = size
                targetSize = size
            }
            if (kotlin.math.abs(shrink.textSize - targetSize) > 0.01f) {
                val ratio = if (basePx > 0f) targetSize / basePx else 1f
                shrink.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetSize)
                linked?.setTextSize(TypedValue.COMPLEX_UNIT_PX, linkedBasePx * ratio)
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/**
 * Aufbau und Aussehen der Anzeige. Enthält keine Abläufe (Abfragen, Timer, Kiosk), nur Views,
 * damit sich das Aussehen unabhängig davon ändern und als Vorschau rendern lässt.
 */
class MonitorUi(private val ctx: Context, private val fonts: Fonts) {

    companion object {
        const val NIGHT_HINT = "Nachtmodus. Antippen zeigt die Abfahrten."

        /** „45 min“, ab einer Stunde „2 h 12 min“ bzw. „1 h“. */
        fun duration(minutes: Int): String {
            if (minutes < 60) return "$minutes min"
            val h = minutes / 60
            val m = minutes % 60
            return if (m == 0) "$h h" else "$h h $m min"
        }

        /** Minuten bis zur Abfahrt. Bis eine Minute nach der Abfahrtszeit gilt der Bus als „jetzt“ da. */
        fun minutesUntil(dep: Departure, now: Long): Int {
            val diff = dep.time - now
            return if (diff > -60_000L && diff < 60_000L) 0 else diff.floorDiv(60_000L).toInt()
        }

        /** Spätester Zeitpunkt zum Losgehen: Abfahrt samt Verspätung minus Gehzeit. */
        fun leaveAt(departure: Long, walk: Int): Long = departure - walk * 60_000L

        /** Verspätung in ganzen Minuten (Echtzeit gegenüber Fahrplan), 0 wenn pünktlich, ohne Echtzeit oder < 30 s Abweichung. */
        fun delayMinutes(time: Long, planned: Long, realtime: Boolean): Int {
            if (!realtime) return 0
            // Wenige Sekunden über eine Minutengrenze (13:36:00 → 13:35:59) sind keine Abweichung
            if (kotlin.math.abs(time - planned) < 30_000L) return 0
            // Aus den angezeigten Uhrzeiten (auf volle Minuten abgeschnitten) rechnen, damit
            // „15:35 +1 15:36“ stimmt und nicht aus Sekunden gerundet „+2“ daneben steht.
            return (time.floorDiv(60_000L) - planned.floorDiv(60_000L)).toInt()
        }

        /** Verspätung in ganzen Minuten (Echtzeit gegenüber Fahrplan), 0 wenn pünktlich oder ohne Echtzeit. */
        fun delayMinutes(d: Departure): Int = delayMinutes(d.time, d.planned, d.realtime)
    }

    // Fest auf Wien: nach einem Zurücksetzen steht die Tablet-Zeitzone oft auf UTC.
    // de-AT liefert österreichische Monatsnamen („Jänner“).
    private val vienna: TimeZone = TimeZone.getTimeZone("Europe/Vienna")
    private val localeAt = Locale.forLanguageTag("de-AT")
    private val timeFmt = SimpleDateFormat("HH:mm", localeAt).apply { timeZone = vienna }
    private val dateFmt = SimpleDateFormat("EEEE, d. MMMM", localeAt).apply { timeZone = vienna }
    private val indentPaint = TextPaint()

    lateinit var clockView: TextView; private set
    lateinit var dateView: TextView; private set
    lateinit var weatherTemp: TextView; private set
    lateinit var weatherOutlook: TextView; private set
    lateinit var grid: LinearLayout; private set
    lateinit var infoView: TextView; private set
    lateinit var infoBox: LinearLayout; private set
    lateinit var footerView: TextView; private set
    lateinit var batteryView: TextView; private set
    lateinit var nightOverlay: TextView; private set
    lateinit var infoHint: TextView; private set
    lateinit var infoDetail: ScrollView; private set
    lateinit var alertView: LinearLayout; private set
    private lateinit var alertScroll: ScrollView
    private var infos: List<TrafficInfo> = emptyList()
    private var lastInfoNow: Long = System.currentTimeMillis()
    private var onTripTap: (LineBoard, Departure) -> Unit = { _, _ -> }

    fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()

    fun text(size: Float, color: Int = Palette.kalk, face: Typeface = fonts.regular): TextView = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        typeface = face
        // Tabellenziffern: Uhr und Minuten behalten ihre Breite, nichts springt beim Umschalten
        fontFeatureSettings = "tnum"
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    fun rounded(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun styled(s: CharSequence, vararg spans: Any): SpannableString = SpannableString(s).apply {
        for (span in spans) setSpan(span, 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /**
     * Ganze Anzeige: Kopfzeile (Uhr, Datum, Wetter), Tafeln, Störungen, Fußzeile und die
     * Fläche für den Nachtmodus darüber.
     */
    fun build(
        onLongPressHeader: () -> Unit,
        onTripTap: (LineBoard, Departure) -> Unit = { _, _ -> },
        onAlertTap: () -> Unit = {},
    ): View {
        this.onTripTap = onTripTap
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.torf)
            setPadding(dp(20f), dp(12f), dp(20f), dp(8f))
        }

        // Kopfzeile: Uhr und Datum links auf einer Grundlinie, Wetter rechts.
        // Langes Drücken auf die Kopfzeile öffnet die Einstellungen.
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isLongClickable = true
            setOnLongClickListener { onLongPressHeader(); true }
        }
        val when_ = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = true }
        clockView = text(50f, Palette.kalk, fonts.light)
        dateView = text(24f, Palette.stein, fonts.regular).apply { setPadding(dp(18f), 0, 0, 0) }
        when_.addView(clockView)
        when_.addView(dateView)
        header.addView(when_, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val weatherBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        weatherTemp = text(24f, Palette.kalk, fonts.medium).apply { gravity = Gravity.END }
        weatherOutlook = text(16f, Palette.stein).apply { gravity = Gravity.END; setPadding(0, dp(3f), 0, 0) }
        weatherBox.addView(weatherTemp)
        weatherBox.addView(weatherOutlook)
        header.addView(weatherBox)
        root.addView(header)

        grid = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(12f) })

        infoView = text(17f, Palette.kalk).apply {
            maxLines = 3
            setLineSpacing(dp(3f).toFloat(), 1f)
        }
        infoHint = text(14f, Palette.ocker, fonts.medium).apply {
            text = "Antippen\nzeigt alles"
            maxLines = 2
            gravity = Gravity.END
            setPadding(dp(16f), 0, 0, 0)
            visibility = View.GONE
        }
        // Der Hinweis steht nur da, wenn wirklich Text fehlt
        infoView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val l = infoView.layout ?: return@addOnLayoutChangeListener
            val last = minOf(l.lineCount, infoView.maxLines) - 1
            val cut = last >= 0 && (l.lineCount > last + 1 || l.getEllipsisCount(last) > 0)
            val wanted = if (cut) View.VISIBLE else View.GONE
            if (infoHint.visibility != wanted) infoHint.post { infoHint.visibility = wanted }
        }
        infoBox = LinearLayout(ctx).apply {
            // Hinweis daneben statt darunter, damit den Tafeln keine Höhe verloren geht
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Palette.ockerGrund, 10f)
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            visibility = View.GONE
            setOnClickListener { showInfoDetail() }
            addView(infoView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(infoHint)
        }
        root.addView(infoBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12f) })

        // Fußzeile: Quelle/Stand links, Akku rechts
        val footer = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        footerView = text(13f, Palette.stein)
        batteryView = text(13f, Palette.stein).apply { gravity = Gravity.END }
        footer.addView(footerView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        footer.addView(batteryView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(16f) })
        root.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        // Nachtmodus: dunkle Fläche über allem. Antippen zeigt die Anzeige für 2 Minuten.
        val container = FrameLayout(ctx).apply { setBackgroundColor(Palette.torf) }
        container.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Störungstexte in voller Länge; Antippen schließt. Bewusst kein eigenes Fenster: Bei
        // offenem Dialog bliebe der Bildschirm an.
        infoDetail = ScrollView(ctx).apply {
            setBackgroundColor(Palette.torf)
            isFillViewport = true
            visibility = View.GONE
        }
        container.addView(infoDetail, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Fällige Erinnerung über allem (scrollbar auf kleinen Bildschirmen), Antippen beendet Ton und Hinweis
        alertView = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Palette.moos)
            setPadding(dp(32f), dp(24f), dp(32f), dp(24f))
            setOnClickListener { onAlertTap() }
        }
        alertScroll = ScrollView(ctx).apply {
            setBackgroundColor(Palette.moos)
            isFillViewport = true
            visibility = View.GONE
            setOnClickListener { onAlertTap() }
            addView(alertView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        container.addView(alertScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        nightOverlay = TextView(ctx).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            setTextColor(Palette.fuge)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = fonts.regular
            gravity = Gravity.CENTER
            text = NIGHT_HINT
            visibility = View.GONE
            // Wecken übernimmt MainActivity.dispatchTouchEvent(); isClickable schluckt Fehltipps beim Ausblenden
            isClickable = true
        }
        container.addView(nightOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return container
    }

    fun showClock(now: Long) {
        clockView.text = timeFmt.format(Date(now))
        dateView.text = dateFmt.format(Date(now))
    }

    fun showWeather(w: WeatherNow?) {
        if (w == null) {
            weatherTemp.text = ""
            weatherOutlook.text = ""
            return
        }
        val sb = SpannableStringBuilder(String.format(Locale.GERMAN, "%.0f°", w.temperature))
        if (w.description.isNotEmpty()) sb.append(styled("  " + w.description, ForegroundColorSpan(Palette.stein), FontSpan(fonts.regular)))
        weatherTemp.text = sb
        weatherOutlook.text = w.outlook
        weatherOutlook.setTextColor(if (w.wetSoon) Palette.ocker else Palette.stein)
    }

    fun showInfos(infos: List<TrafficInfo>, now: Long = System.currentTimeMillis()) {
        lastInfoNow = now
        // Alle paar Sekunden mit denselben Meldungen aufgerufen: offene Ansicht nicht zurückspulen
        if (infos == this.infos) return
        this.infos = infos
        if (infos.isEmpty()) {
            infoBox.visibility = View.GONE
            hideInfoDetail()
            return
        }
        if (infoDetail.visibility == View.VISIBLE) showInfoDetail(now, keepScroll = true)
        val sb = SpannableStringBuilder()
        infos.forEachIndexed { i, ti ->
            if (i > 0) sb.append("      ")
            val head = (if (ti.lines.isNotEmpty()) ti.lines.joinToString(", ") + "  " else "") + ti.title
            sb.append(styled(head, ForegroundColorSpan(Palette.ocker), FontSpan(fonts.medium)))
            if (ti.description.isNotEmpty() && ti.description != ti.title) sb.append("  ").append(ti.description)
        }
        infoView.text = sb
        infoBox.visibility = View.VISIBLE
    }

    /** Alle Störungsmeldungen ungekürzt. */
    private fun showInfoDetail(now: Long = lastInfoNow, keepScroll: Boolean = false) {
        val savedScrollY = if (keepScroll) infoDetail.scrollY else 0
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32f), dp(24f), dp(32f), dp(24f))
            setOnClickListener { hideInfoDetail() }
        }
        fun para(size: Float, color: Int, face: Typeface, top: Float, s: CharSequence) = col.addView(text(size, color, face).apply {
            maxLines = Int.MAX_VALUE
            ellipsize = null
            setLineSpacing(dp(4f).toFloat(), 1f)
            setPadding(0, dp(top), 0, 0)
            text = s
        })
        para(16f, Palette.stein, fonts.regular, 0f, "Störungen. Antippen schließt.")
        for (ti in infos) {
            val lines = if (ti.lines.isNotEmpty()) ti.lines.joinToString(", ") + "  " else ""
            para(26f, Palette.ocker, fonts.medium, 22f, lines + ti.title)
            // Die Wiener Linien schicken Titel und Beschreibung oft gleichlautend
            if (ti.description.isNotEmpty() && ti.description != ti.title) para(22f, Palette.kalk, fonts.regular, 6f, ti.description)
            if (ti.created != null) {
                val changed = ti.updated?.takeIf { it != ti.created }?.let { ", geändert " + TripTracker.clock(it, now) }.orEmpty()
                para(18f, Palette.stein, fonts.regular, 6f, "Veröffentlicht " + TripTracker.clock(ti.created, now) + changed)
            }
        }
        infoDetail.removeAllViews()
        infoDetail.addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        infoDetail.visibility = View.VISIBLE
        if (keepScroll) infoDetail.post { infoDetail.scrollTo(0, savedScrollY) } else infoDetail.scrollTo(0, 0)
    }

    fun hideInfoDetail() {
        infoDetail.visibility = View.GONE
        infoDetail.removeAllViews()
    }

    /** @param stale true, wenn die Fahrt zuletzt nicht mehr gemeldet wurde: das offen dazusagen */
    fun showAlert(r: Reminder, now: Long, stale: Boolean) {
        val leave = leaveAt(r.time, r.walk)
        alertView.removeAllViews()
        fun line(size: Float, face: Typeface, top: Float, s: String) = alertView.addView(text(size, Palette.torf, face).apply {
            maxLines = 2
            gravity = Gravity.CENTER
            setPadding(0, dp(top), 0, 0)
            text = s
        })
        line(72f, fonts.semibold, 0f, "Jetzt losgehen")
        line(34f, fonts.medium, 14f, "${r.line} nach ${r.towards}")
        val delay = delayMinutes(r.time, r.planned, r.realtime)
        val how = when {
            !r.realtime -> "laut Plan"
            delay > 0 -> "$delay min verspätet"
            delay < 0 -> "${-delay} min früher"
            else -> "pünktlich"
        }
        line(28f, fonts.regular, 10f, "Abfahrt ${timeFmt.format(Date(r.time))} ($how), ${r.walk} min Weg")
        if (now > leave) line(22f, fonts.medium, 10f, "Losgehzeit war schon um ${timeFmt.format(Date(leave))}")
        if (stale) line(22f, fonts.medium, 10f, "Achtung: Fahrt zuletzt um ${timeFmt.format(Date(r.seenAt))} gemeldet, Zeit kann überholt sein")
        line(18f, fonts.regular, 26f, "Antippen schließt")
        alertView.visibility = View.VISIBLE
        alertScroll.visibility = View.VISIBLE
        alertScroll.scrollTo(0, 0)
    }

    fun hideAlert() {
        alertScroll.visibility = View.GONE
        alertView.visibility = View.GONE
    }

    fun showFooter(text: CharSequence, warn: Boolean) {
        footerView.text = text
        footerView.setTextColor(if (warn) Palette.ocker else Palette.stein)
    }

    fun showBattery(text: CharSequence, warn: Boolean) {
        batteryView.text = text
        batteryView.setTextColor(if (warn) Palette.ocker else Palette.stein)
    }

    private var overlayShown = false

    /**
     * Nachtmodus weich ein- und ausblenden statt hart umzuschalten.
     * @param hint Text auf der schwarzen Fläche (leer = ganz schwarz, z. B. Bildschirm aus)
     */
    fun showNightOverlay(show: Boolean, hint: String = NIGHT_HINT) {
        if (show && nightOverlay.text.toString() != hint) nightOverlay.text = hint
        if (show == overlayShown) return
        overlayShown = show
        nightOverlay.animate().cancel()
        if (show) {
            nightOverlay.alpha = 0f
            nightOverlay.visibility = View.VISIBLE
            nightOverlay.animate().alpha(1f).setDuration(900).start()
        } else {
            nightOverlay.animate().alpha(0f).setDuration(350).withEndAction { nightOverlay.visibility = View.GONE }.start()
        }
    }

    /** Meldung statt Tafeln (keine Haltestellen, keine Verbindung, lädt …). */
    fun showMessage(msg: String) {
        grid.removeAllViews()
        grid.addView(text(26f, Palette.stein).apply {
            text = msg
            maxLines = 4
            gravity = Gravity.CENTER
            setLineSpacing(dp(6f).toFloat(), 1f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    /**
     * Tafeln im Raster. Viele Tafeln (jede Linie/Richtung je Haltepunkt ist eine eigene) passen
     * sonst nicht auf ein kleines Tablet: ab 5 Tafeln drei Spalten, ab der dritten Zeile kleiner.
     * @param walk Gehzeit je RBL in Minuten
     * @param armed Ist für diese Fahrt eine Erinnerung gestellt?
     * @param reasonsFor was die Wiener Linien für eine Linie gerade melden, z. B. „Falschparker (Ort)“
     * @param planFor Fahrplan (Minuten ab Mitternacht) je RBL und Linie, null ohne Fahrplan
     */
    fun showBoards(boards: List<LineBoard>, now: Long, walk: Map<Int, Int>, armed: (LineBoard, Departure) -> Boolean = { _, _ -> false }, reasonsFor: (String) -> List<TrafficInfo> = { emptyList() }, planFor: (Int, String) -> IntArray?) {
        grid.removeAllViews()
        val cols = when {
            boards.size == 1 -> 1
            boards.size <= 4 -> 2
            else -> 3
        }
        val rows = (boards.size + cols - 1) / cols
        val scale = ((if (rows <= 2) 1f else 2f / rows) * (if (cols == 3) 0.85f else 1f)).coerceAtLeast(0.55f)
        val maxDeps = if (rows >= 3) 2 else 3
        val gap = dp(12f * scale)
        boards.chunked(cols).forEach { rowBoards ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            rowBoards.forEachIndexed { i, b ->
                row.addView(panel(b, now, scale, maxDeps, walk[b.rbl] ?: 0, armed, reasonsFor(b.line), planFor), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i > 0) leftMargin = gap
                })
            }
            // leere Zellen auffüllen, damit Spalten gleich breit bleiben
            repeat(cols - rowBoards.size) {
                row.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = gap })
            }
            grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                if (grid.childCount > 0) topMargin = gap
            })
        }
    }

    /**
     * Pünktlich „15:35 pünktlich“, abweichend „15:35 +3 15:38“ (Plan, Abweichung, neue Zeit), ohne
     * Echtzeit „15:35 laut Plan“. Jede Fahrt sagt so selbst, ob ihre Zeit live ist, und auch eine
     * Minute zu früh oder zu spät ist zu sehen: Danach richtet sich, wann man losgeht.
     */
    private fun timeText(d: Departure): CharSequence {
        if (!d.realtime) return timeFmt.format(Date(d.time)) + "  laut Plan"
        val m = delayMinutes(d)
        if (m == 0) return SpannableStringBuilder(timeFmt.format(Date(d.time)))
            .append(styled("  pünktlich", ForegroundColorSpan(Palette.moos)))
        val delay = if (m > 0) " +$m " else " −${-m} "
        return SpannableStringBuilder(timeFmt.format(Date(d.planned)))
            .append(styled(delay, ForegroundColorSpan(if (m > 0) Palette.ocker else Palette.moos), FontSpan(fonts.semibold)))
            .append(styled(timeFmt.format(Date(d.time)), ForegroundColorSpan(Palette.kalk), FontSpan(fonts.medium)))
    }

    /**
     * Eine Tafel: Linie und Ziel oben, darunter links groß die nächste Fahrt in Minuten und
     * rechts, was danach kommt (Busplan nach Stunden oder die nächsten Abfahrten).
     */
    private fun panel(b: LineBoard, now: Long, scale: Float, maxDeps: Int, walk: Int, armed: (LineBoard, Departure) -> Boolean, reasons: List<TrafficInfo>, planFor: (Int, String) -> IntArray?): View {
        fun sz(v: Float) = v * scale
        val p = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Palette.rinde, sz(14f))
            setPadding(dp(sz(18f)), dp(sz(14f)), dp(sz(18f)), dp(sz(12f)))
        }

        // Kopf: Linie + Ziel, darunter die Haltestelle
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(sz(24f), Palette.kalk, fonts.semibold).apply {
            text = b.line
            gravity = Gravity.CENTER
            minWidth = dp(sz(60f))
            background = rounded(Palette.ziegel, sz(7f))
            setPadding(dp(sz(10f)), dp(sz(5f)), dp(sz(10f)), dp(sz(5f)))
        })
        val names = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(sz(14f)), 0, 0, 0) }
        names.addView(text(sz(25f), Palette.kalk, fonts.medium).apply { text = b.towards })
        names.addView(text(sz(16f), Palette.stein).apply {
            val sb = SpannableStringBuilder("ab ${b.stopTitle}")
            if (b.trafficJam) sb.append(styled("   Stau", ForegroundColorSpan(Palette.ocker)))
            text = sb
            setPadding(0, dp(sz(3f)), 0, 0)
        })
        head.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        p.addView(head)

        // Gilt für die ganze Linie, daher im Kopf und nicht bei einer Fahrt. Voller Text in der Störungsleiste.
        if (reasons.isNotEmpty()) p.addView(text(sz(17f), Palette.ocker, fonts.medium).apply {
            text = "Linie ${b.line}, gemeldet " + reasons.joinToString("; ") { ti ->
                (ti.created?.let { TripTracker.clock(it, now) + ": " } ?: "") + ti.reasonText
            }
            setPadding(0, dp(sz(8f)), 0, 0)
        })

        // Mit Gehzeit: nur Abfahrten, die man zu Fuß noch erreicht
        val upcoming = b.departures.filter { minutesUntil(it, now) >= maxOf(0, walk) }.take(maxDeps)
        val plan = planFor(b.rbl, b.line)?.takeIf { it.isNotEmpty() }
        val nowMin = Timetable.minuteOfDay(now)
        val first = upcoming.firstOrNull()
        // Ohne angekündigte Fahrt die nächste erreichbare laut Fahrplan
        val planNext = if (first == null && plan != null) plan.firstOrNull { it >= nowMin + walk } else null

        // Losgehzeit = Abfahrt minus Gehzeit, erst danach auf Minuten kürzen. Von „jetzt“ plus
        // gerundeten Minuten gerechnet spränge sie jede Minute und wäre bis zu 1 Minute zu früh.
        val leave = when {
            walk <= 0 -> null
            first != null -> leaveAt(first.time, walk)
            planNext != null -> leaveAt(TripTracker.timeAt(now, planNext), walk)
            else -> null
        }
        if (leave != null) {
            val minutes = Math.floorDiv(leave - now, 60_000L).toInt()
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(sz(10f)), 0, 0)
            }
            row.addView(text(sz(20f), if (minutes < 1) Palette.moos else if (minutes <= 5) Palette.ocker else Palette.stein, fonts.medium).apply {
                text = if (minutes < 1) "Jetzt losgehen" else "In ${duration(minutes)} losgehen, um ${timeFmt.format(Date(leave))}"
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // In der letzten Minute ist es für eine Erinnerung zu spät
            if (first != null && minutes >= 1) {
                val on = armed(b, first)
                // In drei Spalten zeigt nur die Farbe, dass die Erinnerung gestellt ist
                row.addView(pill(if (on && scale >= 1f) "Erinnerung an" else "Erinnern", on, 16f, scale) { onTripTap(b, first) })
            }
            p.addView(row)
        }

        if (first == null && planNext == null) {
            p.addView(text(sz(22f), Palette.stein).apply {
                text = if (plan != null) "Heute keine Fahrten mehr laut Fahrplan" else "Keine Abfahrten angekündigt"
                gravity = Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            return p
        }

        val body = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

        // Links: nächste Fahrt groß
        val big = if (first != null) {
            bigDeparture(minutesUntil(first, now), first.realtime, timeText(first), scale)
        } else {
            bigDeparture(planNext!! - nowMin, false, "%02d:%02d  laut Plan".format((planNext / 60) % 24, planNext % 60), scale)
        }
        body.addView(big, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        // Rechts: Busplan mit den folgenden Abfahrten in Echtzeit darüber, ohne Fahrplan nur diese
        val later: View = if (plan != null) {
            val highlight: Int? = if (first != null) {
                val planned = Timetable.minuteOn(now, first.planned)
                // die Planzeit im Fahrplan suchen (±2 min Toleranz für Rundung)
                plan.minByOrNull { kotlin.math.abs(it - planned) }?.takeIf { kotlin.math.abs(it - planned) <= 2 } ?: planned
            } else planNext
            hourPlan(plan, highlight, nowMin, scale, liveRows(b, upcoming.drop(1), now, scale, walk, armed))
        } else {
            nextDepartures(b, upcoming.drop(1), now, scale, walk, armed)
        }
        body.addView(later, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, if (plan != null) 2f else 1.2f))
        p.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(sz(6f)) })

        if (first != null && first.towards != b.towards) {
            // Nicht "Bus": gilt genauso für Straßenbahn und U-Bahn
            p.addView(text(sz(15f), Palette.ocker).apply { text = "Nächste Fahrt nur bis ${first.towards}" })
        }
        return p
    }

    /** Große Minutenzahl mit Uhrzeit darunter. Moos = Echtzeit, Kalk = nur Fahrplan. */
    private fun bigDeparture(minutes: Int, realtime: Boolean, detail: CharSequence, scale: Float): View {
        fun sz(v: Float) = v * scale
        val color = if (realtime) Palette.moos else Palette.kalk
        val (num, unit) = when {
            minutes <= 0 -> "jetzt" to ""
            minutes < 60 -> "$minutes" to "min"
            minutes % 60 == 0 -> "${minutes / 60}" to "h"
            else -> "${minutes / 60} h ${minutes % 60}" to "min"
        }
        val number = text(sz(if (minutes <= 0) 54f else if (minutes < 60) 80f else 46f), color, fonts.semibold).apply { text = num }
        val unitView = if (unit.isNotEmpty()) text(sz(22f), Palette.stein, fonts.medium).apply {
            text = unit
            setPadding(dp(sz(6f)), 0, 0, 0)
        } else null
        val col = ShrinkColumn(ctx, number, dp(sz(30f)).toFloat(), unitView).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(sz(12f)), 0)
        }
        val numRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = true }
        numRow.addView(number)
        if (unitView != null) numRow.addView(unitView)
        col.addView(numRow)
        col.addView(text(sz(17f), Palette.stein).apply {
            text = detail
            maxLines = 2
            setPadding(0, dp(sz(4f)), 0, 0)
        })
        return col
    }

    /** Die nächsten Abfahrten nach der ersten, untereinander (ohne Fahrplandaten). */
    private fun nextDepartures(b: LineBoard, deps: List<Departure>, now: Long, scale: Float, walk: Int, armed: (LineBoard, Departure) -> Boolean): View {
        fun sz(v: Float) = v * scale
        val col = FitRowsColumn(ctx)
        deps.forEachIndexed { i, d ->
            // Minuten- und Uhrzeitzeile gemeinsam verpacken, damit nie Minuten ohne Uhrzeit stehen bleiben
            val item = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                if (i > 0) setPadding(0, dp(sz(10f)), 0, 0)
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(text(sz(28f), if (d.realtime) Palette.kalk else Palette.stein, fonts.medium).apply {
                        text = duration(minutesUntil(d, now))
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    leavePill(b, d, now, walk, armed, 18f, scale)?.let { addView(it) }
                })
                addView(text(sz(15f), Palette.stein).apply {
                    text = SpannableStringBuilder(timeText(d))
                        .append(if (d.towards != b.towards) "  bis ${d.towards}" else "")
                    setPadding(0, dp(sz(2f)), 0, 0)
                })
            }
            col.addView(item)
        }
        return col
    }

    /**
     * Die folgenden Abfahrten in je einer Zeile über dem Busplan: „los 16:39  16:40 +4 16:44  13 min“,
     * ohne Gehzeit „13 min  16:40 +4 16:44“. Der Busplan selbst kennt nur Planzeiten; ohne diese
     * Zeilen sähe man Verspätungen erst, wenn der Bus der nächste ist.
     */
    private fun liveRows(b: LineBoard, deps: List<Departure>, now: Long, scale: Float, walk: Int, armed: (LineBoard, Departure) -> Boolean): List<View> {
        fun sz(v: Float) = v * scale
        return deps.map { d ->
            val short = d.towards != b.towards
            val minutes = duration(minutesUntil(d, now))
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = true
                setPadding(0, dp(sz(3f)), 0, dp(sz(3f)))
                val leave = leavePill(b, d, now, walk, armed, 18f, scale)
                if (leave != null) {
                    addView(leave)
                    setOnClickListener { onTripTap(b, d) }
                } else {
                    addView(text(sz(20f), if (d.realtime) Palette.kalk else Palette.stein, fonts.medium).apply {
                        text = minutes
                        minWidth = dp(sz(78f))
                    })
                }
                addView(text(sz(18f), Palette.stein).apply {
                    text = SpannableStringBuilder(timeText(d)).append(if (short) "  bis ${d.towards}" else "")
                    if (leave != null) setPadding(dp(sz(10f)), 0, 0, 0)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                // Abweichendes Ziel und Verspätung sind wichtiger als die Minuten: Reicht der Platz
                // nicht für alles (kurzgeführte Fahrt, drei Spalten), fallen die Minuten weg
                if (leave != null && !short && scale >= 1f) addView(text(sz(16f), Palette.stein).apply {
                    text = minutes
                    setPadding(dp(sz(6f)), 0, 0, 0)
                })
            }
        }
    }

    /** Schaltfläche an einer Fahrt: Moos = Erinnerung gestellt. Kaum höher als die Zeile, der Platz ist knapp. */
    private fun pill(label: String, on: Boolean, size: Float, scale: Float, onTap: () -> Unit) =
        text(size * scale, if (on) Palette.torf else Palette.kalk, fonts.medium).apply {
            text = label
            gravity = Gravity.CENTER
            background = rounded(if (on) Palette.moos else Palette.fuge, 6f * scale)
            setPadding(dp(8f * scale), dp(3f * scale), dp(8f * scale), dp(3f * scale))
            setOnClickListener { onTap() }
        }

    /** „los 16:39“ zu einer folgenden Fahrt, zugleich Schaltfläche für die Erinnerung. */
    private fun leavePill(b: LineBoard, d: Departure, now: Long, walk: Int, armed: (LineBoard, Departure) -> Boolean, size: Float, scale: Float): View? {
        if (walk <= 0) return null
        val leave = leaveAt(d.time, walk)
        if (leave - now < 60_000L) return null
        val at = timeFmt.format(Date(leave))
        return pill("los $at", armed(b, d), size, scale) { onTripTap(b, d) }
    }

    /**
     * Busplan wie am Haltestellenaushang: je Zeile eine Stunde mit ihren Minuten, ab der
     * aktuellen Stunde. Die nächste erreichbare Fahrt ist moosgrün hinterlegt, Vergangenes blass.
     * [live] sind die folgenden Abfahrten in Echtzeit. Sie stehen zuerst: Wird es eng, fallen
     * Stunden des Busplans weg, nicht die Verspätungen.
     */
    private fun hourPlan(plan: IntArray, highlight: Int?, nowMin: Int, scale: Float, live: List<View>): View {
        fun sz(v: Float) = v * scale
        val startHour = minOf(nowMin, highlight ?: nowMin) / 60
        val byHour = plan.filter { it / 60 >= startHour }.groupBy { it / 60 }.toSortedMap()
        val maxRows = when {
            scale >= 0.95f -> 4
            scale >= 0.7f -> 3
            else -> 2
        }
        val col = FitRowsColumn(ctx)
        live.forEachIndexed { i, row ->
            col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (i == live.lastIndex) bottomMargin = dp(sz(8f))
            })
        }
        for ((hour, mins) in byHour.entries.take(maxRows)) {
            val size = sz(if (mins.size > 8) 17f else 20f)
            val sb = SpannableStringBuilder()
            val hourText = "%02d".format(hour % 24)
            sb.append(styled(hourText, ForegroundColorSpan(Palette.stein), FontSpan(fonts.medium)))
            sb.append("   ")
            // Bricht eine Stunde um, beginnt die Folgezeile unter den Minuten, nicht unter der Stunde
            indentPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, ctx.resources.displayMetrics)
            indentPaint.fontFeatureSettings = "tnum"
            indentPaint.typeface = fonts.medium
            val hourWidth = indentPaint.measureText(hourText)
            indentPaint.typeface = fonts.regular
            val indent = Math.round(hourWidth + indentPaint.measureText("   "))
            for (m in mins) {
                val t = "%02d".format(m % 60)
                when {
                    m == highlight -> sb.append(styled(t, ChipSpan(Palette.moos, Palette.torf, fonts.semibold, dp(sz(3f)).toFloat(), dp(sz(5f)).toFloat())))
                    m < nowMin -> sb.append(styled(t, ForegroundColorSpan(Palette.verblasst)))
                    else -> sb.append(t)
                }
                sb.append("  ")
            }
            sb.setSpan(LeadingMarginSpan.Standard(0, indent), 0, sb.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            col.addView(text(size, Palette.kalk).apply {
                text = sb
                maxLines = 4
                setPadding(0, dp(sz(3f)), 0, dp(sz(3f)))
            })
        }
        return col
    }
}
