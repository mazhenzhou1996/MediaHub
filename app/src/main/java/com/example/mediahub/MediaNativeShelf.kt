package com.example.mediahub

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.animation.ValueAnimator
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 视频/小说/音乐书架共用的木纹底图与隔板绘制。 */
internal object NativeShelfArt {
    private var wood: Bitmap? = null

    fun woodBitmap(context: Context): Bitmap? {
        wood?.let { return it }
        val b = runCatching {
            BitmapFactory.decodeResource(context.applicationContext.resources, R.drawable.shelf_wood_small)
        }.getOrNull()
        wood = b
        return b
    }

    /** 在画布上铺满木纹背板。 */
    fun drawWood(canvas: Canvas, context: Context, w: Float, h: Float, paint: Paint) {
        val wb = woodBitmap(context)
        if (wb != null) canvas.drawBitmap(wb, null, RectF(0f, 0f, w, h), paint)
        else canvas.drawColor(0xFFB58B63.toInt())
    }

    /** 画木隔板：木纹 centerCrop + 竖向压暗渐变 + 上下边线。 */
    fun drawPlank(
        canvas: Canvas,
        context: Context,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        paint: Paint,
        srcRect: Rect,
        dstRect: RectF,
        scrim: LinearGradient
    ) {
        val wb = woodBitmap(context)
        val dw = right - left
        val dh = bottom - top
        if (wb != null && dw > 0f && dh > 0f) {
            val bw = wb.width.toFloat()
            val bh = wb.height.toFloat()
            val scale = max(dw / bw, dh / bh)
            val sw = (dw / scale).coerceAtMost(bw)
            val sh = (dh / scale).coerceAtMost(bh)
            val sx = (bw - sw) / 2f
            val sy = (bh - sh) / 2f
            srcRect.set(
                sx.toInt(), sy.toInt(),
                (sx + sw).toInt().coerceAtLeast(sx.toInt() + 1),
                (sy + sh).toInt().coerceAtLeast(sy.toInt() + 1)
            )
            dstRect.set(left, top, right, bottom)
            canvas.drawBitmap(wb, srcRect, dstRect, paint)
        }
        val sp = Paint()
        sp.shader = scrim
        canvas.drawRect(left, top, right, bottom, sp)
        val d = context.resources.displayMetrics.density
        val edgeTop = Paint().apply { color = 0x55FFFFFF }
        val edgeBottom = Paint().apply { color = 0x88000000.toInt() }
        canvas.drawRect(left, top, right, top + 1.5f * d, edgeTop)
        canvas.drawRect(left, bottom - 2f * d, right, bottom, edgeBottom)
    }

    /** 画木隔板上的书名（最多两行，居中，带阴影）。 */
    fun drawPlankTitle(
        canvas: Canvas,
        title: String,
        left: Float,
        right: Float,
        plankTop: Float,
        plankH: Float,
        paint: TextPaint,
        padH: Float
    ) {
        if (title.isBlank()) return
        val maxW = (right - left - padH * 2f).roundToInt().coerceAtLeast(1)
        val lay = StaticLayout.Builder.obtain(title, 0, title.length, paint, maxW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .setLineSpacing(0f, 1f)
            .build()
        canvas.save()
        canvas.translate(left + padH, plankTop + (plankH - lay.height) / 2f)
        lay.draw(canvas)
        canvas.restore()
    }

    fun centerCrop(
        canvas: Canvas,
        bmp: Bitmap,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        paint: Paint,
        src: Rect,
        dst: RectF,
        alignEnd: Boolean = false
    ) {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        val dw = r - l
        val dh = b - t
        if (dw <= 0f || dh <= 0f) return
        val scale = max(dw / bw, dh / bh)
        val sw = (dw / scale).coerceAtMost(bw)
        val sh = (dh / scale).coerceAtMost(bh)
        val sx = if (alignEnd) bw - sw else (bw - sw) / 2f
        val sy = (bh - sh) / 2f
        src.set(
            sx.toInt(), sy.toInt(),
            (sx + sw).toInt().coerceAtLeast(sx.toInt() + 1),
            (sy + sh).toInt().coerceAtLeast(sy.toInt() + 1)
        )
        dst.set(l, t, r, b)
        canvas.drawBitmap(bmp, src, dst, paint)
    }

    fun centerFit(
        canvas: Canvas,
        bmp: Bitmap,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        paint: Paint,
        dst: RectF
    ) {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        val dw = r - l
        val dh = b - t
        if (dw <= 0f || dh <= 0f) return
        val scale = min(dw / bw, dh / bh)
        val outW = bw * scale
        val outH = bh * scale
        val left = l + (dw - outW) / 2f
        val top = t + (dh - outH) / 2f
        dst.set(left, top, left + outW, top + outH)
        canvas.drawBitmap(bmp, null, dst, paint)
    }
}

// ---------------------------------------------------------------------------
// 视频 / AV / 动漫 书架：原生 RecyclerView + StaggeredGridLayoutManager 混排
// ---------------------------------------------------------------------------

internal data class VideoShelfSpec(
    val colWidth: Int,
    val topGap: Int,
    val plankH: Int,
    val innerLeft: Int,
    val innerW: Int,
    val horizImageH: Int
) {
    val horizontalCellH: Int get() = topGap + horizImageH + plankH
    fun cellH(portrait: Boolean): Int =
        if (portrait) topGap + (horizImageH * 2 + topGap + plankH) + plankH
        else horizontalCellH
}

/** 视频封面的内存位图 + 宽高比 + 时长缓存，后台生成封面/探测时长后主线程回调刷新。 */
internal object VideoCoverStore {
    private val lock = Any()
    private val cache = object : LruCache<String, Bitmap>(cacheSizeKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val aspects = ConcurrentHashMap<String, Float>()   // item.key -> 宽高比（0 表示无封面/失败）
    private val inFlight = HashSet<String>()
    private val callbacks = HashMap<String, MutableList<() -> Unit>>()
    private val done = ConcurrentHashMap.newKeySet<String>()
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())

