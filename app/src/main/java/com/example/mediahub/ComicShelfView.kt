package com.example.mediahub

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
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
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 漫画书架的尺寸规格（像素）。卡片结构：顶部 12dp 空隙 + 封面 + 52dp 木隔板。
 */
internal data class ShelfCellSpec(
    val coverW: Int,
    val coverH: Int,
    val plankH: Int,
    val topGap: Int,
    val colWidth: Int
) {
    val cellH: Int get() = topGap + coverH + plankH
}

/**
 * 书架封面内存缓存 + 后台解码。
 * 参照 Perfect Viewer：解码好的缩略图位图放 LRU 内存缓存，滚动时格子只取位图直接画，
 * 解码交给后台线程并且每个封面只做一次。
 */
internal object ShelfCoverLoader {
    private const val PREFETCH_GATE = 2
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(PREFETCH_GATE)
    private val lock = Any()
    private val callbacks = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
    private val inFlight = HashSet<String>()
    private val pageCounts = ConcurrentHashMap<String, Int>()

    private val cache: LruCache<String, Bitmap> by lazy {
        val maxKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 8L).toInt().coerceIn(16 * 1024, 80 * 1024)
        object : LruCache<String, Bitmap>(maxKb) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }
    }

    private fun displayFile(context: Context, comic: Comic): File? {
        val thumb = thumbFile(context, comic)
        if (thumb.isFile && thumb.length() > 0L) return thumb
        val cover = coverFile(context, comic)
        if (cover.isFile && cover.length() > 0L) return cover
        return null
    }

    private fun cacheKeyOf(context: Context, comic: Comic): String? {
        val f = displayFile(context, comic) ?: return null
        return "${f.absolutePath}:${f.lastModified()}"
    }

    fun peek(context: Context, comic: Comic): Bitmap? {
        val k = cacheKeyOf(context, comic) ?: return null
        return cache.get(k)
    }

    fun pageCount(comic: Comic): Int? = pageCounts[comic.key]

    private suspend fun decodeBlocking(app: Context, comic: Comic): Bitmap? {
        runCatching { ensureCover(app, comic) }
        runCatching { cachedPageCount(app, comic) }?.getOrNull()?.let { pageCounts[comic.key] = it }
        val f = displayFile(app, comic) ?: return null
        val k = "${f.absolutePath}:${f.lastModified()}"
        cache.get(k)?.let { return it }
        val bmp = runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() ?: return null
        cache.put(k, bmp)
        return bmp
    }

    /** 立即（同步）取缓存中的位图；没有就排后台任务，完成后在主线程回调。 */
    fun request(context: Context, comic: Comic, onReady: (Bitmap?) -> Unit) {
        val app = context.applicationContext
        peek(app, comic)?.let {
            // 已有位图：主线程直接回调，但也要保证页数已探测。
            if (pageCounts.containsKey(comic.key)) {
                onReady(it)
                return
            }
        }
        val token = comic.key
        val start = synchronized(lock) {
            val list = callbacks.getOrPut(token) { mutableListOf() }
            list.add(onReady)
            inFlight.add(token)
        }
        if (!start) return
        scope.launch {
            val bmp = gate.withPermit { runCatching { decodeBlocking(app, comic) }.getOrNull() }
            val cbs = synchronized(lock) {
                inFlight.remove(token)
                callbacks.remove(token)
            }
            mainHandler.post { cbs?.forEach { it(bmp) } }
        }
    }

    /** 后台预取一段范围（已缓存的直接跳过）。 */
    fun prefetch(context: Context, comics: List<Comic>) {
        val app = context.applicationContext
        for (comic in comics) {
            if (peek(app, comic) != null && pageCounts.containsKey(comic.key)) continue
            val token = comic.key
            val start = synchronized(lock) { inFlight.add(token) }
            if (!start) continue
            // 只为预取占位，不挂回调；如果已有 request 挂在上面，第二次 add 失败时不能丢掉已有回调。
            scope.launch {
                gate.withPermit { runCatching { decodeBlocking(app, comic) } }
                val cbs = synchronized(lock) {
                    inFlight.remove(token)
                    callbacks.remove(token)
                }
                if (!cbs.isNullOrEmpty()) mainHandler.post { cbs.forEach { it(peek(app, comic)) } }
            }
        }
    }

    /** 丢弃全部位图缓存（封面被替换或退出书架时调用）。 */
    fun invalidate() {
        cache.evictAll()
    }
}

