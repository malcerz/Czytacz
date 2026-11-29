package pl.czytacz.reader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.LocaleList
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.AlignmentSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineHeightSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import pl.czytacz.book.Book
import pl.czytacz.book.BookPos
import pl.czytacz.data.ReaderSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The paginated reading surface. Each chapter is laid out once as a [StaticLayout] and cut into
 * pages at line boundaries; a page draws the slice of lines that fits the screen. The spoken word
 * is drawn with a translucent background and an underline.
 */
class PageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    interface Listener {
        fun onTapZone(zone: Int)
        fun onPageChanged(pos: BookPos, page: Int, pages: Int)
        fun onLongPressAt(pos: BookPos)
        fun onBrightnessDelta(delta: Float)
    }

    var listener: Listener? = null

    private var book: Book? = null
    private var settings = ReaderSettings()
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val statusPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val underlinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlightPath = Path()
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    private class ChapterLayout(val layout: StaticLayout, val pageStarts: IntArray) {
        val pages get() = pageStarts.size
        fun pageOfLine(line: Int): Int {
            var lo = 0; var hi = pageStarts.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (pageStarts[mid] <= line) lo = mid else hi = mid - 1
            }
            return lo
        }
    }

    private val layouts = LruCache<Int, ChapterLayout>(4)
    private var layoutKey = ""

    var chapter = 0
        private set
    var page = 0
        private set

    /** Spoken range in the current chapter's text, or null. */
    private var highlightChapter = -1
    private var highlightStart = 0
    private var highlightEnd = 0

    // Page-turn animation: the previous page slides out.
    private var animFromChapter = -1
    private var animFromPage = 0
    private var animDirection = 0
    private var animProgress = 1f
    private var animator: ValueAnimator? = null

    private val dp = resources.displayMetrics.density

    private val contentLeft get() = settings.marginDp * dp
    private val contentTop get() = settings.marginDp * dp * 0.8f
    private val statusHeight get() = if (settings.showStatusBar) statusPaint.textSize * 1.8f else 0f
    private val contentWidth get() = (width - 2 * contentLeft).toInt().coerceAtLeast(100)
    private val contentHeight get() = (height - contentTop - statusHeight - settings.marginDp * dp * 0.4f).toInt().coerceAtLeast(100)

    fun setBook(b: Book, pos: BookPos) {
        book = b
        layouts.evictAll()
        chapter = pos.chapter.coerceIn(0, b.chapters.size - 1)
        pendingOffset = pos.offset
        relayoutIfReady()
    }

    private var pendingOffset = -1

    fun applySettings(s: ReaderSettings) {
        val current = currentPos()
        settings = s
        textPaint.typeface = Typeface.create(s.font.family, if (s.bold) Typeface.BOLD else Typeface.NORMAL)
        textPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, s.fontSizeSp, resources.displayMetrics)
        textPaint.color = s.theme.text
        textPaint.textLocales = LocaleList(Locale.forLanguageTag("pl-PL"))
        statusPaint.textSize = 12 * dp
        statusPaint.color = s.theme.status
        highlightPaint.color = s.theme.highlight
        underlinePaint.color = s.theme.text
        underlinePaint.strokeWidth = max(1.5f, dp * 1.2f)
        layouts.evictAll()
        if (current != null) pendingOffset = current.offset
        relayoutIfReady()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val current = if (oldw > 0) currentPos() else null
        layouts.evictAll()
        if (current != null) pendingOffset = current.offset
        relayoutIfReady()
    }

    private fun relayoutIfReady() {
        if (width == 0 || height == 0 || book == null) return
        val cl = layoutFor(chapter) ?: return
        if (pendingOffset >= 0) {
            page = cl.pageOfLine(cl.layout.getLineForOffset(pendingOffset.coerceIn(0, cl.layout.text.length)))
            pendingOffset = -1
        }
        page = page.coerceIn(0, cl.pages - 1)
        notifyPage()
        invalidate()
    }

    private fun layoutFor(index: Int): ChapterLayout? {
        val b = book ?: return null
        if (index !in b.chapters.indices || width == 0) return null
        val key = "${contentWidth}x$contentHeight"
        if (key != layoutKey) { layouts.evictAll(); layoutKey = key }
        layouts.get(index)?.let { return it }
        val ch = b.chapters[index]
        val text = styled(ch.text, ch.hasTitle)
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, contentWidth)
            .setLineSpacing(0f, settings.lineSpacing)
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(if (settings.hyphenate) Layout.HYPHENATION_FREQUENCY_NORMAL else Layout.HYPHENATION_FREQUENCY_NONE)
        if (settings.justify) builder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
        val layout = builder.build()
        val starts = ArrayList<Int>()
        var line = 0
        val h = contentHeight
        while (line < layout.lineCount) {
            starts += line
            val top = layout.getLineTop(line)
            var next = line
            while (next < layout.lineCount && layout.getLineBottom(next) - top <= h) next++
            if (next == line) next = line + 1 // a single line taller than the page
            line = next
        }
        if (starts.isEmpty()) starts += 0
        return ChapterLayout(layout, starts.toIntArray()).also { layouts.put(index, it) }
    }

    private class ParagraphSpacing(private val extra: Int) : LineHeightSpan {
        override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt) {
            val spanEnd = (text as Spanned).getSpanEnd(this)
            if (end >= spanEnd) { fm.descent += extra; fm.bottom += extra }
        }
    }

    private fun styled(text: String, hasTitle: Boolean): CharSequence {
        val s = SpannableString(text)
        val indent = (settings.paragraphIndentEm * textPaint.textSize).toInt()
        val spacing = (settings.paragraphSpacing * textPaint.textSize).toInt()
        var start = 0
        var first = true
        while (start <= text.length) {
            var end = text.indexOf('\n', start)
            if (end < 0) end = text.length
            if (end > start) {
                val flags = Spanned.SPAN_INCLUSIVE_EXCLUSIVE
                val paraEnd = min(end + 1, text.length)
                if (first && hasTitle) {
                    s.setSpan(RelativeSizeSpan(1.35f), start, end, flags)
                    s.setSpan(StyleSpan(Typeface.BOLD), start, end, flags)
                    s.setSpan(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER), start, paraEnd, Spanned.SPAN_PARAGRAPH)
                    s.setSpan(ParagraphSpacing((textPaint.textSize * 1.2f).toInt()), start, paraEnd, Spanned.SPAN_PARAGRAPH)
                } else {
                    if (indent > 0) s.setSpan(LeadingMarginSpan.Standard(indent, 0), start, paraEnd, Spanned.SPAN_PARAGRAPH)
                    if (spacing > 0) s.setSpan(ParagraphSpacing(spacing), start, paraEnd, Spanned.SPAN_PARAGRAPH)
                }
            }
            first = false
            start = end + 1
        }
        return s
    }

    // ---- navigation ----

    fun pagesInChapter(): Int = layoutFor(chapter)?.pages ?: 1

    fun currentPos(): BookPos? {
        val cl = layoutFor(chapter) ?: return null
        val line = cl.pageStarts[page.coerceIn(0, cl.pages - 1)]
        return BookPos(chapter, cl.layout.getLineStart(line))
    }

    /** Text offsets [start, end) shown on the current page. */
    fun pageRange(): IntRange? {
        val cl = layoutFor(chapter) ?: return null
        val p = page.coerceIn(0, cl.pages - 1)
        val start = cl.layout.getLineStart(cl.pageStarts[p])
        val end = if (p + 1 < cl.pages) cl.layout.getLineStart(cl.pageStarts[p + 1]) else cl.layout.text.length
        return start until end
    }

    fun nextPage(animate: Boolean = settings.pageAnimation): Boolean {
        val b = book ?: return false
        val cl = layoutFor(chapter) ?: return false
        if (page + 1 >= cl.pages && chapter + 1 >= b.chapters.size) return false
        startAnim(1, animate)
        if (page + 1 < cl.pages) page++ else { chapter++; page = 0 }
        notifyPage(); invalidate(); return true
    }

    fun prevPage(animate: Boolean = settings.pageAnimation): Boolean {
        if (page == 0 && chapter == 0) return false
        startAnim(-1, animate)
        if (page > 0) page-- else { chapter--; page = (layoutFor(chapter)?.pages ?: 1) - 1 }
        notifyPage(); invalidate(); return true
    }

    fun goTo(pos: BookPos) {
        val b = book ?: return
        chapter = pos.chapter.coerceIn(0, b.chapters.size - 1)
        val cl = layoutFor(chapter)
        if (cl == null) { pendingOffset = pos.offset; return }
        page = cl.pageOfLine(cl.layout.getLineForOffset(pos.offset.coerceIn(0, cl.layout.text.length)))
        animProgress = 1f
        notifyPage(); invalidate()
    }

    /** Whole-book fraction [0, 1] for the current page. */
    fun progress(): Float {
        val b = book ?: return 0f
        val pos = currentPos() ?: return 0f
        if (b.totalChars == 0L) return 0f
        val range = pageRange()
        val end = range?.last?.plus(1) ?: pos.offset
        return ((b.charsBefore(chapter) + end).toFloat() / b.totalChars).coerceIn(0f, 1f)
    }

    private fun notifyPage() {
        val pos = currentPos() ?: return
        listener?.onPageChanged(pos, page, pagesInChapter())
    }

    // ---- spoken word ----

    /** Marks [start, end) of chapter [chapterIndex]; turns to the page holding it. */
    fun setHighlight(chapterIndex: Int, start: Int, end: Int, follow: Boolean = true) {
        highlightChapter = chapterIndex
        highlightStart = start
        highlightEnd = end
        if (follow) {
            if (chapterIndex != chapter) goTo(BookPos(chapterIndex, start))
            else {
                val r = pageRange()
                if (r != null && (start < r.first || start > r.last)) {
                    val cl = layoutFor(chapter)
                    if (cl != null) {
                        val newPage = cl.pageOfLine(cl.layout.getLineForOffset(start))
                        if (newPage == page + 1) nextPage() else { page = newPage; notifyPage() }
                    }
                }
            }
        }
        invalidate()
    }

    fun clearHighlight() {
        highlightChapter = -1
        invalidate()
    }

    // ---- drawing ----

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(settings.theme.background)
        val b = book ?: return
        if (animProgress < 1f && animFromChapter >= 0) {
            val w = width.toFloat()
            val shift = animDirection * w
            canvas.save(); canvas.translate(-shift * animProgress, 0f)
            drawPage(canvas, animFromChapter, animFromPage)
            canvas.restore()
            canvas.save(); canvas.translate(shift * (1 - animProgress), 0f)
            canvas.drawRect(0f, 0f, w, height.toFloat(), Paint().apply { color = settings.theme.background })
            drawPage(canvas, chapter, page)
            canvas.restore()
        } else drawPage(canvas, chapter, page)
        if (settings.showStatusBar) drawStatus(canvas, b)
    }

    private fun drawPage(canvas: Canvas, chapterIndex: Int, pageIndex: Int) {
        val cl = layoutFor(chapterIndex) ?: return
        val p = pageIndex.coerceIn(0, cl.pages - 1)
        val firstLine = cl.pageStarts[p]
        val endLine = if (p + 1 < cl.pages) cl.pageStarts[p + 1] else cl.layout.lineCount
        val layout = cl.layout
        val top = layout.getLineTop(firstLine).toFloat()
        val bottom = layout.getLineTop(endLine).toFloat()
        canvas.save()
        canvas.translate(contentLeft, contentTop - top)
        canvas.clipRect(-contentLeft, top, contentWidth + contentLeft, bottom)
        if (highlightChapter == chapterIndex && highlightEnd > highlightStart) {
            highlightPath.reset()
            layout.getSelectionPath(highlightStart, highlightEnd, highlightPath)
            canvas.drawPath(highlightPath, highlightPaint)
            val l0 = layout.getLineForOffset(highlightStart)
            val l1 = layout.getLineForOffset(max(highlightStart, highlightEnd - 1))
            for (line in l0..l1) {
                val s = max(highlightStart, layout.getLineStart(line))
                val e = min(highlightEnd, layout.getLineVisibleEnd(line))
                if (e <= s) continue
                val x0 = layout.getPrimaryHorizontal(s)
                val x1 = if (e >= layout.getLineVisibleEnd(line)) layout.getLineRight(line) else layout.getPrimaryHorizontal(e)
                val y = layout.getLineBaseline(line) + textPaint.textSize * 0.18f
                canvas.drawLine(min(x0, x1), y, max(x0, x1), y, underlinePaint)
            }
        }
        layout.draw(canvas)
        canvas.restore()
    }

    private val rect = RectF()

    private fun drawStatus(canvas: Canvas, b: Book) {
        val y = height - statusPaint.textSize * 0.7f
        val left = contentLeft
        val right = width - contentLeft
        val pages = pagesInChapter()
        val pct = (progress() * 100).toInt()
        val rightText = "${page + 1}/$pages   $pct%   ${timeFormat.format(Date())}"
        val rw = statusPaint.measureText(rightText)
        canvas.drawText(rightText, right - rw, y, statusPaint)
        val title = b.chapters.getOrNull(chapter)?.title ?: b.title
        val avail = right - left - rw - 16 * dp
        if (avail > 20) {
            val t = TextUtils.ellipsize(title, statusPaint, avail, TextUtils.TruncateAt.END)
            canvas.drawText(t, 0, t.length, left, y, statusPaint)
        }
        // Thin progress line above the status text.
        val barY = height - statusHeight + 2 * dp
        rect.set(left, barY, right, barY + dp)
        statusPaint.alpha = 60
        canvas.drawRect(rect, statusPaint)
        statusPaint.alpha = 160
        rect.right = left + (right - left) * progress()
        canvas.drawRect(rect, statusPaint)
        statusPaint.alpha = 255
    }

    private fun startAnim(direction: Int, animate: Boolean) {
        animator?.cancel()
        if (!animate) { animProgress = 1f; return }
        animFromChapter = chapter
        animFromPage = page
        animDirection = direction
        animProgress = 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { animProgress = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    // ---- touch ----

    fun offsetAt(x: Float, y: Float): Int? {
        val cl = layoutFor(chapter) ?: return null
        val layout = cl.layout
        val top = layout.getLineTop(cl.pageStarts[page.coerceIn(0, cl.pages - 1)])
        val line = layout.getLineForVertical((y - contentTop + top).toInt())
        return layout.getOffsetForHorizontal(line, x - contentLeft)
    }

    private var brightnessDrag = false

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            brightnessDrag = settings.brightnessGesture && e.x < width * 0.12f
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val col = (e.x / width * 3).toInt().coerceIn(0, 2)
            val row = (e.y / height * 3).toInt().coerceIn(0, 2)
            listener?.onTapZone(row * 3 + col)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val off = offsetAt(e.x, e.y) ?: return
            listener?.onLongPressAt(BookPos(chapter, off))
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (brightnessDrag && abs(dy) > abs(dx)) {
                listener?.onBrightnessDelta(dy / height)
                return true
            }
            return false
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (brightnessDrag) return false
            if (abs(vx) > abs(vy) && abs(vx) > 400) {
                if (vx < 0) nextPage() else prevPage()
                return true
            }
            return false
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event) || super.onTouchEvent(event)
}