    private fun cacheSizeKb(): Int {
        val max = Runtime.getRuntime().maxMemory() / 1024
        return (max / 8).coerceIn(16 * 1024, 64 * 1024).toInt()
    }

    private fun keyOf(file: File): String = "${file.absolutePath}:${file.lastModified()}"

    fun isDone(itemKey: String): Boolean = done.contains(itemKey)

    fun aspectOf(itemKey: String): Float = aspects[itemKey] ?: 0f

    fun durationOf(itemKey: String): Long = mediaDurationCache[itemKey] ?: 0L

    fun peek(context: Context, item: MediaItem): Bitmap? {
        val f = videoCoverFile(context.applicationContext, item)
        if (!f.isFile) return null
        return cache.get(keyOf(f))
    }

    fun request(context: Context, item: MediaItem, onReady: () -> Unit) {
        val key = item.key
        if (done.contains(key)) {
            onReady()
            return
        }
        val start = synchronized(lock) {
            callbacks.getOrPut(key) { mutableListOf() }.add(onReady)
            inFlight.add(key)
        }
        if (!start) return
        val app = context.applicationContext
        executor.execute {
            runCatching {
                var f = videoCoverFile(app, item)
                if (!f.isFile || f.length() == 0L) {
                    runCatching { ensureVideoCover(app, item) }
                    f = videoCoverFile(app, item)
                }
                val ok = f.isFile && f.length() > 0L
                val aspect = if (ok) bitmapAspect(f) ?: 0f else 0f
                aspects[key] = aspect
                val dur = mediaDurationCache[key]
                    ?: runCatching { probeMediaDuration(app, item) }.getOrNull()
                        ?.takeIf { it > 0 }?.also { mediaDurationCache[key] = it }
                if (ok && aspect > 0f) {
                    val ck = keyOf(f)
                    if (cache.get(ck) == null) {
                        val bmp = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
                        if (bmp != null) cache.put(ck, bmp)
                    }
                }
            }
            done.add(key)
            val cbs = synchronized(lock) { inFlight.remove(key); callbacks.remove(key) }
            main.post { cbs?.forEach { it() } }
        }
    }
}

internal class VideoShelfCellView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val dp = { v: Float -> v * density }
    private var spec: VideoShelfSpec? = null
    private var mode = MODE_SINGLE
    private var titleText = ""
    private var aspect = 0f
    private var durationMs = 0L
    private var mainBitmap: Bitmap? = null
    private var memberBitmaps: List<Bitmap?> = emptyList()
    private var memberCount = 0
    private var badgeText: String? = null
    private var bgHorizontal: Bitmap? = null
    private var bgPortrait: Bitmap? = null

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 22f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        isSubpixelText = true
    }
    private val badgeBgPaint = Paint().apply { color = 0xAD000000.toInt() }
    private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        isSubpixelText = true
    }
    private val plankTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(4f, 0f, 0f, 0x66000000)
        isSubpixelText = true
    }

    private fun isPortrait(): Boolean = mode == MODE_SINGLE && aspect > 0.01f && aspect < 0.95f

    fun bindSingle(s: VideoShelfSpec, name: String, cover: Bitmap?, coverAspect: Float, duration: Long) {
        spec = s
        mode = MODE_SINGLE
        titleText = name
        mainBitmap = cover
        aspect = coverAspect
        durationMs = duration
        memberBitmaps = emptyList()
        memberCount = 0
        badgeText = null
        ensureBackgrounds(s)
        applyHeight(s)
        invalidate()
    }

    fun bindGroup(s: VideoShelfSpec, name: String, total: Int, covers: List<Bitmap?>) {
        spec = s
        mode = MODE_GROUP
        titleText = name
        mainBitmap = null
        aspect = 0f
        durationMs = 0L
        memberBitmaps = covers
        memberCount = total
        badgeText = "${total}部"
        ensureBackgrounds(s)
        applyHeight(s)
        invalidate()
    }

    private fun applyHeight(s: VideoShelfSpec) {
        val target = s.cellH(isPortrait())
        val lp = layoutParams
        if (lp != null && lp.height != target) {
            lp.height = target
            requestLayout()
        } else if (lp == null) {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, target)
        }
    }

    private fun ensureBackgrounds(s: VideoShelfSpec) {
        if (bgHorizontal != null && bgPortrait != null && cachedSpec == s) return
        cachedSpec = s
        bgHorizontal = buildBg(s, s.horizontalCellH)
        bgPortrait = buildBg(s, s.cellH(true))
    }

    private var cachedSpec: VideoShelfSpec? = null

    private fun buildBg(s: VideoShelfSpec, cellH: Int): Bitmap? {
        if (s.colWidth <= 0 || cellH <= 0) return null
        val out = Bitmap.createBitmap(s.colWidth, cellH, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val w = s.colWidth.toFloat()
        NativeShelfArt.drawWood(c, context, w, cellH.toFloat(), bmpPaint)
        val imgH = cellH - s.topGap - s.plankH
        val plankTop = (s.topGap + imgH).toFloat()
        val plankBottom = plankTop + s.plankH
        val scrim = LinearGradient(
            0f, plankTop, 0f, plankBottom,
            intArrayOf(0x55000000, 0x40200F02, 0x70000000),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        NativeShelfArt.drawPlank(c, context, 0f, plankTop, w, plankBottom, bmpPaint, srcRect, dstRect, scrim)
        return out
    }

    override fun onDraw(canvas: Canvas) {
        val s = spec ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val portrait = isPortrait()
        val imgH = if (portrait) s.horizImageH * 2 + s.topGap + s.plankH else s.horizImageH
        val bg = if (portrait) bgPortrait else bgHorizontal
        if (bg != null) canvas.drawBitmap(bg, 0f, 0f, null)
        else NativeShelfArt.drawWood(canvas, context, w, h, bmpPaint)

        val left = s.innerLeft.toFloat()
        val right = (s.innerLeft + s.innerW).toFloat()
        val top = s.topGap.toFloat()
        val bottom = top + imgH

        fillPaint.color = 0xFF111111.toInt()
        if (mode == MODE_SINGLE) {
            canvas.drawRect(left, top, right, bottom, fillPaint)
            val bmp = mainBitmap
            if (bmp != null) {
                NativeShelfArt.centerFit(canvas, bmp, left, top, right, bottom, bmpPaint, dstRect)
            } else {
                canvas.drawText("视频", (left + right) / 2f, top + imgH / 2f - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint)
            }
            if (durationMs > 0) {
                drawBadge(canvas, formatDurationLabel(durationMs), right, top, badgeTextPaint, badgeBgPaint, dp(6f), dp(2f), 0xAD000000.toInt())
            }
        } else {
            val peeks = (memberCount - 1).coerceIn(0, 3)
            val peek = dp(5f)
            val mainW = (right - left) - peek * peeks
            for (index in peeks downTo 1) {
                val rr = left + mainW + peek * index
                canvas.drawRect(left, top, rr, bottom, fillPaint)
                memberBitmaps.getOrNull(index)?.let { bmp ->
                    NativeShelfArt.centerCrop(canvas, bmp, left, top, rr, bottom, bmpPaint, srcRect, dstRect, alignEnd = true)
                }
            }
            canvas.drawRect(left, top, left + mainW, bottom, fillPaint)
            val main = memberBitmaps.getOrNull(0)
            if (main != null) {
                NativeShelfArt.centerFit(canvas, main, left, top, left + mainW, bottom, bmpPaint, dstRect)
            } else {
                canvas.drawText("视频", (left + left + mainW) / 2f, top + imgH / 2f - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint)
            }
            badgeText?.let {
                drawBadge(canvas, it, right, top, badgeTextPaint, badgeBgPaint, dp(7f), dp(3f), 0xC7000000.toInt(), 14f * resources.displayMetrics.scaledDensity)
            }
        }

        val plankTop = top + imgH
        NativeShelfArt.drawPlankTitle(canvas, titleText, 0f, w, plankTop, s.plankH.toFloat(), plankTitlePaint, dp(8f))
    }

    private fun drawBadge(
        canvas: Canvas,
        text: String,
        boxRight: Float,
        boxTop: Float,
        paint: TextPaint,
        bgPaint: Paint,
        padH: Float,
        padV: Float,
        bgColor: Int,
        textSize: Float = 13f * resources.displayMetrics.scaledDensity
    ) {
        paint.textSize = textSize
        val tw = paint.measureText(text)
        val fm = paint.fontMetrics
        val th = fm.descent - fm.ascent
        val bw = tw + padH * 2
        val bh = th + padV * 2
        val margin = dp(6f)
        val r = boxRight - margin
        val t = boxTop + margin
        bgPaint.color = bgColor
        canvas.drawRect(r - bw, t, r, t + bh, bgPaint)
        canvas.drawText(text, r - bw + padH, t + padV - fm.ascent, paint)
    }

    companion object {
        const val MODE_SINGLE = 1
        const val MODE_GROUP = 2
    }
}

internal class VideoShelfAdapter(private val context: Context) : RecyclerView.Adapter<VideoShelfAdapter.VH>() {
    class VH(val view: VideoShelfCellView) : RecyclerView.ViewHolder(view)

    var groups: List<MediaGroup> = emptyList()
    var spec: VideoShelfSpec? = null
    var onOpenItem: (MediaItem) -> Unit = {}
    var onOpenGroup: (MediaGroup) -> Unit = {}
    private val positions = HashMap<String, Int>()
    private val main = Handler(Looper.getMainLooper())

    fun submit(newGroups: List<MediaGroup>) {
        groups = newGroups
        positions.clear()
        newGroups.forEachIndexed { i, g -> positions[g.key] = i }
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    fun updateSpec(newSpec: VideoShelfSpec) {
        if (spec == newSpec) return
        spec = newSpec
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    private fun notifyKey(key: String) {
        // 封面/时长回调可能发生在布局或滚动过程中，统一 post 到消息队列再刷新，避免
        // RecyclerView 抛 “Cannot call this method while RecyclerView is computing a layout or scrolling”。
        main.post {
            val pos = positions[key] ?: return@post
            if (pos < groups.size) notifyItemChanged(pos)
        }
    }

    override fun getItemCount(): Int = groups.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = VideoShelfCellView(parent.context)
        v.layoutParams = StaggeredGridLayoutManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            spec?.horizontalCellH ?: ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val s = spec ?: return
        val g = groups[position]
        val view = holder.view
        if (g.isCollection) {
            val members = g.items.take(4)
            val covers = members.map { VideoCoverStore.peek(context, it) }
            view.bindGroup(s, g.name, g.items.size, covers)
            view.setOnClickListener { onOpenGroup(g) }
            val allDone = members.all { VideoCoverStore.isDone(it.key) }
            if (!allDone) {
                members.forEach { m ->
                    VideoCoverStore.request(context, m) { notifyKey(g.key) }
                }
            }
        } else {
            val item = g.first
            view.bindSingle(
                s,
                item.name,
                VideoCoverStore.peek(context, item),
                VideoCoverStore.aspectOf(item.key),
                VideoCoverStore.durationOf(item.key)
            )
            view.setOnClickListener { onOpenItem(item) }
            if (!VideoCoverStore.isDone(item.key)) {
                VideoCoverStore.request(context, item) { notifyKey(g.key) }
            }
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.view.setOnClickListener(null)
    }
}

/** 视频书架控制器：StaggeredGrid 混排 + 头部折叠联动 + 惯性吸附。 */
internal class VideoShelfController(
    private val context: Context,
    private val headerScroll: ShelfHeaderScrollState
) {
    val adapter = VideoShelfAdapter(context)
    private var recyclerView: RecyclerView? = null
    private var columns = 0
    private var lastGroups: List<MediaGroup> = emptyList()
    private var lastSpec: VideoShelfSpec? = null
    private var lastHeaderPx = -1
    private var pendingScrollTop = false
    private var snapAnimator: ValueAnimator? = null

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            if (dy > 0) headerScroll.bumpDownScrollTick()
            if (!snapDriven) applyHeaderDelta(dy)
        }

        override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) snapHeader(rv)
        }
    }

    private var snapDriven = false

    private fun applyHeaderDelta(dy: Int) {
        val h = headerScroll.heightPx
        if (h <= 0 || dy == 0) return
        val cur = headerScroll.offsetPx
        val next = (cur - dy).coerceIn(-h.toFloat(), 0f)
        if (next != cur) headerScroll.offsetPx = next
    }

    private fun snapHeader(rv: RecyclerView) {
        val h = headerScroll.heightPx
        if (h <= 0) return
        val cur = headerScroll.offsetPx
        if (cur >= 0f || cur <= -h.toFloat()) return
        val target = if (cur > -h / 2f) 0f else -h.toFloat()
        snapAnimator?.cancel()
        snapDriven = true
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            addUpdateListener { anim ->
                val rvNow = recyclerView ?: return@addUpdateListener
                if (rvNow.scrollState != RecyclerView.SCROLL_STATE_IDLE) return@addUpdateListener
                val f = anim.animatedValue as Float
                val want = cur + (target - cur) * f
                val now = headerScroll.offsetPx
                val d = (now - want).roundToInt()
                if (d != 0) rvNow.scrollBy(0, d)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    snapDriven = false
                }
            })
            start()
        }
    }

    fun attach(rv: RecyclerView) {
        recyclerView = rv
        rv.layoutManager = StaggeredGridLayoutManager(columns.coerceAtLeast(2), StaggeredGridLayoutManager.VERTICAL)
        rv.adapter = adapter
        rv.itemAnimator = null
        rv.clipToPadding = false
        rv.setHasFixedSize(false)
        rv.addOnScrollListener(scrollListener)
    }

    fun detach() {
        snapAnimator?.cancel()
        recyclerView?.removeOnScrollListener(scrollListener)
        recyclerView = null
    }

    fun scrollToTop() {
        pendingScrollTop = true
        doScrollToTop()
    }

    private fun doScrollToTop() {
        val rv = recyclerView ?: return
        snapAnimator?.cancel()
        (rv.layoutManager as? StaggeredGridLayoutManager)?.scrollToPositionWithOffset(0, 0)
        headerScroll.offsetPx = 0f
    }

    fun update(
        groups: List<MediaGroup>,
        spec: VideoShelfSpec,
        newColumns: Int,
        headerPx: Int,
        bottomPad: Int,
        onOpenItem: (MediaItem) -> Unit,
        onOpenGroup: (MediaGroup) -> Unit
    ) {
        adapter.onOpenItem = onOpenItem
        adapter.onOpenGroup = onOpenGroup
        val rv = recyclerView ?: return
        val lm = rv.layoutManager as? StaggeredGridLayoutManager
        val columnChanged = lm != null && lm.spanCount != newColumns
        columns = newColumns
        val oldPad = rv.paddingTop
        if (rv.paddingTop != headerPx || rv.paddingBottom != bottomPad) {
            rv.setPadding(0, headerPx, 0, bottomPad)
            if (oldPad != headerPx && oldPad >= 0) {
                // 头部高度首次量出来后 paddingTop 变大：把第一排对齐到新的头部下沿，避免被标签挡住。
                rv.post {
                    val r = recyclerView ?: return@post
                    val lms = r.layoutManager as? StaggeredGridLayoutManager ?: return@post
                    val firsts = lms.findFirstVisibleItemPositions(null)
                    if (firsts.isNotEmpty() && firsts.minOrNull() == 0) {
                        var top = Int.MAX_VALUE
                        for (p in firsts) {
                            val v = lms.findViewByPosition(p) ?: continue
                            if (v.top < top) top = v.top
                        }
                        if (top < r.paddingTop) {
                            r.scrollBy(0, -(r.paddingTop - top))
                            headerScroll.offsetPx = 0f
                        }
                    }
                }
            }
        }
        if (adapter.spec != spec) adapter.updateSpec(spec)
        if (lastGroups != groups) {
            lastGroups = groups
            adapter.submit(groups)
        }
        if (columnChanged && lm != null) {
            lm.spanCount = newColumns
            lm.scrollToPositionWithOffset(0, 0)
            headerScroll.offsetPx = 0f
        }
        if (pendingScrollTop) {
            pendingScrollTop = false
            doScrollToTop()
        }
        lastSpec = spec
        lastHeaderPx = headerPx
    }
}