/**
 * 书架单格静态底图缓存：木纹背板 + 封面阴影 + 木隔板（木纹/渐变/边线）只画一次，
 * 同一尺寸的所有格子共用一张不透明底图；每帧每格只需画这张底图 + 封面 + 书名/角标，降低 GPU 与 CPU 绘制耗时。
 */
internal object ShelfBackgroundCache {
    private val lock = Any()
    private val map = HashMap<Pair<ShelfCellSpec, Boolean>, Bitmap>()
    private var wood: Bitmap? = null
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private val dstRectF = RectF()

    fun get(context: Context, s: ShelfCellSpec, shadow: Boolean = true): Bitmap? = synchronized(lock) {
        val key = s to shadow
        map[key]?.let { return it }
        val b = build(context.applicationContext, s, shadow) ?: return null
        if (map.size > 12) map.clear()
        map[key] = b
        b
    }

    private fun loadWood(app: Context): Bitmap? {
        wood?.let { return it }
        val b = runCatching { BitmapFactory.decodeResource(app.resources, R.drawable.shelf_wood_small) }.getOrNull()
        wood = b
        return b
    }

    private fun build(app: Context, s: ShelfCellSpec, withShadow: Boolean): Bitmap? {
        val w = s.colWidth
        val h = s.cellH
        if (w <= 0 || h <= 0) return null
        val d = app.resources.displayMetrics.density
        val dp = { v: Float -> v * d }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val wb = loadWood(app)

        // 1. 整格木纹背板（拉伸铺满）
        if (wb != null) c.drawBitmap(wb, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), bmpPaint)
        else c.drawColor(0xFFB58B63.toInt())

        // 2. 封面阴影
        val left = (w - s.coverW) / 2f
        val top = s.topGap.toFloat()
        val right = left + s.coverW
        val bottom = top + s.coverH
        val pad = dp(10f)
        if (withShadow) {
            val sp = Paint(Paint.ANTI_ALIAS_FLAG)
            sp.color = 0x8C000000.toInt()
            sp.maskFilter = BlurMaskFilter(dp(7f), BlurMaskFilter.Blur.NORMAL)
            val inset = dp(6f)
            c.drawRect(left + inset, top + inset + dp(1f), right - inset, bottom - inset + dp(1f), sp)
        }

        // 3. 木隔板
        val plankTop = top + s.coverH
        val plankBottom = plankTop + s.plankH
        if (wb != null) {
            val bw = wb.width.toFloat()
            val bh = wb.height.toFloat()
            val dw = w.toFloat()
            val dh = plankBottom - plankTop
            val scale = max(dw / bw, dh / bh)
            val sw = (dw / scale).coerceAtMost(bw)
            val sh = (dh / scale).coerceAtMost(bh)
            val sx = (bw - sw) / 2f
            val sy = (bh - sh) / 2f
            srcRect.set(sx.toInt(), sy.toInt(), (sx + sw).toInt().coerceAtLeast(sx.toInt() + 1), (sy + sh).toInt().coerceAtLeast(sy.toInt() + 1))
            dstRectF.set(0f, plankTop, dw, plankBottom)
            c.drawBitmap(wb, srcRect, dstRectF, bmpPaint)
        }
        val scrim = Paint()
        scrim.shader = LinearGradient(
            0f, plankTop, 0f, plankBottom,
            intArrayOf(0x55000000, 0x40200F02, 0x70000000),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, plankTop, w.toFloat(), plankBottom, scrim)
        val edgeTop = Paint().apply { color = 0x55FFFFFF }
        val edgeBottom = Paint().apply { color = 0x88000000.toInt() }
        c.drawRect(0f, plankTop, w.toFloat(), plankTop + dp(1.5f), edgeTop)
        c.drawRect(0f, plankBottom - dp(2f), w.toFloat(), plankBottom, edgeBottom)
        return out
    }
}