// ---------------------------------------------------------------------------
// 小说书架：原生 RecyclerView + 自绘纸质文字封面
// ---------------------------------------------------------------------------

internal class NovelShelfCellView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val dp = { v: Float -> v * density }
    private var spec: ShelfCellSpec? = null
    private var nameText = ""
    private var coverTitle = ""
    private var bg: Bitmap? = null
    private var paperPaint: Paint? = null
    private var borderPaint: Paint? = null
    private var titleLayout: StaticLayout? = null
    private var titleKey = ""

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val coverTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF173B7A.toInt()
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        isSubpixelText = true
    }
    private val plankTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(4f, 0f, 0f, 0x66000000)
        isSubpixelText = true
    }

    fun bind(s: ShelfCellSpec, name: String) {
        spec = s
        nameText = name
        coverTitle = name.trim()
            .removeSuffix(".txt")
            .removeSuffix(".TXT")
            .trim()
            .ifBlank { "未命名小说" }
        if (cachedSpec != s) {
            cachedSpec = s
            bg = ShelfBackgroundCache.get(context, s, shadow = true)
        }
        val lp = layoutParams
        if (lp != null && lp.height != s.cellH) {
            lp.height = s.cellH
            requestLayout()
        }
        titleKey = ""
        invalidate()
    }

    fun bindEmpty(s: ShelfCellSpec) {
        spec = s
        nameText = ""
        coverTitle = ""
        if (cachedSpec != s) {
            cachedSpec = s
            bg = ShelfBackgroundCache.get(context, s, shadow = false)
        }
        val lp = layoutParams
        if (lp != null && lp.height != s.cellH) {
            lp.height = s.cellH
            requestLayout()
        }
        titleKey = ""
        invalidate()
    }

    private var cachedSpec: ShelfCellSpec? = null

    private fun ensurePaper(s: ShelfCellSpec) {
        val key = "${s.coverW}x${s.coverH}|$coverTitle"
        if (titleLayout != null && titleKey == key) return
        titleKey = key
        val coverWdp = s.coverW / density
        val base = (coverWdp * 0.105f).coerceIn(12f, 23f)
        val factor = when {
            coverTitle.length > 60 -> 0.62f
            coverTitle.length > 40 -> 0.72f
            coverTitle.length > 24 -> 0.84f
            coverTitle.length > 12 -> 0.94f
            else -> 1f
        }
        val sp = base * factor
        coverTextPaint.textSize = sp * resources.displayMetrics.scaledDensity
        val padH = dp(12f)
        val padV = dp(14f)
        val maxW = (s.coverW - padH * 2f).roundToInt().coerceAtLeast(1)
        val availH = (s.coverH - padV * 2f).roundToInt().coerceAtLeast(1)
        val fm = coverTextPaint.fontMetrics
        val lineH = ((fm.descent - fm.ascent + fm.leading) * 1.28f).coerceAtLeast(1f)
        var lines = 8.coerceAtMost((availH / lineH).toInt().coerceAtLeast(1))
        var lay = buildLayout(maxW, lines)
        while (lay.height > availH && lines > 1) {
            lines -= 1
            lay = buildLayout(maxW, lines)
        }
        titleLayout = lay
    }

    private fun buildLayout(maxW: Int, maxLines: Int): StaticLayout =
        StaticLayout.Builder.obtain(coverTitle, 0, coverTitle.length, coverTextPaint, maxW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.28f)
            .build()

    override fun onDraw(canvas: Canvas) {
        val s = spec ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (bg == null) bg = ShelfBackgroundCache.get(context, s, shadow = true)
        bg?.let { canvas.drawBitmap(it, 0f, 0f, null) }

        val left = (w - s.coverW) / 2f
        val top = s.topGap.toFloat()
        val right = left + s.coverW
        val bottom = top + s.coverH
        if (coverTitle.isNotEmpty()) {
            // 纸质封面：米色竖向渐变 + 细蓝边框
            val paper = paperPaint ?: Paint().also { paperPaint = it }
            paper.shader = LinearGradient(
                0f, top, 0f, bottom,
                intArrayOf(0xFFFFF8EA.toInt(), 0xFFEED9B8.toInt()),
                null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(left, top, right, bottom, paper)
            val border = borderPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).also { borderPaint = it }
            border.style = Paint.Style.STROKE
            border.strokeWidth = dp(1f)
            border.color = 0x552F6BD8
            canvas.drawRect(left + dp(0.5f), top + dp(0.5f), right - dp(0.5f), bottom - dp(0.5f), border)

            ensurePaper(s)
            titleLayout?.let { lay ->
                val availH = s.coverH - dp(28f)
                canvas.save()
                canvas.translate(left + dp(12f), top + dp(14f) + (availH - lay.height) / 2f)
                lay.draw(canvas)
                canvas.restore()
            }
        }

        val plankTop = top + s.coverH
        NativeShelfArt.drawPlankTitle(canvas, nameText, 0f, w, plankTop, s.plankH.toFloat(), plankTitlePaint, dp(8f))
    }
}