/** 书架单格：自绘木纹背板、阴影、封面、角标、木隔板与书名，避免 Compose 每帧重组/重排。 */
internal class ComicShelfCellView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val dp = { v: Float -> v * density }

    private var spec: ShelfCellSpec? = null
    private var mode = MODE_EMPTY
    private var titleText: String = ""
    private var badgeText: String? = null
    private var mainBitmap: Bitmap? = null
    private var memberBitmaps: List<Bitmap?> = emptyList()
    private var memberCount = 0
    private var titleLayout: StaticLayout? = null
    private var titleLayoutWidth = -1
    private var titleLayoutKey: String = ""

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val placeholderPaint = Paint().apply { color = 0xFFE7E0EC.toInt() }
    private val badgeBgPaint = Paint().apply { color = 0xD1313033.toInt() }
    private val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF4EFF4.toInt()
        textSize = 14f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        isSubpixelText = true
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(4f, 0f, 0f, 0x66000000)
        isSubpixelText = true
    }
    private val srcRect = Rect()
    private val dstRectF = RectF()
    private val plankRect = RectF()
    private val coverRect = RectF()

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
    }

    fun bindEmpty(newSpec: ShelfCellSpec) {
        mode = MODE_EMPTY
        titleText = ""
        badgeText = null
        mainBitmap = null
        memberBitmaps = emptyList()
        memberCount = 0
        setSpec(newSpec)
        isClickable = false
        invalidate()
    }

    fun bindSingle(
        comic: Comic,
        cover: Bitmap?,
        count: Int?,
        newSpec: ShelfCellSpec
    ) {
        mode = MODE_SINGLE
        titleText = comic.name
        badgeText = count?.takeIf { it > 0 }?.let { "${it}P" }
        mainBitmap = cover
        memberBitmaps = emptyList()
        memberCount = 0
        setSpec(newSpec)
        isClickable = true
        invalidate()
    }

    fun bindGroup(
        members: List<Comic>,
        covers: List<Bitmap?>,
        totalCount: Int,
        newSpec: ShelfCellSpec
    ) {
        mode = MODE_GROUP
        titleText = members.firstOrNull()?.name ?: ""
        badgeText = "${totalCount}部"
        mainBitmap = null
        memberBitmaps = covers
        memberCount = members.size
        setSpec(newSpec)
        isClickable = true
        invalidate()
    }

    private fun setSpec(newSpec: ShelfCellSpec) {
        if (spec != newSpec) {
            spec = newSpec
            layoutParams = layoutParams?.apply { height = newSpec.cellH; width = RecyclerView.LayoutParams.MATCH_PARENT }
            requestLayout()
        }
    }

    private fun ensureTitleLayout(s: ShelfCellSpec) {
        val maxW = (s.colWidth - dp(16f)).roundToInt().coerceAtLeast(1)
        val key = "$titleText|$maxW"
        if (titleLayout != null && titleLayoutWidth == maxW && titleLayoutKey == key) return
        if (titleText.isBlank()) {
            titleLayout = null
            titleLayoutWidth = maxW
            titleLayoutKey = key
            return
        }
        titleLayout = StaticLayout.Builder.obtain(titleText, 0, titleText.length, titlePaint, maxW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .setIncludePad(false)
            .setLineSpacing(0f, 1f)
            .build()
        titleLayoutWidth = maxW
        titleLayoutKey = key
    }

    private fun drawCenterCrop(
        canvas: Canvas,
        bmp: Bitmap,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        alignEnd: Boolean = false
    ) {
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return
        val dw = r - l
        val dh = b - t
        val scale = max(dw / bw, dh / bh)
        val sw = (dw / scale).coerceAtMost(bw)
        val sh = (dh / scale).coerceAtMost(bh)
        val sx = if (alignEnd) bw - sw else (bw - sw) / 2f
        val sy = (bh - sh) / 2f
        srcRect.set(sx.toInt(), sy.toInt(), (sx + sw).toInt().coerceAtLeast(sx.toInt() + 1), (sy + sh).toInt().coerceAtLeast(sy.toInt() + 1))
        dstRectF.set(l, t, r, b)
        canvas.drawBitmap(bmp, srcRect, dstRectF, bmpPaint)
    }

    override fun onDraw(canvas: Canvas) {
        val s = spec ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. 静态底图：整格木纹背板 + 封面阴影 + 木隔板（每尺寸只画一次，所有格子共用）
        ShelfBackgroundCache.get(context, s, shadow = mode != MODE_EMPTY)?.let { bg ->
            canvas.drawBitmap(bg, 0f, 0f, null)
        }

        val left = (w - s.coverW) / 2f
        val top = s.topGap.toFloat()
        val right = left + s.coverW
        val bottom = top + s.coverH
        coverRect.set(left, top, right, bottom)

        // 2. 封面区（封面 + 角标）
        if (mode == MODE_SINGLE || mode == MODE_GROUP) {
            if (mode == MODE_SINGLE) {
                canvas.drawRect(left, top, right, bottom, placeholderPaint)
                mainBitmap?.let { drawCenterCrop(canvas, it, left, top, right, bottom) }
            } else {
                val peeks = (memberCount - 1).coerceIn(0, 3)
                val peekPx = dp(5f)
                val mainW = s.coverW - peekPx * peeks
                for (index in peeks downTo 1) {
                    val rr = left + mainW + peekPx * index
                    canvas.drawRect(left, top, rr, bottom, placeholderPaint)
                    memberBitmaps.getOrNull(index)?.let {
                        drawCenterCrop(canvas, it, left, top, rr, bottom, alignEnd = true)
                    }
                }
                canvas.drawRect(left, top, left + mainW, bottom, placeholderPaint)
                memberBitmaps.getOrNull(0)?.let { drawCenterCrop(canvas, it, left, top, left + mainW, bottom) }
            }
            badgeText?.let { drawBadge(canvas, it, right, top) }
        }

        // 3. 书名（最多两行，居中）
        if (titleText.isNotEmpty()) {
            val plankTop = top + s.coverH
            ensureTitleLayout(s)
            titleLayout?.let { lay ->
                val x = (w - (s.colWidth - dp(16f))) / 2f + dp(8f)
                canvas.save()
                canvas.translate(x, plankTop + (s.plankH - lay.height) / 2f)
                lay.draw(canvas)
                canvas.restore()
            }
        }
    }

    private fun drawBadge(canvas: Canvas, text: String, boxRight: Float, boxTop: Float) {
        val padH = dp(7f)
        val padV = dp(3f)
        val tw = badgePaint.measureText(text)
        val fm = badgePaint.fontMetrics
        val th = fm.descent - fm.ascent
        val bw = tw + padH * 2
        val bh = th + padV * 2
        val margin = dp(6f)
        val r = boxRight - margin
        val t = boxTop + margin
        canvas.drawRect(r - bw, t, r, t + bh, badgeBgPaint)
        canvas.drawText(text, r - bw + padH, t + padV - fm.ascent, badgePaint)
    }

    companion object {
        const val MODE_EMPTY = 0
        const val MODE_SINGLE = 1
        const val MODE_GROUP = 2
    }
}