internal class NovelShelfAdapter(private val context: Context) : RecyclerView.Adapter<NovelShelfAdapter.VH>() {
    class VH(val view: NovelShelfCellView) : RecyclerView.ViewHolder(view)

    var items: List<MediaItem> = emptyList()
    var fillers = 0
    var spec: ShelfCellSpec? = null
    var onOpen: (MediaItem) -> Unit = {}

    fun submit(newItems: List<MediaItem>, newFillers: Int) {
        items = newItems
        fillers = newFillers
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    fun updateSpec(newSpec: ShelfCellSpec) {
        if (spec == newSpec) return
        spec = newSpec
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size + fillers

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = NovelShelfCellView(parent.context)
        v.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            spec?.cellH ?: ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val s = spec ?: return
        if (position >= items.size) {
            // 末尾补齐的木格：只画木纹 + 隔板，不画封面和书名
            holder.view.bindEmpty(s)
            holder.view.setOnClickListener(null)
            return
        }
        val item = items[position]
        holder.view.bind(s, item.name)
        holder.view.setOnClickListener { onOpen(item) }
    }

    override fun onViewRecycled(holder: VH) {
        holder.view.setOnClickListener(null)
    }
}

internal class NovelShelfController(
    private val context: Context,
    private val headerScroll: ShelfHeaderScrollState
) {
    val adapter = NovelShelfAdapter(context)
    private var recyclerView: RecyclerView? = null
    private var columns = 0
    private var lastItems: List<MediaItem> = emptyList()
    private var lastFillers = -1
    private var lastSpec: ShelfCellSpec? = null
    private var lastHeaderPx = -1
    private var pendingScrollTop = false
    private var snapAnimator: ValueAnimator? = null
    private var lastHeaderOffset = Float.NaN
    private var savedPortrait = Pair(0, 0)
    private var savedLandscape = Pair(0, 0)

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            if (dy > 0) headerScroll.bumpDownScrollTick()
            applyHeader(rv)
        }

        override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) snapHeader(rv)
        }
    }

    private fun calcScrollOffset(rv: RecyclerView): Int {
        val lm = rv.layoutManager as? GridLayoutManager ?: return 0
        val cols = lm.spanCount.coerceAtLeast(1)
        val cellH = adapter.spec?.cellH ?: return 0
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return 0
        val child = lm.findViewByPosition(first) ?: return 0
        val rowTop = (first / cols) * cellH
        return (rv.paddingTop + rowTop - child.top).coerceAtLeast(0)
    }

    private fun applyHeader(rv: RecyclerView) {
        val h = headerScroll.heightPx
        if (h <= 0) return
        val s = calcScrollOffset(rv)
        val target = -min(s, h).toFloat()
        if (target != lastHeaderOffset) {
            lastHeaderOffset = target
            headerScroll.offsetPx = target
        }
    }

    private fun snapHeader(rv: RecyclerView) {
        val h = headerScroll.heightPx
        if (h <= 0) return
        val s = calcScrollOffset(rv)
        if (s <= 0 || s >= h) return
        val target = if (s < h / 2) 0 else h
        snapAnimator?.cancel()
        val start = s
        snapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            addUpdateListener { anim ->
                val rvNow = recyclerView ?: return@addUpdateListener
                if (rvNow.scrollState != RecyclerView.SCROLL_STATE_IDLE) return@addUpdateListener
                val f = anim.animatedValue as Float
                val want = (start + (target - start) * f).roundToInt()
                val cur = calcScrollOffset(rvNow)
                val d = want - cur
                if (d != 0) rvNow.scrollBy(0, d)
            }
            start()
        }
    }

    fun attach(rv: RecyclerView) {
        recyclerView = rv
        rv.layoutManager = GridLayoutManager(context, columns.coerceAtLeast(4))
        rv.adapter = adapter
        rv.itemAnimator = null
        rv.clipToPadding = false
        rv.setHasFixedSize(true)
        rv.addOnScrollListener(scrollListener)
        if (columns == 0) columns = 4
    }

    fun detach() {
        snapAnimator?.cancel()
        recyclerView?.removeOnScrollListener(scrollListener)
        recyclerView = null
    }

    fun scrollToTop() {
        pendingScrollTop = true
        doScrollToTop()
    }

    private fun doScrollToTop() {
        val rv = recyclerView ?: return
        snapAnimator?.cancel()
        (rv.layoutManager as? GridLayoutManager)?.scrollToPositionWithOffset(0, 0)
        lastHeaderOffset = 0f
        headerScroll.offsetPx = 0f
        rv.post { recyclerView?.let { applyHeader(it) } }
    }

    fun update(
        items: List<MediaItem>,
        fillers: Int,
        spec: ShelfCellSpec,
        newColumns: Int,
        headerPx: Int,
        bottomPad: Int,
        onOpen: (MediaItem) -> Unit
    ) {
        adapter.onOpen = onOpen
        val rv = recyclerView ?: return
        val lm = rv.layoutManager as? GridLayoutManager
        val columnChanged = lm != null && lm.spanCount != newColumns
        if (columnChanged && lm != null && adapter.spec != null) {
            val first = lm.findFirstVisibleItemPosition()
            val child = if (first != RecyclerView.NO_POSITION) lm.findViewByPosition(first) else null
            val offset = if (child != null) rv.paddingTop - child.top else 0
            if (columns == 4) savedPortrait = Pair(first.coerceAtLeast(0), offset)
            else if (columns == 5) savedLandscape = Pair(first.coerceAtLeast(0), offset)
        }
        columns = newColumns
        val oldPad = rv.paddingTop
        if (rv.paddingTop != headerPx || rv.paddingBottom != bottomPad) {
            rv.setPadding(0, headerPx, 0, bottomPad)
            if (oldPad != headerPx && oldPad >= 0) {
                // 头部高度首次量出来后 paddingTop 会变大：RecyclerView 会把旧位置的格子留在原地，
                // 这里在布局完成后把顶部第一排对齐到新的头部下沿，避免被标签挡住。
                rv.post {
                    val r = recyclerView ?: return@post
                    val lmg = r.layoutManager as? GridLayoutManager ?: return@post
                    if (lmg.findFirstVisibleItemPosition() == 0) {
                        val child = lmg.findViewByPosition(0)
                        if (child != null && child.top < r.paddingTop) {
                            r.scrollBy(0, -(r.paddingTop - child.top))
                            lastHeaderOffset = 0f
                            headerScroll.offsetPx = 0f
                        }
                    }
                    applyHeader(r)
                }
            }
        }
        if (adapter.spec != spec) adapter.updateSpec(spec)
        if (lastItems != items || lastFillers != fillers) {
            lastItems = items
            lastFillers = fillers
            adapter.submit(items, fillers)
        }
        if (columnChanged && lm != null) {
            lm.spanCount = newColumns
            val restored = if (newColumns == 4) savedPortrait else savedLandscape
            lm.scrollToPositionWithOffset(restored.first, restored.second)
            rv.post { recyclerView?.let { applyHeader(it) } }
        }
        if (pendingScrollTop) {
            pendingScrollTop = false
            doScrollToTop()
        } else if (lastSpec != spec || lastHeaderPx != headerPx) {
            rv.post { recyclerView?.let { applyHeader(it) } }
        }
        lastSpec = spec
        lastHeaderPx = headerPx
    }
}