/** 漫画书架适配器：只负责把数据绑定到自绘 View 和批量刷新。 */
internal class ComicShelfAdapter(private val context: Context) :
    RecyclerView.Adapter<ComicShelfAdapter.VH>() {

    class VH(val view: ComicShelfCellView) : RecyclerView.ViewHolder(view)

    var groups: List<ComicGroup> = emptyList()
    private var fillers = 0
    var spec: ShelfCellSpec? = null
    var onOpenComic: (Comic) -> Unit = {}
    var onOpenGroup: (ComicGroup) -> Unit = {}
    private val positions = HashMap<String, Int>()
    private val main = Handler(Looper.getMainLooper())

    fun submit(newGroups: List<ComicGroup>, newFillers: Int) {
        groups = newGroups
        fillers = newFillers
        positions.clear()
        newGroups.forEachIndexed { index, group ->
            group.comics.forEach { c -> positions[c.key] = index }
        }
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    fun updateSpec(newSpec: ShelfCellSpec) {
        if (spec == newSpec) return
        spec = newSpec
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    private fun notifyCoverReady(comic: Comic) {
        // 封面回调可能正好落在 RecyclerView 布局/滚动过程中，post 到消息队列再刷新。
        main.post {
            val pos = positions[comic.key] ?: return@post
            if (pos < groups.size) notifyItemChanged(pos)
        }
    }

    override fun getItemCount(): Int = groups.size + fillers

    override fun getItemViewType(position: Int): Int = when {
        position >= groups.size -> ComicShelfCellView.MODE_EMPTY
        groups[position].isCollection -> ComicShelfCellView.MODE_GROUP
        else -> ComicShelfCellView.MODE_SINGLE
    }

    override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
        val v = ComicShelfCellView(parent.context)
        v.layoutParams = RecyclerView.LayoutParams(
            RecyclerView.LayoutParams.MATCH_PARENT,
            spec?.cellH ?: RecyclerView.LayoutParams.WRAP_CONTENT
        )
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val s = spec ?: return
        val view = holder.view
        if (position >= groups.size) {
            view.bindEmpty(s)
            view.setOnClickListener(null)
            return
        }
        val group = groups[position]
        if (group.isCollection) {
            val members = group.comics.take(4)
            val covers = members.map { ShelfCoverLoader.peek(context, it) }
            view.bindGroup(members, covers, group.comics.size, s)
            view.setOnClickListener { onOpenGroup(group) }
            members.forEach { m ->
                if (ShelfCoverLoader.peek(context, m) == null || ShelfCoverLoader.pageCount(m) == null) {
                    ShelfCoverLoader.request(context, m) { notifyCoverReady(m) }
                }
            }
        } else {
            val comic = group.first
            val cover = ShelfCoverLoader.peek(context, comic)
            val count = ShelfCoverLoader.pageCount(comic)
            view.bindSingle(comic, cover, count, s)
            view.setOnClickListener { onOpenComic(comic) }
            if (cover == null || count == null) {
                ShelfCoverLoader.request(context, comic) { notifyCoverReady(comic) }
            }
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.view.setOnClickListener(null)
    }
}

/**
 * 漫画书架控制器：持有 RecyclerView，负责滚动 → 头部折叠联动、惯性结束吸附、
 * 视口附近预取封面，以及筛选/搜索变化后的数据刷新。
 */
internal class ComicShelfController(
    private val context: Context,
    private val headerScroll: ShelfHeaderScrollState
) {
    val adapter = ComicShelfAdapter(context)
    var recyclerView: RecyclerView? = null
    private var columns = 0
    private var lastGroups: List<ComicGroup> = emptyList()
    private var lastFillers = -1
    private var lastSpec: ShelfCellSpec? = null
    private var lastHeaderPx = -1
    private var lastBottomPad = -1
    private var pendingScrollTop = false
    private var snapAnimator: ValueAnimator? = null
    private var lastPrefetchRow = -999
    private var lastHeaderOffset = Float.NaN
    private var savedPortrait = Pair(0, 0)
    private var savedLandscape = Pair(0, 0)

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            if (dy > 0) headerScroll.bumpDownScrollTick()
            applyHeader(rv)
            maybePrefetch(rv)
        }

        override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) snapHeader(rv)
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
        val lm = rv.layoutManager as GridLayoutManager
        // attach 前可能已保存过滚动位置（比如旋转或重建），恢复对应方向的记录
        lm.spanCount = columns
    }

    fun detach() {
        snapAnimator?.cancel()
        recyclerView?.removeOnScrollListener(scrollListener)
        recyclerView = null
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

    private fun maybePrefetch(rv: RecyclerView) {
        val lm = rv.layoutManager as? GridLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        val row = first / lm.spanCount.coerceAtLeast(1)
        if (abs(row - lastPrefetchRow) < 1) return
        lastPrefetchRow = row
        val groups = adapter.groups
        if (groups.isEmpty()) return
        val startIdx = (first - 2).coerceAtLeast(0)
        val endIdx = (first + lm.spanCount * 3 + 2).coerceAtMost(groups.lastIndex)
        val comics = ArrayList<Comic>(endIdx - startIdx + 1)
        for (i in startIdx..endIdx) {
            val g = groups.getOrNull(i) ?: continue
            if (g.isCollection) comics.addAll(g.comics.take(4)) else comics.add(g.first)
        }
        ShelfCoverLoader.prefetch(context, comics)
    }

    fun scrollToTop() {
        pendingScrollTop = true
        doScrollToTop()
    }

    private fun doScrollToTop() {
        val rv = recyclerView ?: return
        snapAnimator?.cancel()
        val lm = rv.layoutManager as? GridLayoutManager
        lm?.scrollToPositionWithOffset(0, 0)
        lastHeaderOffset = 0f
        headerScroll.offsetPx = 0f
        lastPrefetchRow = 0
        rv.post {
            val r = recyclerView ?: return@post
            applyHeader(r)
            maybePrefetch(r)
        }
    }

    /** 由 Compose 每次组合后调用：同步数据、尺寸、列数与回调。 */
    fun update(
        groups: List<ComicGroup>,
        fillers: Int,
        spec: ShelfCellSpec,
        newColumns: Int,
        headerPx: Int,
        bottomPad: Int,
        onOpenComic: (Comic) -> Unit,
        onOpenGroup: (ComicGroup) -> Unit
    ) {
        adapter.onOpenComic = onOpenComic
        adapter.onOpenGroup = onOpenGroup
        val rv = recyclerView ?: return
        val lm = rv.layoutManager as? GridLayoutManager
        val columnChanged = lm != null && lm.spanCount != newColumns
        if (columnChanged && lm != null) {
            // 记录当前方向的位置，切到另一方向时恢复它之前的位置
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
            if (oldPad != headerPx && oldPad >= 0 && lm != null) {
                // 头部高度首次量出来后 paddingTop 变大：把第一排对齐到新的头部下沿，避免被标签挡住。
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
        val dataChanged = lastGroups != groups || lastFillers != fillers
        if (dataChanged) {
            lastGroups = groups
            lastFillers = fillers
            adapter.submit(groups, fillers)
        }
        if (columnChanged && lm != null) {
            lm.spanCount = newColumns
            val restored = if (newColumns == 4) savedPortrait else savedLandscape
            lm.scrollToPositionWithOffset(restored.first, restored.second)
            requestApplyAfterLayout(rv)
        }
        if (pendingScrollTop) {
            pendingScrollTop = false
            doScrollToTop()
        } else if (lastSpec != spec || lastHeaderPx != headerPx || dataChanged) {
            requestApplyAfterLayout(rv)
        }
        lastSpec = spec
        lastHeaderPx = headerPx
        lastBottomPad = bottomPad
    }

    private fun requestApplyAfterLayout(rv: RecyclerView) {
        rv.post {
            val r = recyclerView ?: return@post
            applyHeader(r)
            maybePrefetch(r)
        }
    }
}