// ---------------------------------------------------------------------------
// 音乐 / 有声书 / ASMR 书架：原生 RecyclerView 网格（非木质风格）
// ---------------------------------------------------------------------------

internal data class TextCardSpec(
    val colWidth: Int,
    val coverH: Int,
    val titleGap: Int,
    val titleAreaH: Int
) {
    val cellH: Int get() = coverH + titleGap + titleAreaH
}

internal class TextMediaCardView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val dp = { v: Float -> v * density }
    private var spec: TextCardSpec? = null
    private var nameText = ""
    private var coverColor = 0xFFE7E0EC.toInt()
    private var coverTextColor = 0xFF49454F.toInt()
    private var titleColor = 0xFF1D1B20.toInt()
    private var layout: StaticLayout? = null
    private var titleLine: StaticLayout? = null

    private val bgPaint = Paint()
    private val paintInside = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        isSubpixelText = true
    }
    private val paintBelow = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        isSubpixelText = true
        textSize = 14f * resources.displayMetrics.scaledDensity
    }

    fun bind(s: TextCardSpec, name: String, coverBg: Int, coverFg: Int, titleFg: Int) {
        spec = s
        nameText = name
        coverColor = coverBg
        coverTextColor = coverFg
        titleColor = titleFg
        val lp = layoutParams
        if (lp != null && lp.height != s.cellH) {
            lp.height = s.cellH
            requestLayout()
        }
        buildLayouts(s)
        invalidate()
    }

    private fun buildLayouts(s: TextCardSpec) {
        if (s.colWidth <= 0) return
        paintInside.color = coverTextColor
        paintInside.textSize = 22f * resources.displayMetrics.scaledDensity
        val padH = dp(10f).roundToInt()
        val innerW = (s.colWidth - padH * 2).coerceAtLeast(1)
        val fm = paintInside.fontMetrics
        val lineH = (fm.descent - fm.ascent).coerceAtLeast(1f)
        val maxLines = 6.coerceAtMost(((s.coverH - dp(16f)) / lineH).toInt().coerceAtLeast(1))
        layout = StaticLayout.Builder.obtain(nameText, 0, nameText.length, paintInside, innerW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .build()
        paintBelow.color = titleColor
        titleLine = StaticLayout.Builder.obtain(nameText, 0, nameText.length, paintBelow, s.colWidth.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(1)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .build()
    }

    override fun onDraw(canvas: Canvas) {
        val s = spec ?: return
        val w = width.toFloat()
        if (w <= 0f) return
        val coverBottom = s.coverH.toFloat()
        bgPaint.color = coverColor
        canvas.drawRect(0f, 0f, w, coverBottom, bgPaint)
        layout?.let { lay ->
            val y = (s.coverH - lay.height) / 2f
            canvas.save()
            canvas.translate(dp(10f), y)
            lay.draw(canvas)
            canvas.restore()
        }
        titleLine?.let { lay ->
            val top = s.coverH + s.titleGap
            val y = top + (s.titleAreaH - lay.height) / 2f
            canvas.save()
            canvas.translate(0f, y)
            lay.draw(canvas)
            canvas.restore()
        }
    }
}

internal class TextMediaShelfAdapter(private val context: Context) : RecyclerView.Adapter<TextMediaShelfAdapter.VH>() {
    class VH(val view: TextMediaCardView) : RecyclerView.ViewHolder(view)

    var items: List<MediaItem> = emptyList()
    var spec: TextCardSpec? = null
    var coverBg = 0xFFE7E0EC.toInt()
    var coverFg = 0xFF49454F.toInt()
    var titleFg = 0xFF1D1B20.toInt()
    var onOpen: (MediaItem) -> Unit = {}
    var onScrollDown: () -> Unit = {}

    fun submit(newItems: List<MediaItem>) {
        items = newItems
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    fun updateSpec(newSpec: TextCardSpec) {
        if (spec == newSpec) return
        spec = newSpec
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = TextMediaCardView(parent.context)
        v.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            spec?.cellH ?: ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val s = spec ?: return
        val item = items[position]
        holder.view.bind(s, item.name, coverBg, coverFg, titleFg)
        holder.view.setOnClickListener { onOpen(item) }
    }

    override fun onViewRecycled(holder: VH) {
        holder.view.setOnClickListener(null)
    }
}

/** 非木质网格控制器：固定列方格 + 下滑回调（用于自动收起搜索框）。 */
internal class TextMediaShelfController(private val context: Context) {
    val adapter = TextMediaShelfAdapter(context)
    private var recyclerView: RecyclerView? = null
    private var lastItems: List<MediaItem> = emptyList()
    private var lastSpec: TextCardSpec? = null
    private var lastPadding = -1
    private var lastDownTick = 0L
    var onScrollDown: () -> Unit = {}

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            if (dy > 0) {
                val now = System.currentTimeMillis()
                if (now - lastDownTick > 250L) {
                    lastDownTick = now
                    onScrollDown()
                }
            }
        }
    }

    /**
     * 每一格带 16dp 列间距（最后一行最后一列不加），
     * 通过 ItemDecoration 让 GridLayoutManager 自动把间距算进单元格宽度里。
     */
    private val gapDecoration = object : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State
        ) {
            val lm = parent.layoutManager as? GridLayoutManager ?: return
            val pos = parent.getChildAdapterPosition(view)
            if (pos == RecyclerView.NO_POSITION) return
            val gap = (16f * context.resources.displayMetrics.density).roundToInt()
            // 每格左右各分一半间距，保证每一列宽度完全一致（GridLayoutManager 按列均分宽度）。
            outRect.left = gap / 2
            outRect.right = gap / 2
        }
    }

    fun attach(rv: RecyclerView) {
        recyclerView = rv
        rv.layoutManager = GridLayoutManager(context, 4)
        rv.adapter = adapter
        rv.itemAnimator = null
        rv.setHasFixedSize(true)
        rv.addItemDecoration(gapDecoration)
        rv.addOnScrollListener(scrollListener)
    }

    fun detach() {
        recyclerView?.removeOnScrollListener(scrollListener)
        recyclerView?.removeItemDecoration(gapDecoration)
        recyclerView = null
    }

    fun scrollToTop() {
        val rv = recyclerView ?: return
        (rv.layoutManager as? GridLayoutManager)?.scrollToPositionWithOffset(0, 0)
    }

    fun update(
        items: List<MediaItem>,
        spec: TextCardSpec,
        newColumns: Int,
        coverBg: Int,
        coverFg: Int,
        titleFg: Int,
        onOpen: (MediaItem) -> Unit,
        onScrollDown: () -> Unit
    ) {
        adapter.onOpen = onOpen
        adapter.coverBg = coverBg
        adapter.coverFg = coverFg
        adapter.titleFg = titleFg
        this.onScrollDown = onScrollDown
        val rv = recyclerView ?: return
        val lm = rv.layoutManager as? GridLayoutManager
        if (lm != null && lm.spanCount != newColumns) lm.spanCount = newColumns
        val sidePad = (16f * context.resources.displayMetrics.density).roundToInt()
        val bottomPad = (28f * context.resources.displayMetrics.density).roundToInt()
        if (rv.paddingLeft != sidePad || rv.paddingRight != sidePad || rv.paddingBottom != bottomPad) {
            rv.setPadding(sidePad, 0, sidePad, bottomPad)
        }
        if (adapter.spec != spec) adapter.updateSpec(spec)
        if (lastItems != items) {
            lastItems = items
            adapter.submit(items)
        }
        lastSpec = spec
        lastPadding = sidePad
    }
}