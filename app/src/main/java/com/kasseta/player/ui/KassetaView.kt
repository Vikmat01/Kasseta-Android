package com.kasseta.player.ui

import com.kasseta.player.Playlists
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import com.kasseta.player.Album
import com.kasseta.player.App
import com.kasseta.player.Engine
import com.kasseta.player.Library
import com.kasseta.player.Track
import com.kasseta.player.fmtTime
import com.kasseta.player.plural
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The whole UI is one custom-drawn view, like the TrimUI version: black, orange accent,
 * library tabs, album/artist screens, and the cassette / CD "now playing" screen.
 */
@SuppressLint("ViewConstructor")
class KassetaView(ctx: Context, private val host: Host) : View(ctx), Engine.Listener {
    interface Host {
        fun chooseArtwork(key: String)
        fun requestStorage()
        fun finishApp()
        /** shows the system text field for search at the given place (px), or hides it */
        fun searchField(show: Boolean, x: Int, y: Int, w: Int, h: Int)
        fun setSearchText(text: String)
        /** applies App.landscape */
        fun applyOrientation()
        /** asks for "display over other apps" so the lock screen player can start; returns true if already allowed */
        fun ensureOverlayPermission(): Boolean
        fun hasOverlayPermission(): Boolean
    }

    private val g = Gfx(ctx)
    private val cassette = Cassette(g)
    private val cases = Cases(g)
    private val disc = Disc(g, cases)
    private val engine get() = App.engine
    private val lib: Library get() = App.library

    private var insetTop = 0f
    private var bottomSystem = 0f
    private val navHeight get() = if (App.crimson && height > width && height > g.dp(500f)) min(width*.15f, g.dp(56f)) else 0f
    private val insetBottom get() = bottomSystem + navHeight
    private var insetLeft = 0f
    private var insetRight = 0f

    fun setInsets(top: Int, bottom: Int, left: Int, right: Int) {
        insetTop = top.toFloat(); bottomSystem = bottom.toFloat(); insetLeft = left.toFloat(); insetRight = right.toFloat()
        invalidate()
    }

    // ================= screens =================

    private enum class Kind { LIBRARY, ARTIST, ALBUM, PLAYER, QUEUE, SEARCH }

    private class Scr(val kind: Kind, val key: String = "") {
        var scroll = 0f
        var maxScroll = 0f
    }

    private val stack = arrayListOf(Scr(Kind.LIBRARY))
    private val topScr get() = stack.last()

    private var tab = App.prefs.getInt("tab", 1)
    private val tabScroll = FloatArray(3)
    private val tabMax = FloatArray(3)
    private var tabAnim = tab.toFloat()

    // transition between screens
    private var trFrom: Scr? = null
    private var trPush = true
    private var trStart = 0L
    private val trDur = 240L
    private var trProgress = 1f

    private fun push(s: Scr) {
        trFrom = topScr
        trPush = true
        stack.add(s)
        trStart = SystemClock.uptimeMillis()
        trProgress = 0f
        scroller.forceFinished(true)
        if (s.kind == Kind.QUEUE) pendingQueueScroll = true
        invalidate()
    }

    /** handles the system back gesture; false = nothing left to close */
    fun back(): Boolean {
        if (aodStart >= 0) { closeAod(); return true }
        if (picker != null && sheet == null) { picker = null; invalidate(); return true }
        if (sheet != null) { closeSheet(); return true }
        if (portraitCrimson && topScr.kind==Kind.PLAYER && showLyrics) { showLyrics=false; invalidate(); return true }
        if (stack.size > 1) {
            trFrom = stack.removeAt(stack.size - 1)
            trPush = false
            trStart = SystemClock.uptimeMillis()
            trProgress = 0f
            scroller.forceFinished(true)
            invalidate()
            return true
        }
        if (portraitCrimson && !homeVisible) { returnHome(); return true }
        return false
    }

    fun openPlayer() {
        if (topScr.kind != Kind.PLAYER && engine.currentTrack() != null) push(Scr(Kind.PLAYER))
    }

    // ================= sheets (menu / context) & toast =================

    private class SheetItem(val label: String, val value: (() -> String)? = null, val action: () -> Unit) {
        var mosaic: List<String>? = null
        var reorder: ((Int) -> Unit)? = null
    }
    private class Sheet(val title: String, val sub: String, val items: List<SheetItem>, val closeOnTap: Boolean) {
        var scroll = 0f
        var maxScroll = 0f
        var cards = emptyList<SheetItem>()
    }

    private var sheet: Sheet? = null
    private var sheetAnim = 0f
    private var sheetClosing = false

    private fun openSheet(s: Sheet) {
        sheet = s; sheetClosing = false; sheetAnim = 0f; invalidate()
    }

    /** a newer version is on GitHub: offer to download and install it */
    fun offerUpdate(rel: com.kasseta.player.Updater.Release) {
        val note = rel.notes.lineSequence().map { it.trim().trimStart('-', '*', '•', '#', ' ') }.firstOrNull { it.isNotEmpty() } ?: ""
        val items = ArrayList<SheetItem>()
        items.add(SheetItem("Скачать и установить") {
            closeSheet()
            toast("Загружаю обновление…")
            com.kasseta.player.Updater.download(context, rel, { p -> toast("Загружаю обновление… $p%") }) { f ->
                when {
                    f == null -> toast("Не удалось скачать обновление")
                    !com.kasseta.player.Updater.install(context, f) -> toast("Не удалось открыть установщик")
                    else -> toast("Подтвердите установку")
                }
            }
        })
        items.add(SheetItem("Что нового") {
            try {
                context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(rel.page)))
            } catch (_: Exception) {
                toast("Не удалось открыть браузер")
            }
        })
        items.add(SheetItem("Позже") { closeSheet() })
        items.add(SheetItem("Пропустить эту версию") { com.kasseta.player.Updater.skip(rel.version); closeSheet() })
        val cur = com.kasseta.player.Updater.currentVersion(context)
        openSheet(Sheet("Доступна версия ${rel.version}", if (note.isNotEmpty()) note else "Сейчас установлена $cur", items, closeOnTap = false))
    }

    private fun closeSheet() {
        if (sheet != null) { sheetClosing = true; invalidate() }
    }

    private var toastText = ""
    private var toastUntil = 0L

    fun toast(s: String) {
        toastText = s
        toastUntil = SystemClock.uptimeMillis() + 2600
        invalidate()
    }

    // ================= animation state =================

    private var t = 0f
    private var lastFrame = 0L
    private var reelL = 0f
    private var reelR = 0f
    private var discAngle = 0f
    private var discSpeed = 0f
    private var discOut = 0f
    private var discTrackId: String? = null
    private var discTrackChangedAt = -10f
    private val staticCover get() = App.crimson || App.coverView
    private fun nextVisual() {
        when {
            App.coverView -> { App.coverView = false; App.cdView = false }
            App.cdView -> App.coverView = true
            else -> App.cdView = true
        }
        invalidate()
    }

    private var viewAnim = if (App.cdView) 1f else 0f
    private var seekDrag = -1f
    /** press-and-hold on next / previous: 1 forward, -1 rewind, 0 off */
    private var scanDir = 0
    private var scanPos = 0f
    private var scanTime = 0f
    private var scanWasPlaying = false
    private var scanFast = false
    private var pendingQueueScroll = false

    // ================= input =================

    private class Hit(
        val l: Float, val t: Float, val r: Float, val b: Float, val key: String,
        val tap: (() -> Unit)?, val long: (() -> Unit)? = null, val drag: ((Float, Float, Int) -> Unit)? = null,
        /** called when the finger lifts after a long press (press-and-hold actions) */
        val holdEnd: (() -> Unit)? = null,
    ) {
        fun contains(x: Float, y: Float) = x >= l && x < r && y >= t && y < b
    }

    private var hits = ArrayList<Hit>()
    private var building = ArrayList<Hit>()
    private var collect = true
    private var pressedKey: String? = null

    private fun hit(l: Float, t: Float, r: Float, b: Float, key: String, long: (() -> Unit)? = null, holdEnd: (() -> Unit)? = null, tap: (() -> Unit)?) {
        if (collect) building.add(Hit(l, t, r, b, key, tap, long, null, holdEnd))
    }

    private fun dragHit(l: Float, t: Float, r: Float, b: Float, key: String, drag: (Float, Float, Int) -> Unit) {
        if (collect) building.add(Hit(l, t, r, b, key, null, null, drag))
    }

    private val scroller = OverScroller(ctx)
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
    private val minFling = ViewConfiguration.get(ctx).scaledMinimumFlingVelocity.toFloat()
    private val maxFling = ViewConfiguration.get(ctx).scaledMaximumFlingVelocity.toFloat()
    private var vt: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var mode = 0 // 0 idle/pending, 1 vertical scroll, 2 horizontal swipe, 3 drag, 4 consumed (long press)
    private var downHit: Hit? = null
    private var downInContent = false
    private val longRunnable = Runnable {
        val h = downHit
        if (mode == 0 && h?.long != null) {
            mode = 4
            pressedKey = if (h.holdEnd != null) h.key else null
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            h.long.invoke()
            invalidate()
        }
    }

    private fun scrollTarget(): Pair<() -> Float, (Float) -> Unit>? {
        sheet?.let { s -> return Pair({ s.scroll }, { v: Float -> s.scroll = v.coerceIn(0f, s.maxScroll) }) }
        val s = topScr
        return when (s.kind) {
            Kind.PLAYER -> null
            Kind.LIBRARY -> Pair({ tabScroll[tab] }, { v: Float -> tabScroll[tab] = v.coerceIn(0f, tabMax[tab]) })
            else -> Pair({ s.scroll }, { v: Float -> s.scroll = v.coerceIn(0f, s.maxScroll) })
        }
    }

    private fun scrollMax(): Float = sheet?.maxScroll ?: when (topScr.kind) {
        Kind.LIBRARY -> tabMax[tab]
        Kind.PLAYER -> 0f
        else -> topScr.maxScroll
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (aodStart >= 0) { aodTouch(e); return true }
        if (trProgress < 1f || box != null) return true
        val x = e.x; val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                vt?.recycle(); vt = VelocityTracker.obtain(); vt?.addMovement(e)
                downX = x; downY = y; lastY = y
                scroller.forceFinished(true)
                mode = 0
                downHit = hits.lastOrNull { it.contains(x, y) }
                downInContent = y > insetTop + g.dp(56f)
                val h = downHit
                if (h?.drag != null) { mode = 3; h.drag.invoke(x, y, 0) }
                else pressedKey = h?.key
                if (h?.long != null) postDelayed(longRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                vt?.addMovement(e)
                when (mode) {
                    3 -> downHit?.drag?.invoke(x, y, 1)
                    0 -> {
                        val dx = x - downX; val dy = y - downY
                        if (abs(dx) > slop || abs(dy) > slop) {
                            removeCallbacks(longRunnable)
                            pressedKey = null
                            mode = if (abs(dy) >= abs(dx)) 1 else 2
                            lastY = y
                        }
                    }
                    1 -> {
                        scrollTarget()?.let { (get, set) -> set(get() - (y - lastY)) }
                        lastY = y
                    }
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longRunnable)
                vt?.addMovement(e)
                vt?.computeCurrentVelocity(1000, maxFling)
                val vx = vt?.xVelocity ?: 0f
                val vy = vt?.yVelocity ?: 0f
                val cancel = e.actionMasked == MotionEvent.ACTION_CANCEL
                when (mode) {
                    3 -> downHit?.drag?.invoke(x, y, if (cancel) 3 else 2)
                    0 -> if (!cancel) downHit?.tap?.invoke()
                    1 -> if (abs(vy) > minFling) scrollTarget()?.let { (get, _) ->
                        scroller.fling(0, get().toInt(), 0, (-vy).toInt(), 0, 0, 0, scrollMax().toInt())
                    }
                    2 -> if (!cancel) horizontalSwipe(x - downX, vx)
                    4 -> downHit?.holdEnd?.invoke()
                }
                pressedKey = null
                mode = 0
                vt?.recycle(); vt = null
                invalidate()
            }
        }
        return true
    }

    private fun horizontalSwipe(dx: Float, vx: Float) {
        val far = abs(dx) > width * 0.22f || (abs(vx) > 1200 && abs(dx) > slop * 2)
        if (!far || sheet != null) return
        when (topScr.kind) {
            Kind.LIBRARY -> if (downInContent) {
                val nt = (tab + if (dx < 0) 1 else -1).coerceIn(0, 2)
                if (nt != tab) setTab(nt)
            }
            Kind.PLAYER -> if (dx < 0) engine.next() else engine.prev()
            else -> if (dx > 0 && downX < width * 0.3f) back()
        }
    }

    private fun setTab(i: Int) {
        homeVisible = false
        tab = i
        App.prefs.edit().putInt("tab", i).apply()
        scroller.forceFinished(true)
        invalidate()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollTarget()?.let { (_, set) -> set(scroller.currY.toFloat()) }
            postInvalidateOnAnimation()
        }
    }

    // ================= lifecycle =================

    private val libListener: () -> Unit = { onLibraryChanged() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        engine.addListener(this)
        App.addLibraryListener(libListener)
        com.kasseta.player.Covers.onLoaded = { invalidate() }
    }

    override fun onDetachedFromWindow() {
        engine.removeListener(this)
        App.removeLibraryListener(libListener)
        super.onDetachedFromWindow()
    }

    override fun onEngineChanged() { invalidate() }

    private fun onLibraryChanged() {
        cfOrder.clear()
        cfState.clear()
        if (query.isNotBlank()) runSearch()
        // screens refer to albums/artists by key, drop the ones that disappeared
        while (stack.size > 1) {
            val s = topScr
            val gone = when (s.kind) {
                Kind.ALBUM -> lib.albumIndex(s.key) < 0
                Kind.ARTIST -> lib.artistIndex(s.key) < 0
                else -> false
            }
            if (gone) stack.removeAt(stack.size - 1) else break
        }
        invalidate()
    }

    // ================= drawing =================

    private val headerH get() = g.dp(56f)
    private val miniH get() = if (portraitCrimson) width*.225f else g.dp(64f)
    private fun hasMini() = engine.currentTrack() != null

    override fun onDraw(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0f else min(0.1f, (now - lastFrame) / 1000f)
        lastFrame = now
        t += dt
        var animating = tick(dt)

        c.drawColor(C.BG)
        building = ArrayList()
        val from = trFrom
        if (trProgress < 1f && from != null) {
            trProgress = min(1f, (now - trStart).toFloat() / trDur)
            val e = ease(trProgress)
            collect = false
            val w = width.toFloat()
            val under = if (trPush) from else topScr
            val over = if (trPush) topScr else from
            val k = if (trPush) e else 1f - e
            val vertical = over.kind == Kind.PLAYER
            // screen below: slight parallax + dim
            c.save()
            if (!vertical) c.translate(-w * 0.25f * k, 0f)
            drawScreen(c, under)
            c.restore()
            g.fill.color = C.argb((140 * k).toInt(), 0x000000)
            c.drawRect(0f, 0f, w, height.toFloat(), g.fill)
            c.save()
            if (vertical) c.translate(0f, height * (1f - k)) else c.translate(w * (1f - k), 0f)
            g.fill.color = C.BG
            c.drawRect(0f, 0f, w, height.toFloat(), g.fill)
            drawScreen(c, over)
            c.restore()
            if (trProgress >= 1f) trFrom = null
            animating = true
            collect = true
        } else {
            collect = true
            drawScreen(c, topScr)
        }
        if (navHeight > 0f) crimsonNav(c)
        animating = drawBox(c, now) || animating
        animating = drawAod(c, now) || animating
        animating = drawPicker(c, now) || animating
        animating = drawToast(c, now) || animating
        animating = drawSheet(c, dt) || animating
        hits = building
        updateSearchField()

        if (animating) postInvalidateOnAnimation()
        else if (engine.isPlaying) postInvalidateDelayed(if (topScr.kind == Kind.PLAYER && !staticCover) 16 else 150)
        else if (App.scanning) postInvalidateDelayed(80)
    }

    private fun ease(x: Float): Float = 1f - (1f - x) * (1f - x) * (1f - x)

    // ---------- fast-forward / rewind ----------

    private fun scanStart(dir: Int) {
        if (engine.currentTrack() == null || engine.durationMs() <= 0) return
        scanDir = dir
        scanPos = engine.positionMs().toFloat()
        scanTime = 0f
        scanFast = false
        scanWasPlaying = engine.isPlaying
        if (scanWasPlaying) engine.pause()
        if (!staticCover && !App.cdView) Sfx.windStart(dir)
        invalidate()
    }

    private fun scanEnd() {
        if (scanDir == 0) return
        scanDir = 0
        Sfx.windStop(!staticCover && !App.cdView)
        engine.seekTo(scanPos.toLong())
        if (scanWasPlaying) engine.resume()
        invalidate()
    }

    /** playback speed of the scan: 12x, then 30x after a second and a half */
    private fun scanSpeed() = if (scanFast) 30f else 12f

    /** advances animations; returns true while something needs 60 fps */
    private fun tick(dt: Float): Boolean {
        var anim = false
        val playing = engine.isPlaying
        if (scanDir != 0) {
            val d = engine.durationMs().toFloat()
            scanTime += dt
            if (!scanFast && scanTime > 1.5f) { scanFast = true; if (!staticCover && !App.cdView) Sfx.windFaster() }
            scanPos = (scanPos + scanDir * scanSpeed() * dt * 1000f).coerceIn(0f, max(0f, d - 1000f))
            anim = true
        }
        val p = progress()
        val (rl, rr) = cassette.packs(p)
        if (scanDir != 0) {
            // tape winds fast; the reels turn the other way on rewind
            val k = -scanDir * min(scanSpeed(), 18f)
            reelL += k * 47.6f / rl * dt * 1.6f
            reelR += k * 47.6f / rr * dt * 1.6f
        } else if (playing) {
            reelL -= 47.6f / rl * dt * 1.6f
            reelR -= 47.6f / rr * dt * 1.6f
        }
        val target = if (scanDir != 0) 4.4f * scanDir * 3f else if (playing) 4.4f else 0f
        discSpeed += (target - discSpeed) * min(1f, dt * 3f)
        if (abs(discSpeed - target) < 0.005f) discSpeed = target
        discAngle = (discAngle + discSpeed * dt) % (2 * PI.toFloat())
        if (discAngle < 0f) discAngle += 2 * PI.toFloat()
        // the disc slides back into the case on a track change and comes out again
        val curId = engine.currentTrack()?.id
        if (curId != discTrackId) {
            if (discTrackId != null && discOut > 0.3f) discTrackChangedAt = t
            discTrackId = curId
        }
        val outTarget = if ((playing || scanDir != 0) && t - discTrackChangedAt > 0.45f) 1f else 0f
        val o = discOut + (outTarget - discOut) * min(1f, dt * 4.5f)
        if (abs(o - discOut) > 0.0005f) anim = topScr.kind == Kind.PLAYER
        discOut = o
        val vTarget = if (App.cdView) 1f else 0f
        if (viewAnim != vTarget) {
            viewAnim += (vTarget - viewAnim) * min(1f, dt * 8f)
            if (abs(viewAnim - vTarget) < 0.01f) viewAnim = vTarget
            anim = true
        }
        if (abs(tabAnim - tab) > 0.001f) {
            tabAnim += (tab - tabAnim) * min(1f, dt * 14f)
            if (abs(tabAnim - tab) < 0.01f) tabAnim = tab.toFloat()
            anim = true
        }
        if (topScr.kind == Kind.PLAYER && (!staticCover || App.vizMode != Viz.OFF) && (playing || abs(discSpeed) > 0.01f)) anim = true
        // cover flow easing
        for ((_, st) in cfState) {
            if (cfDragKey != null) continue
            if (abs(st[1] - st[0]) > 0.001f) {
                st[0] += (st[1] - st[0]) * min(1f, dt * 9f)
                if (abs(st[1] - st[0]) < 0.002f) st[0] = st[1]
                anim = true
            }
        }
        return anim
    }

    private fun progress(): Float {
        val d = engine.durationMs()
        if (d <= 0) return 0f
        val pos = if (scanDir != 0) scanPos else if (seekDrag >= 0) seekDrag * d else engine.positionMs().toFloat()
        return (pos / d).coerceIn(0f, 1f)
    }

    private var backdropSource: android.graphics.Bitmap? = null
    private var backdrop: android.graphics.Bitmap? = null
    private val backdropPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply { alpha = 115 }

    private fun drawScreen(c: Canvas, s: Scr) {
        if (App.crimson) {
            val ai = currentAlbumIdx()
            val src = if (s.kind == Kind.PLAYER && ai in lib.albums.indices)
                com.kasseta.player.Covers.get(lib, ai, 128) else null
            if (src != null && App.prefs.getBoolean("dynamicCover", true)) {
                if (src !== backdropSource) {
                    backdropSource = src
                    backdrop = android.graphics.Bitmap.createScaledBitmap(src, 5, 6, true)
                }
                backdrop?.let { c.drawBitmap(it, null, android.graphics.Rect(0, 0, width, height), backdropPaint) }
                g.vgrad(c, 0f, 0f, width.toFloat(), height * 0.84f, 0f, C.argb(55,0x720829), C.BG)
            } else {
                g.vgrad(c, 0f, 0f, width.toFloat(), height * 0.88f, 0f, C.hex(0x400917), C.BG)
            }
        }
        when (s.kind) {
            Kind.LIBRARY -> drawLibrary(c)
            Kind.ARTIST -> drawArtist(c, s)
            Kind.ALBUM -> drawAlbum(c, s)
            Kind.PLAYER -> drawPlayer(c)
            Kind.QUEUE -> drawQueue(c, s)
            Kind.SEARCH -> drawSearch(c, s)
        }
    }

    private fun contentTop() = insetTop + headerH
    private fun contentBottom() = height - insetBottom - if (hasMini()) miniH else 0f
    private val padL get() = insetLeft + g.dp(16f)
    private val padR get() = width - insetRight - g.dp(16f)

    // ---------- common pieces ----------

    private fun selectionBg(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        g.rrect(c, x, y, w, h, g.dp(12f), C.SEL)
        g.rrect(c, x, y + h * 0.22f, g.dp(3f), h * 0.56f, g.dp(1.5f), C.ACCENT)
    }

    private fun cover(c: Canvas, albumIdx: Int, x: Float, y: Float, size: Float, r: Float) {
        val l = lib
        if (albumIdx < 0 || albumIdx >= l.albums.size) { g.placeholder(c, "?", x, y, size, r); return }
        val b = com.kasseta.player.Covers.get(l, albumIdx, size.toInt())
        if (b != null) g.bitmapRounded(c, b, x, y, size, r)
        else if (com.kasseta.player.Covers.isMissing(l.albums[albumIdx])) g.placeholder(c, l.albums[albumIdx].name, x, y, size, r)
        else g.rrect(c, x, y, size, size, r, C.SURF2)
    }

    private fun scrollbar(c: Canvas, scroll: Float, max: Float, top: Float, bottom: Float) {
        if (max <= 0) return
        val vh = bottom - top
        val total = vh + max
        val th = max(g.dp(36f), vh * vh / total)
        val y = top + (vh - th) * (scroll / max)
        val x = width - insetRight - g.dp(5f)
        g.rrect(c, x, y, g.dp(3f), th, g.dp(1.5f), C.argb(90, 0xFFFFFF))
        // fast scroll: drag along the right edge
        if (max > vh * 3) {
            dragHit(width - insetRight - g.dp(28f), top, width.toFloat(), bottom, "fastscroll") { _, yy, phase ->
                if (phase <= 1) {
                    val f = ((yy - top - th / 2) / (vh - th)).coerceIn(0f, 1f)
                    scrollTarget()?.let { (_, set) -> set(f * max) }
                    invalidate()
                }
            }
        }
    }

    private fun backHeader(c: Canvas, title: String, sub: String?, titleAlpha: Int = 255) {
        val y0 = insetTop
        g.fill.color = C.BG
        c.drawRect(0f, 0f, width.toFloat(), y0 + headerH, g.fill)
        val cy = y0 + headerH / 2
        val pressed = pressedKey == "back"
        if (pressed) g.circle(c, insetLeft + g.dp(28f), cy, g.dp(20f), C.SEL)
        g.iconBack(c, insetLeft + g.dp(28f), cy, g.dp(22f), C.TEXT2)
        hit(0f, y0, insetLeft + g.dp(56f), y0 + headerH, "back") { back() }
        val tp = g.text(g.fonts.bold, 19f, C.withAlpha(C.TEXT, titleAlpha))
        val x = insetLeft + g.dp(56f)
        val right = padR - g.dp(36f)
        if (sub != null) {
            g.drawText(c, title, x, cy - g.lineH(tp) / 2 - g.dp(8f), tp, right - x)
            g.drawText(c, sub, x, cy + g.dp(5f), g.text(g.fonts.reg, 12.5f, C.withAlpha(C.TEXT2, titleAlpha)), right - x)
        } else {
            g.drawText(c, title, x, cy - g.lineH(tp) / 2, tp, right - x)
        }
        menuButton(c, cy)
    }

    private fun menuButton(c: Canvas, cy: Float) {
        val cx = width - insetRight - g.dp(28f)
        if (pressedKey == "menu") g.circle(c, cx, cy, g.dp(20f), C.SEL)
        g.iconMenu(c, cx, cy, g.dp(20f), C.TEXT2)
        hit(cx - g.dp(26f), cy - g.dp(26f), cx + g.dp(26f), cy + g.dp(26f), "menu") { openMenu() }
    }

    // ---------- library ----------

    private val tabNames = arrayOf("Исполнители", "Альбомы", "Треки")

    private var homeVisible = true
    private val portraitCrimson get() = App.crimson && height - insetTop - insetBottom > width * 1.33f

    private fun gridMark(c: Canvas, x: Float, y: Float, r: Float) {
        for (i in intArrayOf(-1, 1)) for (j in intArrayOf(-1, 1))
            g.rrectStroke(c, x+i*r*.58f-r*.4f, y+j*r*.58f-r*.4f, r*.8f, r*.8f, r*.1f, max(1f,r*.15f), C.TEXT)
    }

    private fun crimsonHome(c: Canvas) {
        val albums = lib.albumsSorted
        val n = albums.size
        val w = width.toFloat()
        val mid = w/2
        val top = insetTop
        val bottom = height - insetBottom - miniH
        val h = bottom - top
        val u = min(w, h / 1.48f)
        g.vgrad(c, 0f, 0f, w, bottom, 0f, C.BG, C.hex(0x28282A))
        val hy = top + u*.066f
        for (i in -1..1) g.line(c, w*.043f, hy+i*u*.017f, w*.092f, hy+i*u*.017f, u*.004f, C.TEXT)
        hit(0f, top, w*.19f, top+u*.14f, "nav") { navigation() }
        g.drawTextCenter(c, "K", mid, hy-u*.04f, g.text(g.fonts.bold, 21f, C.ACCENT))
        hit(mid-u*.08f, top, mid+u*.08f, top+u*.14f, "settings") { openMenu() }
        gridMark(c, w*.93f, hy, u*.026f)
        hit(w*.81f, top, w, top+u*.14f, "albums") { libraryTab(1) }

        val current = currentAlbumIdx()
        val st = cfState.getOrPut("home") {
            val first = albums.indexOf(current).coerceAtLeast(0).toFloat()
            floatArrayOf(first, first)
        }
        val pos = st[0]
        val center = kotlin.math.round(pos).toInt()
        fun wrap(i: Int) = ((i % n) + n) % n
        val index = wrap(center)
        val al = lib.albums[albums[index]]
        g.drawTextCenter(c, al.name, mid, top+h*.15f, g.text(g.fonts.bold, 20f, C.TEXT), w*.88f)
        g.drawTextCenter(c, al.artist, mid, top+h*.203f, g.text(g.fonts.reg, 14f, C.TEXT2), w*.86f)
        val spacing = w*.7f
        val cy = top+h*.55f
        val size = min(w*.62f,h*.41f)
        for (k in -2..2) {
            if (n == 1 && k != 0) continue
            val d = center+k-pos
            val cw = size*(1f-.08f*min(1f,abs(d)))
            val x = mid + d*spacing - cw/2
            if (x >= w || x+cw <= 0f) continue
            val y = cy-cw*Cases.JEWEL_RATIO/2
            val ai = albums[wrap(center+k)]
            cases.jewel(c,x,y,cw,com.kasseta.player.Covers.get(lib,ai,size.toInt()),lib.albums[ai].name)
            g.rrect(c,x,y,cw,cw*Cases.JEWEL_RATIO,0f,C.argb((125*min(1f,abs(d))).toInt(),0))
            if (ai == current && k == 0) {
                val tag = g.text(g.fonts.semi, 10f, C.TEXT)
                val label = "Сейчас играет"
                val tw = tag.measureText(label)+u*.035f
                val th = g.lineH(tag)+u*.012f
                g.rrect(c,x+cw-tw,y-th,tw,th,0f,C.hex(0xBD092A))
                g.drawText(c,label,x+cw-tw+u*.017f,y-th+u*.006f,tag)
            }
        }
        dragHit(0f,top+h*.27f,w,top+h*.77f,"cf:home") { x,_,phase ->
            when (phase) {
                0 -> { cfDragKey="home"; cfDragX0=x; cfDragPos0=st[0] }
                1 -> if (n>1) st[0]=cfDragPos0-(x-cfDragX0)/spacing
                else -> {
                    cfDragKey=null
                    val dx=x-cfDragX0
                    val base=kotlin.math.round(cfDragPos0)
                    st[1]=when {
                        n==1 || phase!=2 -> base
                        abs(dx)<slop && abs(x-mid)>size/2 -> base + (if (x>mid) 1f else -1f)
                        abs(dx)>w*.10f -> base + (if(dx<0) 1f else -1f)
                        else -> kotlin.math.round(st[0])
                    }
                    if (phase==2 && abs(dx)<slop && (n==1 || abs(x-mid)<=size/2))
                        push(Scr(Kind.ALBUM, al.key))
                }
            }
            invalidate()
        }
        val sy = top+h*.865f
        g.circle(c,mid,top+h*.793f,u*.014f,C.argb(50,0xE50939))
        g.circle(c,mid,top+h*.793f,u*.006f,C.ACCENT)
        g.line(c,w*.1f,sy,w*.9f,sy,u*.009f,C.hex(0x111112))
        g.rrect(c,w*(.1f+.7f*index/max(1,n-1)),sy-u*.006f,w*.1f,u*.012f,u*.006f,C.hex(0x777779))
        g.drawTextCenter(c,"${index+1} / $n",mid,sy+u*.026f,g.text(g.fonts.reg,14f,C.TEXT2))
        dragHit(w*.06f,sy-u*.055f,w*.94f,sy+u*.06f,"cf:slider") { x,_,_ ->
            val i=kotlin.math.round(((x/w-.15f)/.7f).coerceIn(0f,1f)*(n-1))
            st[0]=i; st[1]=i; invalidate()
        }
        if (hasMini()) drawMini(c) else {
            g.drawTextCenter(c,"Слушать альбом",mid,bottom+miniH*.36f,g.text(g.fonts.semi,15f,C.TEXT))
            hit(0f,bottom,w,bottom+miniH,"startAlbum") { playList(albumTracks(al),0); openPlayer() }
        }
    }

    private fun crimsonPlayer(c: Canvas, tr: Track) {
        val w = width.toFloat()
        val top = insetTop
        val h = height - insetBottom - top
        val mid = w/2
        val side = min(.74f*w,.425f*h)
        val x = mid-side/2
        val y = top+h*.115f
        val hy = top+h*.039f
        g.iconDown(c,w*.07f,hy,w*.055f,C.TEXT)
        g.iconQueue(c,w*.93f,hy,w*.055f,C.TEXT)
        hit(0f,top,w*.18f,top+h*.09f,"back") { back() }
        hit(w*.82f,top,w,top+h*.09f,"queue") { push(Scr(Kind.QUEUE)) }
        val ai = App.albumOf(tr)
        cover(c,ai,x,y,side,0f)
        hit(x,y,x+side,y+side,"art",long={ openMenu() }) {
            val lyr = com.kasseta.player.Lyrics
            if (lyr.get(tr)!=null) { showLyrics=true; lyrScroll=-1f }
            else if (!lyr.loaded(tr)) lyr.load(tr) {
                if (engine.currentTrack()?.id==tr.id && topScr.kind==Kind.PLAYER) {
                    if (lyr.get(tr)!=null) showLyrics=true else trackMenu(tr)
                    invalidate()
                }
            } else trackMenu(tr)
        }
        val my=top+h*.598f
        val fav=Playlists.isFavorite(tr.id)
        val heart=g.text(g.fonts.reg,22f,if(fav) C.ACCENT else C.TEXT)
        g.drawTextCenter(c,if(fav) "♥" else "♡",x,my-g.lineH(heart)/2,heart)
        hit(0f,my-w*.065f,w*.22f,my+w*.065f,"favorite") { Playlists.toggle(Playlists.favorites,tr.id); invalidate() }
        g.iconMenu(c,w-x,my,w*.052f,C.TEXT)
        hit(w*.78f,my-w*.065f,w,my+w*.065f,"details") { trackMenu(tr) }
        val info = g.text(g.fonts.reg,11.5f,C.TEXT2)
        g.drawTextCenter(c,tr.qualityLine,mid,my-g.lineH(info)/2,info,w*.55f)
        g.drawTextCenter(c,tr.title,mid,top+h*.664f,g.text(g.fonts.bold,19f,C.TEXT),w*.91f)
        g.drawTextCenter(c,tr.artist,mid,top+h*.714f,g.text(g.fonts.reg,14f,C.TEXT2),w*.88f)
        if (ai in lib.albums.indices) hit(0f,top+h*.65f,w,top+h*.76f,"album") { push(Scr(Kind.ALBUM,lib.albums[ai].key)) }
        val by=top+h*.803f
        val p=progress()
        val end=x+side*p
        g.line(c,x,by,x+side,by,w*.005f,C.hex(0x484446))
        g.line(c,x,by,end,by,w*.005f,C.ACCENT)
        g.circle(c,end,by,w*(if (seekDrag>=0) .02f else .012f),C.ACCENT)
        g.drawText(c,fmtTime((tr.durMs*p).toLong()),x,by+w*.02f,info)
        g.drawTextRight(c,fmtTime(tr.durMs),w-x,by+w*.02f,info)
        dragHit(x-w*.04f,by-w*.052f,w-x+w*.04f,by+w*.052f,"seek") { xx,_,phase ->
            val f=((xx-x)/side).coerceIn(0f,1f)
            if(phase==2) engine.seekTo((tr.durMs*f).toLong())
            seekDrag=if(phase<2) f else -1f
            invalidate()
        }
        playerControls(c,mid,w*.87f,top+h*.92f)
    }

    private fun drawLibrary(c: Canvas) {
        if (portraitCrimson && homeVisible && App.hasStoragePermission() && lib.albums.isNotEmpty()) {
            crimsonHome(c)
            return
        }
        val vTop = contentTop(); val vBot = contentBottom()
        val l = lib
        when {
            !App.hasStoragePermission() -> drawPermission(c, vTop, vBot)
            l.tracks.isEmpty() && (!App.loaded || App.scanning || !App.everScanned) -> drawScanning(c, vTop, vBot)
            l.tracks.isEmpty() -> drawEmpty(c, vTop, vBot)
            else -> {
                c.save()
                c.clipRect(0f, vTop, width.toFloat(), vBot)
                val h = when (tab) {
                    0 -> drawArtistList(c, vTop, vBot)
                    1 -> drawAlbumsTab(c, l.albumsSorted, "lib", tabScroll[1], vTop, vBot, true)
                    else -> drawTrackList(c, vTop, vBot)
                }
                c.restore()
                tabMax[tab] = max(0f, h - (vBot - vTop))
                tabScroll[tab] = tabScroll[tab].coerceIn(0f, tabMax[tab])
                scrollbar(c, tabScroll[tab], tabMax[tab], vTop, vBot)
            }
        }
        drawTabs(c)
        drawMini(c)
    }

    private fun drawTabs(c: Canvas) {
        val y0 = insetTop
        g.fill.color = C.BG
        c.drawRect(0f, 0f, width.toFloat(), y0 + headerH, g.fill)
        if (App.crimson) {
            val cy = y0 + headerH / 2
            val x = padL + g.dp(9f)
            for (i in -1..1) g.line(c, x-g.dp(9f), cy+i*g.dp(6f), x+g.dp(9f), cy+i*g.dp(6f), g.dp(1.5f), C.TEXT)
            hit(insetLeft, y0, x+g.dp(25f), y0+headerH, "libraryMenu") { navigation() }
            g.drawTextCenter(c, tabNames[tab], width/2f, cy-g.dp(12f), g.text(g.fonts.bold,18f,C.TEXT), width-g.dp(198f))
            val sx = width - insetRight - g.dp(72f)
            g.iconSearch(c, sx, cy, g.dp(20f), C.TEXT)
            hit(sx-g.dp(22f), y0, sx+g.dp(22f), y0+headerH, "search") { openSearch() }
            menuButton(c, cy)
            return
        }
        // tabs shrink a little on narrow screens to leave room for the search and menu buttons
        val room = width - insetRight - g.dp(100f) - padL
        var fs = 18f
        var tp = g.text(g.fonts.semi, fs, C.TEXT)
        while (fs > 14f && tabNames.sumOf { tp.measureText(it).toDouble() } + g.dp(18f) * 2 > room) {
            fs -= 0.5f
            tp = g.text(g.fonts.semi, fs, C.TEXT)
        }
        val gap = g.dp(if (fs >= 18f) 22f else 18f)
        var x = padL
        val ty = y0 + (headerH - g.lineH(tp)) / 2 - g.dp(2f)
        val xs = FloatArray(3); val ws = FloatArray(3)
        for (i in 0 until 3) {
            val w = tp.measureText(tabNames[i])
            xs[i] = x; ws[i] = w
            val on = i == tab
            tp.color = if (on) C.TEXT else C.TEXT3
            c.drawText(tabNames[i], x, ty - tp.fontMetrics.ascent, tp)
            hit(x - gap / 2, y0, x + w + gap / 2, y0 + headerH, "tab$i") { if (tab == i) { scroller.forceFinished(true); tabScroll[i] = 0f; invalidate() } else setTab(i) }
            x += w + gap
        }
        // animated underline
        val ti = tabAnim.coerceIn(0f, 2f)
        val i0 = ti.toInt().coerceAtMost(1); val f = ti - i0
        val ux = g.lerp(xs[i0], xs[i0 + 1], f); val uw = g.lerp(ws[i0], ws[i0 + 1], f)
        g.rrect(c, ux, ty + g.lineH(tp) + g.dp(5f), uw, g.dp(3f), g.dp(1.5f), C.ACCENT)
        if (App.scanning && lib.tracks.isNotEmpty()) {
            val a = 0.5f + 0.5f * kotlin.math.sin(t * 4)
            g.circle(c, width - insetRight - g.dp(98f), y0 + headerH / 2, g.dp(3.5f), C.withAlpha(C.ACCENT, (80 + 150 * a).toInt()))
        }
        val sx = width - insetRight - g.dp(70f); val scy = y0 + headerH / 2
        if (pressedKey == "search") g.circle(c, sx, scy, g.dp(20f), C.SEL)
        g.iconSearch(c, sx, scy, g.dp(22f), C.TEXT2)
        hit(sx - g.dp(22f), y0, sx + g.dp(22f), y0 + headerH, "search") { openSearch() }
        menuButton(c, y0 + headerH / 2)
    }

    private fun currentAlbumIdx(): Int = App.albumOf(engine.currentTrack())

    private fun drawArtistList(c: Canvas, vTop: Float, vBot: Float): Float {
        val l = lib
        val rh = g.dp(70f)
        val s = tabScroll[0]
        val curArtist = currentAlbumIdx().let { if (it >= 0) l.albums[it].artistIdx else -1 }
        val top = qualityChips(c, vTop + g.dp(10f) - s, vTop, vBot)
        val off = if (top > 0) top + g.dp(6f) else 0f
        val first = max(0, ((s - off) / rh).toInt() - 1)
        val pName = g.text(g.fonts.semi, 16f, C.TEXT_DIM)
        val list = fArtists
        for (n in first until list.size) {
            val i = list[n]
            val y = vTop + g.dp(4f) + off + n * rh - s
            if (y > vBot) break
            val ar = l.artists[i]
            val key = "ar$i"
            if (pressedKey == key) selectionBg(c, insetLeft + g.dp(8f), y, width - insetLeft - insetRight - g.dp(16f), rh - g.dp(4f))
            val av = g.dp(50f)
            val ay = y + (rh - g.dp(4f) - av) / 2
            cover(c, ar.albums[0], padL, ay, av, av / 2)
            val tx = padL + av + g.dp(14f)
            val maxW = padR - tx - g.dp(30f)
            pName.color = if (i == curArtist) C.ACCENT else C.TEXT_DIM
            g.drawText(c, ar.name, tx, ay + g.dp(4f), pName, maxW)
            val sub = plural(ar.albums.size, "альбом", "альбома", "альбомов") + " · " + plural(ar.trackCount, "трек", "трека", "треков")
            g.drawText(c, sub, tx, ay + g.dp(28f), g.text(g.fonts.reg, 13f, C.TEXT2), maxW)
            if (i == curArtist) g.eq(c, padR - g.dp(16f), ay + av / 2 - g.dp(8f), g.dp(16f), C.ACCENT, engine.isPlaying, t)
            if (y + rh > vTop) hit(0f, max(y, vTop), width.toFloat(), min(y + rh, vBot), key,
                long = { artistMenu(ar.name) }) { push(Scr(Kind.ARTIST, ar.name)) }
        }
        return off + list.size * rh + g.dp(12f)
    }

    private fun gridCols(): Int {
        val avail = width - insetLeft - insetRight - g.dp(32f)
        // CD and cassette cases are read by their spines and covers: three in a row even on a narrow screen
        val minW = if (App.albumTheme == 1 || App.albumTheme == 2) g.dp(100f) else g.dp(150f)
        val minCols = if (App.albumTheme == 1 || App.albumTheme == 2) 3 else 2
        return max(minCols, ((avail + g.dp(14f)) / (minW + g.dp(14f))).toInt())
    }

    // ---------- quality filter ----------

    private val qualityNames = arrayOf("Всё", "Lossy", "CD", "Hi-Res", "DSD")
    private var fLib: Library? = null
    private var fFilter = -1
    private var fArtists = IntArray(0)
    private var fAlbums = IntArray(0)
    private var fTracks = IntArray(0)
    private var fAlbumOk = BooleanArray(0)
    private val tierCount = IntArray(5)

    private fun ensureFilter() {
        val l = lib
        val q = App.qualityFilter
        if (fLib === l && fFilter == q) return
        fLib = l; fFilter = q
        java.util.Arrays.fill(tierCount, 0)
        for (t in l.tracks) tierCount[t.tier]++
        tierCount[0] = l.tracks.size
        fAlbumOk = BooleanArray(l.albums.size) { ai -> q == 0 || l.albums[ai].tracks.any { l.tracks[it].tier == q } }
        fAlbums = l.albumsSorted.filter { fAlbumOk[it] }.toIntArray()
        fArtists = l.artists.indices.filter { ar -> l.artists[ar].albums.any { fAlbumOk[it] } }.toIntArray()
        fTracks = if (q == 0) l.tracksByTitle else l.tracksByTitle.filter { l.tracks[it].tier == q }.toIntArray()
    }

    /** quality chips; returns their height (0 when the library has only one kind of files) */
    private fun qualityChips(c: Canvas, y: Float, vTop: Float, vBot: Float): Float {
        ensureFilter()
        val kinds = (1..4).count { tierCount[it] > 0 }
        if (kinds < 2 && App.qualityFilter == 0) return 0f
        val h = g.dp(32f)
        if (y + h < vTop || y > vBot) return h + g.dp(10f)
        val p = g.text(g.fonts.semi, 12.5f, C.TEXT)
        var x = padL
        val cur = App.qualityFilter
        for (i in 0..4) {
            if (i > 0 && tierCount[i] == 0 && cur != i) continue
            val name = qualityNames[i]
            val w = p.measureText(name) + g.dp(22f)
            val on = i == cur
            if (on) g.rrect(c, x, y, w, h, h / 2, C.withAlpha(C.ACCENT, 46))
            g.rrectStroke(c, x + 0.5f, y + 0.5f, w - 1f, h - 1f, h / 2, g.dp(1.2f), if (on) C.ACCENT else if (pressedKey == "q$i") C.TEXT3 else C.LINE)
            p.color = if (on) C.ACCENT2 else C.TEXT2
            g.drawText(c, name, x + g.dp(11f), y + (h - g.lineH(p)) / 2, p)
            hit(x, max(y, vTop), x + w, y + h, "q$i") {
                App.qualityFilter = if (cur == i) 0 else i
                tabScroll.fill(0f)
                cfState.clear()
                invalidate()
            }
            x += w + g.dp(7f)
        }
        return h + g.dp(10f)
    }

    private val themeNames = arrayOf("Обложки", "Диски", "Кассеты", "Cover Flow")

    /** theme chips above the albums; returns their height */
    private fun themeChips(c: Canvas, y: Float, vTop: Float, vBot: Float): Float {
        val h = g.dp(34f)
        if (y + h < vTop || y > vBot) return h + g.dp(14f)
        // fit all four chips into the width
        val avail = padR - padL - g.dp(8f) * (themeNames.size - 1)
        var fs = 13f
        var pad = g.dp(26f)
        var p = g.text(g.fonts.semi, fs, C.TEXT)
        while (themeNames.sumOf { (p.measureText(it) + pad).toDouble() } > avail && fs > 10.5f) {
            fs -= 0.5f; pad = max(g.dp(14f), pad - g.dp(2f))
            p = g.text(g.fonts.semi, fs, C.TEXT)
        }
        var x = padL
        val theme = App.albumTheme
        for ((i, name) in themeNames.withIndex()) {
            val w = p.measureText(name) + pad
            val on = i == theme
            g.rrect(c, x, y, w, h, h / 2, if (on) C.ACCENT else if (pressedKey == "th$i") C.SEL else C.CHIP)
            p.color = if (on) C.TEXT else C.TEXT2
            g.drawText(c, name, x + pad / 2, y + (h - g.lineH(p)) / 2, p)
            hit(x, max(y, vTop), x + w, y + h, "th$i") {
                switchAlbumView(i)
                invalidate()
            }
            x += w + g.dp(8f)
        }
        return h + g.dp(14f)
    }

    /** albums in the chosen theme; returns content height */
    private var gridBanner = 0f
    private var anchorAlbum = -1
    private var restoreAlbum = -1
    private fun switchAlbumView(i: Int) {
        scroller.forceFinished(true)
        restoreAlbum = anchorAlbum
        App.albumTheme = i
        invalidate()
    }

    private fun drawAlbumsTab(c: Canvas, albums0: IntArray, key: String, scroll: Float, vTop: Float, vBot: Float, showArtist: Boolean): Float {
        ensureFilter()
        val albums = if (key == "lib") fAlbums else if (App.qualityFilter == 0) albums0 else albums0.filter { fAlbumOk.getOrElse(it) { true } }.toIntArray()
        if (App.albumTheme == 3) {
            // one compact row instead of the banner and two rows of chips: the stage gets the room
            val rh = coverFlowBar(c, vTop + g.dp(8f), key == "lib")
            drawCoverFlow(c, albums, key + "#" + App.qualityFilter, vTop + g.dp(8f) + rh, vBot)
            return vBot - vTop
        }
        val bh = if (key == "lib") aodBanner(c, vTop + g.dp(10f) - scroll, vTop, vBot) else 0f
        gridBanner = bh
        val pinned = vTop + g.dp(10f) + max(0f, bh - scroll)
        val qh = qualityChips(c, pinned, vTop, vBot)
        val ch = themeChips(c, pinned + qh, vTop, vBot)
        val gridTop = pinned + qh + ch
        c.save()
        c.clipRect(0f, gridTop, width.toFloat(), vBot)
        val grid = drawAlbumGrid(c, albums, max(0f, scroll - bh), gridTop, vBot, 0f, showArtist)
        c.restore()
        return g.dp(10f) + bh + qh + ch + grid
    }

    fun artworkChanged(key: String) {
        stripColors.remove(key)
        invalidate()
    }

    private val stripColors = HashMap<String, Int>()

    /** a dark version of the cover's average colour, for the J-card */
    private fun stripColor(al: Album, b: android.graphics.Bitmap?): Int {
        stripColors[al.key]?.let { return it }
        if (b == null) return C.hex(0x26262B)
        val px = android.graphics.Bitmap.createScaledBitmap(b, 1, 1, true).getPixel(0, 0)
        val r = ((px shr 16) and 255) * 45 / 100; val gg = ((px shr 8) and 255) * 45 / 100; val bb = (px and 255) * 45 / 100
        val col = C.hex((r shl 16) or (gg shl 8) or bb)
        stripColors[al.key] = col
        return col
    }

    private fun tapeTag(al: Album): String {
        val t = lib.tracks[al.tracks[0]]
        return when (t.tier) {
            4 -> t.formatName + " CERAMIC"
            3 -> "TYPE IV METAL"
            2 -> "TYPE II CrO2"
            else -> "TYPE I NORMAL"
        }
    }

    /** album grid (covers, jewel cases or cassette boxes); returns content height */
    private fun drawAlbumGrid(c: Canvas, albums: IntArray, scroll: Float, vTop: Float, vBot: Float, topOffset: Float, showArtist: Boolean = true): Float {
        val l = lib
        val theme = App.albumTheme
        val cols = gridCols()
        val gap = g.dp(if (theme == 0) 14f else 12f)
        val x0 = insetLeft + g.dp(16f)
        val cw = (width - insetLeft - insetRight - g.dp(32f) - gap * (cols - 1)) / cols
        val imgH = when (theme) { 1 -> cw * Cases.JEWEL_RATIO; 2 -> cw * Cases.TAPE_RATIO; else -> cw }
        val capH = if (theme == 2) 0f else g.dp(50f)
        val ch = imgH + capH
        val rows = (albums.size + cols - 1) / cols
        if (collect && restoreAlbum >= 0) {
            val idx = albums.indexOf(restoreAlbum)
            restoreAlbum = -1
            if (idx >= 0) {
                val offset = if (idx < cols) 0f else (idx / cols) * (ch + gap) + gridBanner
                if (topScr.kind == Kind.LIBRARY) tabScroll[1] = offset else topScr.scroll = offset
                invalidate()
            }
        }
        if (collect) anchorAlbum = albums.getOrNull((scroll / (ch + gap)).toInt() * cols) ?: -1
        val cur = currentAlbumIdx()
        val pt = g.text(g.fonts.semi, 14f, C.TEXT_DIM)
        val firstRow = max(0, ((scroll - topOffset) / (ch + gap)).toInt() - 1)
        for (r in firstRow until rows) {
            val y = vTop + topOffset + g.dp(4f) + r * (ch + gap) - scroll
            if (y > vBot) break
            for (col in 0 until cols) {
                val i = r * cols + col
                if (i >= albums.size) break
                val ai = albums[i]
                val al = l.albums[ai]
                val x = x0 + col * (cw + gap)
                val key = "al$ai"
                val pressed = pressedKey == key
                when (theme) {
                    1 -> {
                        val b = com.kasseta.player.Covers.get(l, ai, cw.toInt())
                        cases.jewel(c, x, y, cw, b, al.name, pressed)
                    }
                    2 -> {
                        val b = com.kasseta.player.Covers.get(l, ai, cw.toInt())
                        cases.tapeBox(c, x, y, cw, b, al.name, al.artist, if (al.year > 0) al.year.toString() else "",
                            tapeTag(al), stripColor(al, b), pressed)
                    }
                    else -> {
                        if (pressed) g.rrect(c, x - g.dp(6f), y - g.dp(6f), cw + g.dp(12f), ch + g.dp(6f), g.dp(14f), C.SEL)
                        cover(c, ai, x, y, cw, g.dp(10f))
                        if (pressed) g.rrectStroke(c, x - g.dp(2f), y - g.dp(2f), cw + g.dp(4f), cw + g.dp(4f), g.dp(11f), g.dp(2.5f), C.ACCENT)
                    }
                }
                if (ai == cur) {
                    val bx = x + cw - g.dp(20f); val byy = y + g.dp(20f)
                    g.circle(c, bx, byy, g.dp(14f), C.argb(200, 0x000000))
                    g.eq(c, bx - g.eqWidth(g.dp(14f)) / 2, byy - g.dp(7f), g.dp(14f), C.ACCENT, engine.isPlaying, t)
                }
                if (theme != 2) {
                    pt.color = if (ai == cur) C.ACCENT else C.TEXT_DIM
                    g.drawText(c, al.name, x, y + imgH + g.dp(8f), pt, cw)
                    val sub = if (showArtist) { if (al.year > 0) "${al.artist} · ${al.year}" else al.artist }
                    else listOf(if (al.year > 0) al.year.toString() else "", plural(al.tracks.size, "трек", "трека", "треков")).filter { it.isNotEmpty() }.joinToString(" · ")
                    g.drawText(c, sub, x, y + imgH + g.dp(28f), g.text(g.fonts.reg, 12f, C.TEXT2), cw)
                }
                if (y + ch > vTop) hit(x - gap / 2, max(y - gap / 2, vTop), x + cw + gap / 2, min(y + ch + gap / 2, vBot), key,
                    long = { albumMenu(ai) }) { if (theme == 2) openBox(ai, x, y, cw) else if (theme == 1) openBox(ai, x, y, cw, jewel = true) else push(Scr(Kind.ALBUM, al.key)) }
            }
        }
        return topOffset + g.dp(4f) + rows * (ch + gap) + g.dp(8f)
    }

    // ---------- cassette box opening ----------

    private class BoxAnim(val ai: Int, val key: String, val x: Float, val y: Float, val w: Float, val start: Long, val jewel: Boolean) {
        var fadeStart = -1L
    }
    private var box: BoxAnim? = null
    private var boxLid: android.graphics.Bitmap? = null
    private val boxCassette = Cassette(g)
    private val boxMatrix = android.graphics.Matrix()
    private val boxPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
    private val boxDur = 1100L

    private fun openBox(ai: Int, x: Float, y: Float, w: Float, jewel: Boolean = false) {
        val al = lib.albums[ai]
        box = BoxAnim(ai, al.key, x, y, w, SystemClock.uptimeMillis(), jewel)
        Sfx.boxOpen(jewel)
        boxLid = null
        invalidate()
    }

    private fun boxTarget(ratio: Float, maxW: Float): Triple<Float, Float, Float> {
        val tw = min(width * maxW, (height - insetTop - insetBottom) * 0.62f / ratio)
        val th = tw * ratio
        return Triple(width * 0.46f - tw / 2, insetTop + (height - insetTop - insetBottom - th) / 2, tw)
    }

    // ---------- album of the day ----------

    private val dayBox by lazy { DayBox(g, cases) }
    private var aodStart = -1L
    private var aodAlbum = -1
    private var aodChosen = 0
    private var aodSpines: List<DayBox.Spine> = emptyList()

    private fun iconDayBox(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, bg: Int = C.BG) {
        val w = s * 0.78f; val h = s * 0.48f
        val top = cy - h * 0.25f
        g.rrectStroke(c, cx - w / 2, top, w, h, s * 0.05f, s * 0.085f, color)
        // open flaps
        g.line(c, cx - w / 2, top, cx - w * 0.78f, top - s * 0.24f, s * 0.085f, color)
        g.line(c, cx + w / 2, top, cx + w * 0.78f, top - s * 0.24f, s * 0.085f, color)
        // the disc peeking out
        g.circle(c, cx, top - s * 0.04f, s * 0.2f, color)
        g.circle(c, cx, top - s * 0.04f, s * 0.06f, bg)
        g.fill.color = bg
        c.drawRect(cx - w / 2 + s * 0.06f, top + s * 0.05f, cx + w / 2 - s * 0.06f, top + h - s * 0.05f, g.fill)
    }

    private fun spineColor(ai: Int): Int {
        val b = com.kasseta.player.Covers.get(lib, ai, 64)
        if (b != null) {
            val px = android.graphics.Bitmap.createScaledBitmap(b, 1, 1, true).getPixel(0, 0)
            return C.hex(px and 0xFFFFFF)
        }
        return C.hsv(((lib.albums[ai].name.hashCode() and 0x7FFFFFFF) % 360).toFloat(), 0.55f, 0.75f)
    }

    private fun openAod(reroll: Boolean = false) {
        val ai = if (reroll) App.rerollAlbumOfDay() else App.albumOfDay()
        if (ai < 0) return
        val l = lib
        val rnd = java.util.Random(java.time.LocalDate.now().toEpochDay())
        val others = l.albums.indices.filter { it != ai }.shuffled(rnd)
        aodChosen = 6 + (if (reroll) java.util.Random().nextInt(6) else rnd.nextInt(6))
        aodSpines = (0 until 16).map { i ->
            val idx = if (i == aodChosen || others.isEmpty()) ai else others[i % others.size]
            DayBox.Spine(l.albums[idx].name, spineColor(idx))
        }
        aodAlbum = ai
        aodStart = SystemClock.uptimeMillis()
        Sfx.dayBox()
        App.aodSeen = App.today()
        invalidate()
    }

    /** card at the top of the Albums tab; returns the height it takes */
    private fun aodBanner(c: Canvas, y: Float, vTop: Float, vBot: Float): Float {
        if (lib.albums.isEmpty()) return 0f
        val h = g.dp(60f)
        val x = padL; val w = padR - padL
        if (y + h > vTop && y < vBot) {
            val pressed = pressedKey == "aod"
            g.rrect(c, x, y, w, h, g.dp(14f), if (pressed) C.SEL else C.hex(0x17171B))
            g.rrectStroke(c, x + 0.5f, y + 0.5f, w - 1f, h - 1f, g.dp(14f), g.dp(1f), C.withAlpha(C.ACCENT, 70))
            val ix = x + g.dp(30f); val iy = y + h / 2 + g.dp(2f)
            iconDayBox(c, ix, iy, g.dp(26f), C.ACCENT2, if (pressed) C.SEL else C.hex(0x17171B))
            val fresh = App.aodSeen != App.today()
            val tp = g.text(g.fonts.bold, 15.5f, C.TEXT)
            val sp = g.text(g.fonts.reg, 12.5f, C.TEXT2)
            val tx = x + g.dp(58f)
            val tw = w - g.dp(58f) - g.dp(36f)
            val ty = y + (h - g.lineH(tp) - g.lineH(sp)) / 2
            g.drawText(c, "Альбом дня", tx, ty, tp)
            val sub = if (fresh) "Откройте коробку — сегодня новый"
            else lib.albums.getOrNull(App.albumOfDay())?.let { "${it.name} · ${it.artist}" } ?: ""
            g.drawText(c, sub, tx, ty + g.lineH(tp), sp, tw)
            if (fresh) g.circle(c, x + w - g.dp(22f), y + h / 2, g.dp(5f), C.ACCENT)
            else {
                val ax = x + w - g.dp(22f); val ay = y + h / 2; val k = g.dp(5f)
                g.line(c, ax - k / 2, ay - k, ax + k / 2, ay, g.dp(2f), C.TEXT3)
                g.line(c, ax + k / 2, ay, ax - k / 2, ay + k, g.dp(2f), C.TEXT3)
            }
            hit(x, max(y, vTop), x + w, min(y + h, vBot), "aod") { openAod() }
        }
        return h + g.dp(12f)
    }

    private fun closeAod() { aodStart = -1L; Sfx.stopDayBox(); invalidate() }

    private fun drawAod(c: Canvas, now: Long): Boolean {
        if (aodStart < 0) return false
        val l = lib
        val ai = aodAlbum
        if (ai < 0 || ai >= l.albums.size) { aodStart = -1L; return false }
        val al = l.albums[ai]
        val t = (now - aodStart) / 1000f
        val cover = com.kasseta.player.Covers.get(l, ai, 600)
        val first = l.tracks[al.tracks[0]]
        val n = al.tracks.size
        val word = if (n % 10 == 1 && n % 100 != 11) "трек" else if (n % 10 in 2..4 && n % 100 !in 12..14) "трека" else "треков"
        val info = (if (al.year > 0) "${al.year} · " else "") + "$n $word · " + first.qualityLine
        val date = java.text.SimpleDateFormat("d MMMM", java.util.Locale("ru")).format(java.util.Date())
        dayBox.draw(c, width.toFloat(), height.toFloat(), insetTop, height - insetBottom, t, aodSpines, aodChosen, cover, al.name, al.artist, info, date)
        return t < dayBox.duration + 0.2f || cover == null
    }

    private fun aodTouch(e: MotionEvent) {
        if (e.actionMasked != MotionEvent.ACTION_UP) return
        val now = SystemClock.uptimeMillis()
        val t = (now - aodStart) / 1000f
        val x = e.x; val y = e.y
        fun inside(r: FloatArray) = x >= r[0] && x <= r[2] && y >= r[1] && y <= r[3]
        if (t < dayBox.buttonsAt) {
            if (inside(dayBox.close) && t > 0.5f) { closeAod(); return }
            // tap skips the animation
            Sfx.stopDayBox()
            aodStart = now - (dayBox.duration * 1000).toLong()
            invalidate()
            return
        }
        val ai = aodAlbum
        when {
            inside(dayBox.close) -> closeAod()
            inside(dayBox.play) -> {
                closeAod()
                val l = lib
                if (ai in l.albums.indices) { playList(l.albums[ai].tracks.map { l.tracks[it] }, 0, false); openPlayer() }
            }
            inside(dayBox.again) && lib.albums.size > 1 -> openAod(reroll = true)
            inside(dayBox.open) -> {
                closeAod()
                val l = lib
                if (ai in l.albums.indices) push(Scr(Kind.ALBUM, l.albums[ai].key))
            }
        }
    }

    /** draws the opening animation on top of the screen; returns true while running */
    private fun drawBox(c: Canvas, now: Long): Boolean {
        val b = box ?: return false
        val tt = ((now - b.start).toFloat() / boxDur).coerceIn(0f, 1f)
        val l = lib
        if (b.ai >= l.albums.size || l.albums[b.ai].key != b.key) { box = null; return false }
        val al = l.albums[b.ai]
        // once open, the album screen slides in and the box fades away
        if (tt >= 1f && b.fadeStart < 0) { b.fadeStart = now; push(Scr(Kind.ALBUM, al.key)) }
        val fade = if (b.fadeStart < 0) 1f else 1f - (now - b.fadeStart) / 260f
        if (fade <= 0f) { box = null; boxLid = null; return false }
        if (fade < 1f) c.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (fade * 255).toInt())
        val ratio = if (b.jewel) Cases.JEWEL_RATIO else Cases.TAPE_RATIO
        val (tx, ty, tw) = boxTarget(ratio, if (b.jewel) 0.74f else 0.60f)
        val mv = ease((tt / 0.42f).coerceIn(0f, 1f))
        val w = g.lerp(b.w, tw, mv)
        val h = w * ratio
        val x = g.lerp(b.x, tx, mv); val y = g.lerp(b.y, ty, mv)
        g.fill.color = C.argb((190 * min(1f, tt / 0.3f)).toInt(), 0x000000)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), g.fill)
        // the lid picture, rendered once at the final size
        var lid = boxLid
        if (lid == null) {
            val lw = tw.toInt().coerceAtLeast(16); val lh = (tw * ratio).toInt().coerceAtLeast(16)
            lid = android.graphics.Bitmap.createBitmap(lw, lh, android.graphics.Bitmap.Config.ARGB_8888)
            val cov = com.kasseta.player.Covers.get(l, b.ai, lw)
            if (b.jewel) cases.jewel(Canvas(lid), 0f, 0f, lw.toFloat(), cov, al.name)
            else cases.tapeBox(Canvas(lid), 0f, 0f, lw.toFloat(), cov, al.name, al.artist, if (al.year > 0) al.year.toString() else "", tapeTag(al), stripColor(al, cov))
            boxLid = lid
        }
        if (b.jewel) {
            // open jewel case: black tray with the disc in it
            val area = cases.jewelBase(c, x, y, w)
            val dr = area[2] * 0.48f
            val src = coverBitmap(b.ai, max(64, (dr * 2).toInt()))
            disc.disc(c, src, area[0] + area[2] / 2, area[1] + area[2] / 2, dr, 0f)
        } else {
            // open case: dark tray with the cassette lying in it
            val r = w * 0.035f
            g.rrect(c, x + w * 0.02f, y + w * 0.04f, w, h, r, C.argb(120, 0x000000))
            g.rrect(c, x, y, w, h, r, C.hex(0x121216))
            g.rrectStroke(c, x, y, w, h, r, maxOf(1f, w * 0.008f), C.argb(110, 0xFFFFFF))
            val t0 = l.tracks[al.tracks[0]]
            val (style, tag) = tapeFor(t0)
            val cLen = h * 0.88f
            val cHt = cLen * Cassette.CH / Cassette.CW
            val ccx = x + w / 2; val ccy = y + h / 2
            c.save()
            c.rotate(-90f, ccx, ccy)
            boxCassette.draw(c, ccx - cLen / 2, ccy - cHt / 2, cLen, 0f, al.name, al.artist, 0f, 0f, style, tag)
            c.restore()
        }
        // the lid swings open around the left hinge, towards the viewer
        val open = ease(((tt - 0.32f) / 0.5f).coerceIn(0f, 1f))
        val th = open * 104f * PI.toFloat() / 180f
        val f = w * 5f
        val z = -w * kotlin.math.sin(th)
        val sc = f / (f + z)
        val fx = x + w * kotlin.math.cos(th) * sc
        val q = floatArrayOf(x, y, fx, y + h / 2 - h / 2 * sc, fx, y + h / 2 + h / 2 * sc, x, y + h)
        if (kotlin.math.cos(th) >= 0f) {
            val src = floatArrayOf(0f, 0f, lid.width.toFloat(), 0f, lid.width.toFloat(), lid.height.toFloat(), 0f, lid.height.toFloat())
            boxMatrix.setPolyToPoly(src, 0, q, 0, 4)
            boxPaint.alpha = 255
            c.drawBitmap(lid, boxMatrix, boxPaint)
            // the lid darkens as it turns away from the light
            g.poly(c, C.argb((open * 120).toInt(), 0x000000), q[0], q[1], q[2], q[3], q[4], q[5], q[6], q[7])
        } else {
            // inside of the J-card / booklet
            g.poly(c, if (b.jewel) C.hex(0xEDEDEA) else C.hex(0xE9E3D6), q[0], q[1], q[2], q[3], q[4], q[5], q[6], q[7])
            g.poly(c, C.argb(40, 0x000000), q[0], q[1], q[2], q[3], q[4], q[5], q[6], q[7])
        }
        if (fade < 1f) c.restore()
        return true
    }

    // ---------- Cover Flow ----------

    /** per list: [position, target] in album indices */
    private val cfState = HashMap<String, FloatArray>()
    private var cfDragKey: String? = null
    private var cfDragX0 = 0f
    private var cfDragPos0 = 0f
    private var cfLastX = 0f
    private var cfLastT = 0L
    private var cfVel = 0f
    private val cfMatrix = android.graphics.Matrix()
    private val cfPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG)
    private val phBitmaps = android.util.LruCache<String, android.graphics.Bitmap>(24)

    private fun coverBitmap(ai: Int, px: Int): android.graphics.Bitmap {
        com.kasseta.player.Covers.get(lib, ai, px)?.let { return it }
        val al = lib.albums[ai]
        val k = al.key + "@" + px
        phBitmaps.get(k)?.let { return it }
        val b = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
        g.placeholder(Canvas(b), al.name, 0f, 0f, px.toFloat(), 0f)
        if (com.kasseta.player.Covers.isMissing(al)) phBitmaps.put(k, b)
        return b
    }

    /** random order of the albums for each list; a new one on each start or with the shuffle button */
    private val cfOrder = HashMap<String, IntArray>()

    private fun chip(c: Canvas, x: Float, y: Float, h: Float, label: String, key: String, on: Boolean, arrow: Boolean, tap: () -> Unit): Float {
        val p = g.text(g.fonts.semi, 13f, if (on) C.TEXT else C.TEXT2)
        val w = p.measureText(label) + g.dp(if (arrow) 40f else 26f)
        g.rrect(c, x, y, w, h, h / 2, if (on) C.ACCENT else if (pressedKey == key) C.SEL else C.CHIP)
        g.drawText(c, label, x + g.dp(13f), y + (h - g.lineH(p)) / 2, p)
        if (arrow) {
            val ax = x + w - g.dp(18f); val ay = y + h / 2; val k = g.dp(4f)
            g.line(c, ax - k, ay - k / 2, ax, ay + k / 2, g.dp(1.6f), p.color)
            g.line(c, ax, ay + k / 2, ax + k, ay - k / 2, g.dp(1.6f), p.color)
        }
        hit(x, y, x + w, y + h, key, tap = tap)
        return w
    }

    /** Cover Flow header: theme, quality, album of the day and shuffle in one row; returns its height */
    private fun coverFlowBar(c: Canvas, y: Float, withAod: Boolean): Float {
        val h = g.dp(34f)
        var x = padL
        x += chip(c, x, y, h, themeNames[3], "cfTheme", true, true) {
            openSheet(Sheet("Вид альбомов", "", themeNames.mapIndexed { i, n ->
                SheetItem(n, { if (App.albumTheme == i) "✓" else "" }) { switchAlbumView(i); closeSheet() }
            }, closeOnTap = false))
        } + g.dp(8f)
        ensureFilter()
        val q = App.qualityFilter
        chip(c, x, y, h, if (q == 0) "Качество" else qualityNames[q], "cfQual", q != 0, true) {
            openSheet(Sheet("Качество", "", (0..4).filter { it == 0 || tierCount[it] > 0 }.map { i ->
                SheetItem(qualityNames[i], { if (App.qualityFilter == i) "✓" else "" }) { App.qualityFilter = i; cfState.clear(); closeSheet() }
            }, closeOnTap = false))
        }
        // right side: shuffle and the album of the day
        var rx = padR - g.dp(20f)
        val cy = y + h / 2
        if (pressedKey == "cfShuffle") g.circle(c, rx, cy, g.dp(20f), C.SEL)
        g.iconShuffle(c, rx, cy, g.dp(20f), C.TEXT2)
        hit(rx - g.dp(22f), y, rx + g.dp(22f), y + h, "cfShuffle") {
            cfOrder.clear(); cfState.clear(); cfShuffleAt = SystemClock.uptimeMillis(); invalidate()
        }
        if (withAod && lib.albums.isNotEmpty()) {
            rx -= g.dp(46f)
            if (pressedKey == "aod") g.circle(c, rx, cy, g.dp(20f), C.SEL)
            iconDayBox(c, rx, cy + g.dp(1f), g.dp(22f), C.TEXT2)
            if (App.aodSeen != App.today()) g.circle(c, rx + g.dp(9f), cy - g.dp(9f), g.dp(4f), C.ACCENT)
            hit(rx - g.dp(22f), y, rx + g.dp(22f), y + h, "aod") { openAod() }
        }
        return h + g.dp(6f)
    }

    private var cfShuffleAt = 0L

    private fun drawCoverFlow(c: Canvas, albums0: IntArray, key: String, top: Float, bottom: Float) {
        if (albums0.isEmpty()) return
        // random order, kept until the list changes or the shuffle button is pressed
        val albums = cfOrder[key]?.takeIf { o -> o.size == albums0.size }
            ?: albums0.copyOf().also { it.shuffle(); cfOrder[key] = it }
        val n = albums.size
        val loop = n >= 5
        val st = cfState.getOrPut(key) { floatArrayOf(0f, 0f) }
        if (!loop) { st[0] = st[0].coerceIn(0f, (n - 1).toFloat()); st[1] = st[1].coerceIn(0f, (n - 1).toFloat()) }
        if (collect && restoreAlbum >= 0) {
            val idx = albums.indexOf(restoreAlbum)
            if (idx >= 0) { st[0] = idx.toFloat(); st[1] = st[0] }
            restoreAlbum = -1
        }
        val pos = st[0]
        fun wrap(i: Int) = ((i % n) + n) % n
        /** signed distance of slot i from the centre, the short way round in a loop */
        fun dist(i: Int): Float {
            var d = i - pos
            if (loop) { d = ((d % n) + n) % n; if (d > n / 2f) d -= n }
            return d
        }
        val w = width.toFloat()
        val land = width > height * 1.15f
        val stageH = bottom - top
        val capH = g.dp(if (land) 54f else 124f)
        val s = if (land) min(w * 0.34f, (stageH - capH - g.dp(10f)) / 1.1f)
        else min(w * 0.68f, (stageH - capH - g.dp(30f)) / 1.3f)
        if (s <= 1f) return
        val cx = w / 2
        val cy = (if (App.crimson && !land) top + g.dp(44f) else top) + g.dp(if (land) 4f else 18f) + s / 2 + max(0f, (stageH - capH - s * (if (land) 1.1f else 1.3f)) * (if (land) 0.35f else 0.5f))
        val f = s * 2.8f
        val px = Covers_bucket(s)
        // spotlight behind the centre cover
        for (k in 0 until 16) g.circle(c, cx, cy - s * 0.05f, s * (1.1f - k * 0.055f), C.argb(3, 0xE5245E))
        // the slots that are on screen, far ones first
        val vis = ArrayList<Pair<Int, Float>>()
        val range = min(n - 1, 7)
        val c0 = kotlin.math.round(pos).toInt()
        val seen = HashSet<Int>()
        for (k in -range..range) {
            val i = if (loop) wrap(c0 + k) else c0 + k
            if (i < 0 || i >= n || !seen.add(i)) continue
            val d = dist(i)
            if (abs(d) <= 7.5f) vis.add(i to d)
        }
        vis.sortByDescending { abs(it.second) }

        fun quad(d: Float, reflect: Boolean): FloatArray {
            val a = min(abs(d), 1f)
            val sg = if (d < 0) -1f else 1f
            if (App.crimson) {
                val x = cx + d * s * 1.12f
                val side = s * (1f - 0.12f * a)
                val y = cy - side / 2
                return floatArrayOf(x-side/2,y,x+side/2,y,x+side/2,y+side,x-side/2,y+side)
            }
            val th = sg * a * 64f * PI.toFloat() / 180f
            // Keep the inner edges apart when depth order reverses at half a slot.
            val clearance = 0.15f * kotlin.math.sin(a * PI.toFloat())
            val xoff = sg * ((a * 0.64f + clearance) * s + max(0f, abs(d) - 1f) * s * 0.2f)
            // pushed back far enough that the inner edge stays behind the front cover
            val zoff = a * s * 0.66f
            val ct = kotlin.math.cos(th); val stt = kotlin.math.sin(th)
            val ys = if (reflect) floatArrayOf(s * 1.5f, s * 1.5f, s * 0.5f, s * 0.5f) else floatArrayOf(-s * 0.5f, -s * 0.5f, s * 0.5f, s * 0.5f)
            val xs = floatArrayOf(-s * 0.5f, s * 0.5f, s * 0.5f, -s * 0.5f)
            val out = FloatArray(8)
            for (k in 0 until 4) {
                val xr = xs[k] * ct
                val zr = xs[k] * stt + zoff
                val sc = f / (f + zr)
                out[2 * k] = cx + (xoff + xr) * sc
                out[2 * k + 1] = cy + ys[k] * sc
            }
            return out
        }

        fun drawQuad(b: android.graphics.Bitmap, q: FloatArray, alpha: Int) {
            val src = floatArrayOf(0f, 0f, b.width.toFloat(), 0f, b.width.toFloat(), b.height.toFloat(), 0f, b.height.toFloat())
            cfMatrix.setPolyToPoly(src, 0, q, 0, 4)
            cfPaint.alpha = alpha
            c.drawBitmap(b, cfMatrix, cfPaint)
        }

        // shuffle: the covers drop in for a moment
        val sh = ((SystemClock.uptimeMillis() - cfShuffleAt) / 450f).coerceIn(0f, 1f)
        val fadeIn = if (cfShuffleAt == 0L) 255 else (255 * (1f - (1f - sh) * (1f - sh))).toInt()
        if (sh < 1f) postInvalidateOnAnimation()
        // reflections on a glossy floor
        if (!App.crimson) for ((i, d) in vis) drawQuad(coverBitmap(albums[i], px), quad(d, true), fadeIn * 85 / 255)
        val floor = cy + s * 0.5f
        val fl = s * (if (land) 0.3f else 0.62f)
        g.vgrad(c, 0f, floor, w, fl, 0f, C.argb(120, 0x000000), C.BG)
        g.fill.color = C.BG
        c.drawRect(0f, floor + fl - 1f, w, floor + s * 1.2f, g.fill)
        // covers, the far ones darker; a shadow and a glint on the front one
        for ((i, d) in vis) {
            val q = quad(d, false)
            val a = min(abs(d), 1f)
            if (a < 0.5f) g.poly(c, C.argb(90, 0x000000), q[6] - s * 0.02f, q[7], q[4] + s * 0.02f, q[5], q[4] - s * 0.04f, q[5] + s * 0.035f, q[6] + s * 0.04f, q[7] + s * 0.035f)
            if (App.crimson) {
                if (q[2] < 0f || q[0] > w) continue
                val ai = albums[i]
                cases.jewel(c, q[0], q[1], q[2]-q[0], com.kasseta.player.Covers.get(lib, ai, px),
                    lib.albums[ai].name, ai == currentAlbumIdx())
                continue
            }
            drawQuad(coverBitmap(albums[i], px), q, fadeIn)
            val dark = (a * 0.18f + max(0f, min(abs(d), 6f) - 1f) / 5f * 0.5f).coerceIn(0f, 0.7f)
            if (dark > 0.02f) g.poly(c, C.argb((dark * 255).toInt(), 0x000000), q[0], q[1], q[2], q[3], q[4], q[5], q[6], q[7])
            else g.poly(c, C.argb(16, 0xFFFFFF), q[0], q[1], q[0] + (q[2] - q[0]) * 0.6f, q[1], q[0], q[1] + (q[7] - q[1]) * 0.6f)
        }
        // caption of the centre album
        val ci = if (loop) wrap(c0) else c0.coerceIn(0, n - 1)
        val ai = albums[ci]
        if (collect) anchorAlbum = ai
        val al = lib.albums[ai]
        var ty = floor + g.dp(if (land) 6f else 22f)
        val tw = if (land) w * 0.5f else w - g.dp(48f)
        if (land) {
            // one line of text, the play button on the right
            val lp = g.text(g.fonts.bold, 17f, if (ai == currentAlbumIdx()) C.ACCENT else C.TEXT)
            val ap2 = g.text(g.fonts.semi, 14f, C.ACCENT2)
            val nameW = min(lp.measureText(al.name), tw * 0.6f)
            val artW = min(ap2.measureText("  ·  " + al.artist), tw - nameW)
            val lx = cx - (nameW + artW) / 2
            g.drawText(c, al.name, lx, ty, lp, nameW)
            g.drawText(c, "  ·  " + al.artist, lx + nameW, ty + (g.lineH(lp) - g.lineH(ap2)) / 2, ap2, artW)
            val t0l = al.tracks.firstOrNull()?.let { lib.tracks[it] }
            val metaL = listOf(if (al.year > 0) al.year.toString() else "", plural(al.tracks.size, "трек", "трека", "треков"), t0l?.qualityLine ?: "").filter { it.isNotEmpty() }.joinToString(" · ")
            g.drawTextCenter(c, metaL, cx, ty + g.lineH(lp), g.text(g.fonts.reg, 12f, C.TEXT2), tw)
            val bh = g.dp(38f); val pp = g.text(g.fonts.bold, 14f, C.TEXT)
            val bw = pp.measureText("Слушать") + g.dp(52f)
            val bx = padR - bw; val by = ty + (g.lineH(lp) + g.dp(16f) - bh) / 2
            g.rrect(c, bx, by, bw, bh, bh / 2, if (pressedKey == "cfPlay") C.ACCENT2 else C.ACCENT)
            g.iconPlay(c, bx + g.dp(22f), by + bh / 2, g.dp(15f), false, C.TEXT)
            g.drawText(c, "Слушать", bx + g.dp(36f), by + (bh - g.lineH(pp)) / 2, pp)
            hit(bx, by, bx + bw, by + bh, "cfPlay") { playList(al.tracks.map { lib.tracks[it] }, 0); openPlayer() }
            val cp = g.text(g.fonts.reg, 12f, C.TEXT3)
            g.drawText(c, "${ci + 1} / $n", padL, by + (bh - g.lineH(cp)) / 2, cp)
        } else {
        if (App.crimson) ty = top + g.dp(4f)
        val tp = g.text(g.fonts.bold, 20f, if (ai == currentAlbumIdx()) C.ACCENT else C.TEXT)
        g.drawTextCenter(c, al.name, cx, ty, tp, tw); ty += g.lineH(tp)
        val ap = g.text(g.fonts.semi, 14.5f, C.ACCENT2)
        g.drawTextCenter(c, al.artist, cx, ty, ap, tw); ty += g.lineH(ap) + g.dp(2f)
        if (App.crimson) {
            ty = floor
            g.line(c, padL, ty, padR, ty, g.dp(2f), C.LINE)
            g.circle(c, padL + (padR-padL)*ci/max(1,n-1), ty, g.dp(4f), C.ACCENT)
            ty += g.dp(10f)
        }
        val t0 = al.tracks.firstOrNull()?.let { lib.tracks[it] }
        val meta = listOf(if (al.year > 0) al.year.toString() else "", plural(al.tracks.size, "трек", "трека", "треков"), t0?.qualityLine ?: "").filter { it.isNotEmpty() }.joinToString(" · ")
        g.drawTextCenter(c, meta, cx, ty, g.text(g.fonts.reg, 12.5f, C.TEXT2), tw); ty += g.dp(26f)
        // play the centre album; a counter of where we are
        val bh = g.dp(38f)
        val pp = g.text(g.fonts.bold, 14f, C.TEXT)
        val lbl = "Слушать"
        val bw = pp.measureText(lbl) + g.dp(52f)
        val bx = cx - bw / 2
        g.rrect(c, bx, ty, bw, bh, bh / 2, if (pressedKey == "cfPlay") C.ACCENT2 else C.ACCENT)
        g.iconPlay(c, bx + g.dp(22f), ty + bh / 2, g.dp(15f), false, C.TEXT)
        g.drawText(c, lbl, bx + g.dp(36f), ty + (bh - g.lineH(pp)) / 2, pp)
        hit(bx, ty, bx + bw, ty + bh, "cfPlay") { playList(al.tracks.map { lib.tracks[it] }, 0); openPlayer() }
        val cp = g.text(g.fonts.reg, 12f, C.TEXT3)
        g.drawTextRight(c, "${ci + 1} / $n", padR, ty + (bh - g.lineH(cp)) / 2, cp)
        }
        // input: drag to scroll, tap the middle to open, tap a side cover to bring it forward
        val spacing = s * (if (App.crimson) 1.12f else 0.26f)
        dragHit(0f, top, w, floor + g.dp(8f), "cf:$key") { x, _, phase ->
            val now = SystemClock.uptimeMillis()
            when (phase) {
                0 -> { cfDragKey = key; cfDragX0 = x; cfDragPos0 = st[0]; cfLastX = x; cfLastT = now; cfVel = 0f }
                1 -> {
                    st[0] = cfDragPos0 - (x - cfDragX0) / spacing
                    if (!loop) st[0] = st[0].coerceIn(-0.4f, n - 0.6f)
                    st[1] = st[0]
                    val dtm = (now - cfLastT).coerceAtLeast(1)
                    val v = -(x - cfLastX) / spacing / (dtm / 1000f)
                    cfVel = cfVel * 0.6f + v * 0.4f
                    cfLastX = x; cfLastT = now
                }
                else -> {
                    cfDragKey = null
                    val cur = kotlin.math.round(st[0])
                    if (abs(x - cfDragX0) < slop && phase == 2) {
                        when {
                            abs(x - cx) < s * 0.5f -> push(Scr(Kind.ALBUM, al.key))
                            x > cx -> st[1] = cur + 1 + ((x - cx - s * 0.5f) / (s * 0.17f)).toInt()
                            else -> st[1] = cur - 1 - ((cx - x - s * 0.5f) / (s * 0.17f)).toInt()
                        }
                    } else {
                        val fling = if (now - cfLastT > 120) 0f else cfVel * 0.22f
                        st[1] = kotlin.math.round(st[0] + fling)
                    }
                    if (!loop) st[1] = st[1].coerceIn(0f, (n - 1).toFloat())
                }
            }
            invalidate()
        }
    }

    private fun Covers_bucket(s: Float): Int = com.kasseta.player.Covers.bucket(s.toInt())

    private fun drawTrackList(c: Canvas, vTop: Float, vBot: Float): Float {
        val l = lib
        val rh = g.dp(62f)
        val s = tabScroll[2]
        val top = qualityChips(c, vTop + g.dp(10f) - s, vTop, vBot)
        val off = if (top > 0) top + g.dp(6f) else 0f
        val list = fTracks
        val first = max(0, ((s - off) / rh).toInt() - 1)
        for (i in first until list.size) {
            val y = vTop + g.dp(4f) + off + i * rh - s
            if (y > vBot) break
            val ti = list[i]
            trackRow(c, l.tracks[ti], "tr$i", y, rh, showCover = true, number = null, various = true, vTop = vTop, vBot = vBot,
                onTap = { playList(list.map { l.tracks[it] }, i) })
        }
        return off + list.size * rh + g.dp(12f)
    }

    private fun isCurrent(tr: Track) = engine.currentTrack()?.id == tr.id

    private fun trackRow(
        c: Canvas, tr: Track, key: String, y: Float, rh: Float, showCover: Boolean, number: String?, various: Boolean,
        vTop: Float, vBot: Float, x0: Float = padL, x1: Float = padR, onTap: () -> Unit,
    ) {
        val cur = isCurrent(tr)
        if (pressedKey == key) selectionBg(c, x0 - g.dp(8f), y, x1 - x0 + g.dp(16f), rh - g.dp(4f))
        var x = x0
        val cy = y + (rh - g.dp(4f)) / 2
        if (showCover) {
            val cs = g.dp(46f)
            cover(c, lib.indexOf(tr.id).let { if (it >= 0) lib.tracks[it].albumIdx else -1 }, x, cy - cs / 2, cs, g.dp(6f))
            if (cur) {
                g.rrect(c, x, cy - cs / 2, cs, cs, g.dp(6f), C.argb(150, 0x000000))
                g.eq(c, x + cs / 2 - g.eqWidth(g.dp(16f)) / 2, cy - g.dp(8f), g.dp(16f), C.ACCENT, engine.isPlaying, t)
            }
            x += cs + g.dp(14f)
        }
        if (number != null) {
            if (cur) g.eq(c, x + g.dp(4f), cy - g.dp(8f), g.dp(16f), C.ACCENT, engine.isPlaying, t)
            else {
                val pn = g.text(g.fonts.reg, 14f, C.TEXT3)
                g.drawTextRight(c, number, x + g.dp(22f), cy - g.lineH(pn) / 2, pn)
            }
            x += g.dp(36f)
        }
        val pd = g.text(g.fonts.reg, 12.5f, C.TEXT2)
        val dur = if (tr.durMs > 0) fmtTime(tr.durMs) else ""
        val dw = pd.measureText(dur)
        if (dur.isNotEmpty()) g.drawText(c, dur, x1 - dw, cy - g.lineH(pd) / 2, pd)
        val maxW = x1 - dw - g.dp(14f) - x
        val pt = g.text(g.fonts.semi, 15f, if (cur) C.ACCENT else C.TEXT_DIM)
        if (showCover || various) {
            val sub = if (showCover) "${tr.artist} · ${tr.album.ifBlank { Library.folderAlbumName(tr.dir) }}" else tr.artist
            val ps = g.text(g.fonts.reg, 12.5f, C.TEXT2)
            val th = g.lineH(pt) + g.lineH(ps)
            g.drawText(c, tr.title, x, cy - th / 2, pt, maxW)
            g.drawText(c, sub, x, cy - th / 2 + g.lineH(pt), ps, maxW)
        } else {
            g.drawText(c, tr.title, x, cy - g.lineH(pt) / 2, pt, maxW)
        }
        if (y + rh > vTop && y < vBot) hit(x0 - g.dp(8f), max(y, vTop), x1 + g.dp(8f), min(y + rh, vBot), key, long = { trackMenu(tr) }, tap = onTap)
    }

    private fun playList(tracks: List<Track>, index: Int, shuffle: Boolean = false) {
        engine.play(tracks, index, shuffle)
    }

    // ---------- artist ----------

    private fun drawArtist(c: Canvas, s: Scr) {
        val l = lib
        val ai = l.artistIndex(s.key)
        if (ai < 0) { backHeader(c, s.key, null); return }
        val ar = l.artists[ai]
        val vTop = contentTop(); val vBot = contentBottom()
        c.save(); c.clipRect(0f, vTop, width.toFloat(), vBot)
        val h = drawAlbumsTab(c, ar.albums, "ar:" + ar.name, s.scroll, vTop, vBot, false)
        c.restore()
        s.maxScroll = max(0f, h - (vBot - vTop))
        s.scroll = s.scroll.coerceIn(0f, s.maxScroll)
        val sub = plural(ar.albums.size, "альбом", "альбома", "альбомов") + " · " + plural(ar.trackCount, "трек", "трека", "треков")
        backHeader(c, ar.name, sub)
        drawMini(c)
    }

    // ---------- album ----------

    private fun albumTracks(al: Album): List<Track> = al.tracks.map { lib.tracks[it] }

    private fun drawAlbum(c: Canvas, s: Scr) {
        val l = lib
        val ai = l.albumIndex(s.key)
        if (ai < 0) { backHeader(c, "", null); return }
        val al = l.albums[ai]
        val tracks = albumTracks(al)
        val vTop = contentTop(); val vBot = contentBottom()
        val landscape = width > height * 1.15f
        val various = tracks.map { it.artist.lowercase() }.distinct().size > 1
        val multiDisc = tracks.map { it.disc }.distinct().size > 1

        c.save(); c.clipRect(0f, vTop, width.toFloat(), vBot)
        var y: Float
        val listX0: Float
        if (landscape) {
            // cover & info fixed on the left, track list scrolls on the right
            val cs = min((width - insetLeft - insetRight) * 0.36f, vBot - vTop - g.dp(120f)).coerceAtLeast(g.dp(120f))
            val lx = padL
            cover(c, ai, lx, vTop + g.dp(8f), cs, g.dp(12f))
            hit(lx, vTop, lx+cs, vTop+cs, "artwork") { albumMenu(ai) }
            var iy = vTop + g.dp(8f) + cs + g.dp(14f)
            val tp = g.text(g.fonts.bold, 19f, C.TEXT)
            for (line in g.wrap(al.name, tp, cs, 2)) { g.drawText(c, line, lx, iy, tp); iy += g.lineH(tp) }
            val ap = g.text(g.fonts.semi, 14f, C.ACCENT)
            g.drawText(c, al.artist, lx, iy + g.dp(2f), ap, cs)
            hit(lx, iy, lx + cs, iy + g.lineH(ap) + g.dp(4f), "albart") { goArtist(al.artist) }
            iy += g.lineH(ap) + g.dp(6f)
            g.drawText(c, albumMeta(al, tracks), lx, iy, g.text(g.fonts.reg, 12.5f, C.TEXT2), cs)
            listX0 = lx + cs + g.dp(20f)
            y = vTop + g.dp(4f) - s.scroll
            y = albumButtons(c, tracks, listX0, padR, y, vTop, vBot)
        } else {
            val cs = min(min(width - insetLeft - insetRight - g.dp(96f), g.dp(320f)), (vBot - vTop) * 0.5f)
            y = vTop + g.dp(8f) - s.scroll
            val cx = (insetLeft + width - insetRight) / 2
            cover(c, ai, cx - cs / 2, y, cs, g.dp(12f))
            if (y + cs > vTop) hit(cx-cs/2, max(y,vTop), cx+cs/2, min(y+cs,vBot), "artwork") { albumMenu(ai) }
            y += cs + g.dp(18f)
            val tp = g.text(g.fonts.bold, 22f, C.TEXT)
            for (line in g.wrap(al.name, tp, padR - padL, 2)) { g.drawTextCenter(c, line, cx, y, tp); y += g.lineH(tp) }
            val ap = g.text(g.fonts.semi, 15f, C.ACCENT)
            g.drawTextCenter(c, al.artist, cx, y + g.dp(4f), ap, padR - padL)
            val aw = min(ap.measureText(al.artist), padR - padL)
            if (y + g.lineH(ap) > vTop) hit(cx - aw / 2 - g.dp(8f), max(y, vTop), cx + aw / 2 + g.dp(8f), y + g.lineH(ap) + g.dp(8f), "albart") { goArtist(al.artist) }
            y += g.lineH(ap) + g.dp(10f)
            g.drawTextCenter(c, albumMeta(al, tracks), cx, y, g.text(g.fonts.reg, 13f, C.TEXT2), padR - padL)
            y += g.dp(20f)
            listX0 = padL
            y = albumButtons(c, tracks, padL, padR, y + g.dp(6f), vTop, vBot)
        }
        val headerEnd = y + s.scroll
        // tracks
        var disc = -1
        val rh = if (various) g.dp(62f) else g.dp(54f)
        for ((i, tr) in tracks.withIndex()) {
            if (multiDisc && tr.disc != disc) {
                disc = tr.disc
                if (y + g.dp(36f) > vTop && y < vBot) {
                    g.drawText(c, "Диск ${max(1, tr.disc)}", listX0 + g.dp(4f), y + g.dp(12f), g.text(g.fonts.semi, 13f, C.TEXT2))
                    g.fill.color = C.LINE
                    c.drawRect(listX0 + g.dp(4f), y + g.dp(34f), padR, y + g.dp(35f), g.fill)
                }
                y += g.dp(40f)
            }
            if (y + rh > vTop && y < vBot) {
                trackRow(c, tr, "at$i", y, rh, showCover = false, number = if (tr.trackNo > 0) tr.trackNo.toString() else "${i + 1}",
                    various = various, vTop = vTop, vBot = vBot, x0 = listX0, x1 = padR, onTap = { playList(tracks, i) })
            }
            y += rh
        }
        c.restore()
        val contentH = y + s.scroll - vTop + g.dp(16f)
        s.maxScroll = max(0f, contentH - (vBot - vTop))
        s.scroll = s.scroll.coerceIn(0f, s.maxScroll)
        val showTitle = !landscape && s.scroll > (headerEnd - vTop) * 0.45f
        backHeader(c, if (showTitle) al.name else "", if (showTitle) al.artist else null)
        drawMini(c)
    }

    private fun albumMeta(al: Album, tracks: List<Track>): String {
        val mins = ((al.durMs + 30000) / 60000).toInt()
        val dur = if (mins >= 60) "${mins / 60} ч ${mins % 60} мин" else "$mins мин"
        val fmts = tracks.map { it.formatName }.distinct()
        val q = if (fmts.size == 1) {
            val t0 = tracks[0]
            if (t0.dsdRate > 0) fmts[0] else "${fmts[0]} ${if (t0.bits > 0 && Track.isLossless(t0.codec)) "${t0.bits}/${Track.fmtKhz(t0.rate)}" else ""}".trim()
        } else "разные форматы"
        return listOf(if (al.year > 0) al.year.toString() else "", plural(tracks.size, "трек", "трека", "треков"), dur, q)
            .filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** Play / Shuffle buttons; returns y below them */
    private fun albumButtons(c: Canvas, tracks: List<Track>, x0: Float, x1: Float, y: Float, vTop: Float, vBot: Float): Float {
        val bh = g.dp(44f)
        val gap = g.dp(12f)
        val bw = min((x1 - x0 - gap) / 2, g.dp(170f))
        val total = bw * 2 + gap
        val bx = x0 + (x1 - x0 - total) / 2
        val pp = g.text(g.fonts.semi, 15f, C.TEXT)
        // play
        val k1 = "albplay"
        g.rrect(c, bx, y, bw, bh, bh / 2, if (pressedKey == k1) C.ACCENT2 else C.ACCENT)
        val lw1 = pp.measureText("Слушать") + g.dp(26f)
        g.iconPlay(c, bx + bw / 2 - lw1 / 2 + g.dp(8f), y + bh / 2, g.dp(15f), false, C.TEXT)
        g.drawText(c, "Слушать", bx + bw / 2 - lw1 / 2 + g.dp(26f), y + (bh - g.lineH(pp)) / 2, pp)
        if (y + bh > vTop && y < vBot) hit(bx, max(y, vTop), bx + bw, y + bh, k1) { playList(tracks, 0, false) }
        // shuffle
        val k2 = "albshuf"
        val sx = bx + bw + gap
        g.rrect(c, sx, y, bw, bh, bh / 2, if (pressedKey == k2) C.SEL else C.CHIP)
        pp.color = C.TEXT
        val lw2 = pp.measureText("Перемешать") + g.dp(28f)
        g.iconShuffle(c, sx + bw / 2 - lw2 / 2 + g.dp(9f), y + bh / 2, g.dp(18f), C.TEXT)
        g.drawText(c, "Перемешать", sx + bw / 2 - lw2 / 2 + g.dp(28f), y + (bh - g.lineH(pp)) / 2, pp)
        if (y + bh > vTop && y < vBot) hit(sx, max(y, vTop), sx + bw, y + bh, k2) {
            playList(tracks, (tracks.indices).random(), true)
        }
        return y + bh + g.dp(18f)
    }

    private fun goArtist(name: String) {
        if (lib.artistIndex(name) >= 0) push(Scr(Kind.ARTIST, name))
    }

    // ---------- search ----------

    private var query = ""
    private var resArtists = IntArray(0)
    private var resAlbums = IntArray(0)
    private var resTracks = IntArray(0)
    private var resTotalTracks = 0
    private var normLib: Library? = null
    private var normTrack = arrayOf<String>()
    private var normTitle = arrayOf<String>()
    private var searchFieldShown = false
    private val fieldRect = IntArray(4)

    fun openSearch() {
        if (topScr.kind == Kind.SEARCH) return
        query = ""
        runSearch()
        host.setSearchText("")
        push(Scr(Kind.SEARCH))
    }

    private fun norm(s: String): String = s.lowercase().replace('ё', 'е')

    /** called by the activity when the text field changes */
    fun setQuery(q: String) {
        query = q
        runSearch()
        topScr.let { if (it.kind == Kind.SEARCH) it.scroll = 0f }
        invalidate()
    }

    private fun runSearch() {
        val l = lib
        if (normLib !== l) {
            normLib = l
            normTitle = Array(l.tracks.size) { norm(l.tracks[it].title) }
            normTrack = Array(l.tracks.size) { val t = l.tracks[it]; norm(t.title + " " + t.artist + " " + t.album + " " + t.albumArtist) }
        }
        val words = norm(query).split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) { resArtists = IntArray(0); resAlbums = IntArray(0); resTracks = IntArray(0); resTotalTracks = 0; return }
        fun matches(h: String) = words.all { h.contains(it) }
        val q0 = words.joinToString(" ")
        fun rank(name: String) = if (name.startsWith(q0)) 0 else if (name.contains(" $q0")) 1 else 2
        resArtists = l.artists.indices.filter { matches(norm(l.artists[it].name)) }
            .sortedBy { rank(norm(l.artists[it].name)) }.take(8).toIntArray()
        resAlbums = l.albums.indices.filter { matches(norm(l.albums[it].name + " " + l.albums[it].artist + " " + l.albums[it].year)) }
            .sortedBy { rank(norm(l.albums[it].name)) }.take(20).toIntArray()
        val tr = l.tracksByTitle.filter { matches(normTrack[it]) }
        resTotalTracks = tr.size
        resTracks = tr.sortedBy { rank(normTitle[it]) }.take(200).toIntArray()
    }

    private fun updateSearchField() {
        val want = topScr.kind == Kind.SEARCH && trProgress >= 1f && sheet == null
        val x = (insetLeft + g.dp(56f) + g.dp(34f)).toInt()
        val h = g.dp(44f).toInt()
        val y = (insetTop + (headerH - h) / 2).toInt()
        val w = (width - insetRight - g.dp(16f) - g.dp(40f) - x).toInt()
        if (want != searchFieldShown || (want && (fieldRect[0] != x || fieldRect[1] != y || fieldRect[2] != w))) {
            searchFieldShown = want
            fieldRect[0] = x; fieldRect[1] = y; fieldRect[2] = w; fieldRect[3] = h
            post { host.searchField(want, x, y, w, h) }
        }
    }

    private fun sectionHeader(c: Canvas, title: String, y: Float, vTop: Float, vBot: Float) {
        if (y + g.dp(36f) < vTop || y > vBot) return
        val p = g.text(g.fonts.semi, 12.5f, C.TEXT3)
        p.letterSpacing = 0.08f
        g.drawText(c, title.uppercase(), padL, y + g.dp(14f), p)
        p.letterSpacing = 0f
    }

    private fun drawSearch(c: Canvas, s: Scr) {
        val l = lib
        if (normLib !== l) runSearch()
        val vTop = contentTop(); val vBot = contentBottom()
        c.save(); c.clipRect(0f, vTop, width.toFloat(), vBot)
        var y = vTop + g.dp(4f) - s.scroll
        if (query.isBlank()) {
            val p = g.text(g.fonts.reg, 14.5f, C.TEXT2)
            g.drawTextCenter(c, "Ищите по названию трека, альбома или исполнителя", width / 2f, vTop + g.dp(60f), p, padR - padL)
        } else if (resArtists.isEmpty() && resAlbums.isEmpty() && resTracks.isEmpty()) {
            g.drawTextCenter(c, "Ничего не нашлось", width / 2f, vTop + g.dp(60f), g.text(g.fonts.semi, 16f, C.TEXT2), padR - padL)
        }
        if (resArtists.isNotEmpty()) {
            sectionHeader(c, "Исполнители", y, vTop, vBot); y += g.dp(40f)
            val rh = g.dp(64f)
            for (ai in resArtists) {
                if (y + rh > vTop && y < vBot) {
                    val ar = l.artists[ai]
                    val key = "sar$ai"
                    if (pressedKey == key) selectionBg(c, insetLeft + g.dp(8f), y, width - insetLeft - insetRight - g.dp(16f), rh - g.dp(4f))
                    val av = g.dp(46f)
                    val ay = y + (rh - g.dp(4f) - av) / 2
                    cover(c, ar.albums[0], padL, ay, av, av / 2)
                    val tx = padL + av + g.dp(14f)
                    g.drawText(c, ar.name, tx, ay + g.dp(2f), g.text(g.fonts.semi, 16f, C.TEXT_DIM), padR - tx)
                    g.drawText(c, plural(ar.albums.size, "альбом", "альбома", "альбомов") + " · " + plural(ar.trackCount, "трек", "трека", "треков"),
                        tx, ay + g.dp(25f), g.text(g.fonts.reg, 13f, C.TEXT2), padR - tx)
                    hit(0f, max(y, vTop), width.toFloat(), min(y + rh, vBot), key, long = { artistMenu(ar.name) }) { push(Scr(Kind.ARTIST, ar.name)) }
                }
                y += rh
            }
            y += g.dp(8f)
        }
        if (resAlbums.isNotEmpty()) {
            sectionHeader(c, "Альбомы", y, vTop, vBot); y += g.dp(40f)
            val rh = g.dp(68f)
            for (ai in resAlbums) {
                if (y + rh > vTop && y < vBot) {
                    val al = l.albums[ai]
                    val key = "sal$ai"
                    if (pressedKey == key) selectionBg(c, insetLeft + g.dp(8f), y, width - insetLeft - insetRight - g.dp(16f), rh - g.dp(4f))
                    val cs = g.dp(52f)
                    val cy0 = y + (rh - g.dp(4f) - cs) / 2
                    cover(c, ai, padL, cy0, cs, g.dp(6f))
                    val tx = padL + cs + g.dp(14f)
                    g.drawText(c, al.name, tx, cy0 + g.dp(4f), g.text(g.fonts.semi, 15.5f, if (ai == currentAlbumIdx()) C.ACCENT else C.TEXT_DIM), padR - tx)
                    val sub = if (al.year > 0) "${al.artist} · ${al.year}" else al.artist
                    g.drawText(c, sub, tx, cy0 + g.dp(27f), g.text(g.fonts.reg, 13f, C.TEXT2), padR - tx)
                    hit(0f, max(y, vTop), width.toFloat(), min(y + rh, vBot), key, long = { albumMenu(ai) }) { push(Scr(Kind.ALBUM, al.key)) }
                }
                y += rh
            }
            y += g.dp(8f)
        }
        if (resTracks.isNotEmpty()) {
            val title = if (resTotalTracks > resTracks.size) "Треки · ${resTracks.size} из $resTotalTracks" else "Треки · $resTotalTracks"
            sectionHeader(c, title, y, vTop, vBot); y += g.dp(40f)
            val rh = g.dp(62f)
            val list = resTracks
            for ((i, ti) in list.withIndex()) {
                if (y + rh > vTop && y < vBot) trackRow(c, l.tracks[ti], "str$i", y, rh, showCover = true, number = null, various = true,
                    vTop = vTop, vBot = vBot, onTap = { playList(list.map { l.tracks[it] }, i) })
                y += rh
            }
        }
        c.restore()
        val contentH = y + s.scroll - vTop + g.dp(16f)
        s.maxScroll = max(0f, contentH - (vBot - vTop))
        s.scroll = s.scroll.coerceIn(0f, s.maxScroll)
        // header with the field (the text itself is a real EditText placed on top by the activity)
        val y0 = insetTop
        g.fill.color = C.BG
        c.drawRect(0f, 0f, width.toFloat(), y0 + headerH, g.fill)
        val cy = y0 + headerH / 2
        if (pressedKey == "back") g.circle(c, insetLeft + g.dp(28f), cy, g.dp(20f), C.SEL)
        g.iconBack(c, insetLeft + g.dp(28f), cy, g.dp(22f), C.TEXT2)
        hit(0f, y0, insetLeft + g.dp(56f), y0 + headerH, "back") { back() }
        val fx0 = insetLeft + g.dp(56f); val fx1 = width - insetRight - g.dp(16f)
        g.rrect(c, fx0, cy - g.dp(21f), fx1 - fx0, g.dp(42f), g.dp(21f), C.SURF2)
        g.iconSearch(c, fx0 + g.dp(20f), cy, g.dp(18f), C.TEXT3)
        if (query.isNotEmpty()) {
            val bx = fx1 - g.dp(20f)
            g.iconClose(c, bx, cy, g.dp(16f), C.TEXT2)
            hit(bx - g.dp(20f), y0, fx1, y0 + headerH, "qclear") { host.setSearchText("") }
        }
        drawMini(c)
    }

    // ---------- queue ----------

    private fun drawQueue(c: Canvas, s: Scr) {
        val q = engine.queueTracks
        val ord = engine.playingOrder()
        val curPos = engine.currentQueuePos()
        val vTop = contentTop(); val vBot = contentBottom()
        val rh = g.dp(58f)
        if (pendingQueueScroll && curPos >= 0) {
            pendingQueueScroll = false
            s.maxScroll = max(0f, ord.size * rh + g.dp(12f) - (vBot - vTop))
            s.scroll = (curPos * rh - (vBot - vTop) / 3).coerceIn(0f, s.maxScroll)
        }
        c.save(); c.clipRect(0f, vTop, width.toFloat(), vBot)
        val first = max(0, (s.scroll / rh).toInt() - 1)
        for (p in first until ord.size) {
            val y = vTop + g.dp(4f) + p * rh - s.scroll
            if (y > vBot) break
            val tr = q.getOrNull(ord[p]) ?: continue
            val num = if (p < curPos) "·" else "${p + 1}"
            trackRow(c, tr, "q$p", y, rh, showCover = false, number = num, various = true, vTop = vTop, vBot = vBot,
                onTap = { engine.jump(p); if (!engine.isPlaying) engine.resume() })
        }
        c.restore()
        s.maxScroll = max(0f, ord.size * rh + g.dp(12f) - (vBot - vTop))
        s.scroll = s.scroll.coerceIn(0f, s.maxScroll)
        scrollbar(c, s.scroll, s.maxScroll, vTop, vBot)
        backHeader(c, "Очередь", plural(ord.size, "трек", "трека", "треков"))
        drawMini(c)
    }

    // ---------- mini player ----------

    private fun drawMini(c: Canvas) {
        val tr = engine.currentTrack() ?: return
        val y = height - insetBottom - miniH
        if (portraitCrimson) {
            val w = width.toFloat()
            val cy = y + miniH/2
            g.rrect(c,0f,y,w,miniH,0f,C.BG)
            cover(c,App.albumOf(tr),w*.035f,cy-w*.056f,w*.112f,w*.056f)
            g.drawText(c,tr.title,w*.18f,cy-w*.051f,g.text(g.fonts.semi,13f,C.TEXT),w*.36f)
            g.drawText(c,tr.artist,w*.18f,cy+w*.005f,g.text(g.fonts.reg,11f,C.TEXT2),w*.36f)
            hit(0f,y,w*.56f,y+miniH,"mini") { openPlayer() }
            g.iconSkip(c,w*.63f,cy,w*.063f,false,C.TEXT)
            g.iconPlay(c,w*.77f,cy,w*.07f,engine.isPlaying,C.TEXT)
            g.iconSkip(c,w*.91f,cy,w*.063f,true,C.TEXT)
            hit(w*.56f,y,w*.7f,y+miniH,"miniPrev") { engine.prev() }
            hit(w*.7f,y,w*.84f,y+miniH,"miniPlay") { engine.toggle() }
            hit(w*.84f,y,w,y+miniH,"miniNext") { engine.next() }
            return
        }
        g.fill.color = if (App.crimson) C.SURF else C.hex(0x0C0C0E)
        c.drawRect(0f, y, width.toFloat(), height.toFloat(), g.fill)
        g.fill.color = C.LINE
        c.drawRect(0f, y, width.toFloat(), y + 1, g.fill)
        val p = progress()
        g.fill.color = C.ACCENT
        c.drawRect(0f, y, width * p, y + g.dp(2f), g.fill)
        val cs = g.dp(44f)
        val cx = padL
        val cy = y + (miniH - cs) / 2
        if (pressedKey == "mini") { g.fill.color = C.SEL; c.drawRect(0f, y + 2, width.toFloat(), height.toFloat(), g.fill) }
        cover(c, App.albumOf(tr), cx, cy, cs, if (App.crimson) cs / 2 else g.dp(6f))
        val bx = width - insetRight - g.dp(36f)
        val px = bx - g.dp(52f)
        val tx = cx + cs + g.dp(12f)
        val maxW = px - g.dp(26f) - tx
        val pt = g.text(g.fonts.semi, 14.5f, C.TEXT)
        val ps = g.text(g.fonts.reg, 12.5f, C.TEXT2)
        val th = g.lineH(pt) + g.lineH(ps)
        val my = y + miniH / 2
        g.drawText(c, tr.title, tx, my - th / 2, pt, maxW)
        g.drawText(c, tr.artist, tx, my - th / 2 + g.lineH(pt), ps, maxW)
        hit(0f, y, px - g.dp(26f), height.toFloat(), "mini") { openPlayer() }
        // play/pause
        val playing = engine.isPlaying
        g.circle(c, px, my, g.dp(21f), if (pressedKey == "miniplay") C.ACCENT2 else if (playing) C.ACCENT else C.CHIP)
        g.iconPlay(c, px + if (playing) 0f else g.dp(1.5f), my, g.dp(17f), playing, C.TEXT)
        hit(px - g.dp(26f), y, px + g.dp(26f), height.toFloat(), "miniplay") { engine.toggle() }
        if (pressedKey == "mininext") g.circle(c, bx, my, g.dp(20f), C.SEL)
        g.iconSkip(c, bx, my, g.dp(17f), true, C.TEXT2)
        hit(bx - g.dp(26f), y, width.toFloat(), height.toFloat(), "mininext") { engine.next() }
    }

    // ---------- player ----------

    private val viz by lazy { Viz(g) }

    private fun vizName(m: Int) = when (m) { Viz.VU -> "стрелки"; Viz.SPECTRUM -> "спектр"; Viz.SCOPE -> "осциллограф"; else -> "выкл" }

    /** player: show the lyrics instead of the cassette / CD */
    private var showLyrics = false
    private val vizH get() = if (width > height * 1.15f) g.dp(42f) else g.dp(52f)
    private var lyrScroll = -1f
    private var lyrKey = ""
    private var lyrManualUntil = 0L
    private var lyrDragY = 0f
    private var lyrDragStart = 0f
    private var lyrDragMoved = false
    private var lyrLast = 0L
    private class LyrRow(val text: List<String>, val y: Float, val h: Float, val line: Int)
    private var lyrRows: List<LyrRow> = emptyList()
    private var lyrTotal = 0f

    private fun drawPlayer(c: Canvas) {
        val tr = engine.currentTrack()
        if (tr != null && portraitCrimson && showLyrics && com.kasseta.player.Lyrics.loaded(tr) && com.kasseta.player.Lyrics.get(tr)==null) showLyrics=false
        if (tr != null && portraitCrimson && !showLyrics && App.vizMode == Viz.OFF) {
            crimsonPlayer(c,tr)
            return
        }
        val w = width.toFloat()
        val y0 = insetTop
        val landscape = width > height * 1.15f
        val bottom = height - insetBottom - g.dp(if (landscape) 10f else 14f)
        // landscape: the picture takes the whole left side, header and info live on the right
        val vx: Float; val vy: Float; val vw: Float; val vh: Float
        val ix0: Float; val ix1: Float
        if (landscape) {
            vx = insetLeft + g.dp(12f); vy = y0 + g.dp(10f)
            vw = (w - insetLeft - insetRight) * 0.56f - g.dp(12f); vh = bottom - vy
            ix0 = vx + vw + g.dp(24f); ix1 = w - insetRight - g.dp(22f)
        } else {
            vx = insetLeft + g.dp(6f); vw = w - insetLeft - insetRight - g.dp(12f)
            vy = y0 + headerH + g.dp(2f)
            vh = max(g.dp(150f), bottom - vy - g.dp(262f) - (if (App.vizMode != Viz.OFF) vizH + g.dp(18f) else 0f))
            ix0 = padL; ix1 = padR
        }
        // header
        val hx0 = if (landscape) ix0 - g.dp(30f) else insetLeft
        val cy = y0 + headerH / 2
        if (pressedKey == "back") g.circle(c, hx0 + g.dp(28f), cy, g.dp(20f), C.SEL)
        g.iconDown(c, hx0 + g.dp(28f), cy, g.dp(22f), C.TEXT2)
        hit(hx0, y0, hx0 + g.dp(52f), y0 + headerH, "back") { back() }
        val rx = hx0 + g.dp(74f)
        if (pressedKey == "rotate") g.circle(c, rx, cy, g.dp(20f), C.SEL)
        g.iconRotate(c, rx, cy, g.dp(22f), !App.landscape, C.TEXT2)
        hit(rx - g.dp(22f), y0, rx + g.dp(22f), y0 + headerH, "rotate") { App.landscape = !App.landscape; host.applyOrientation() }
        val qx = width - insetRight - g.dp(76f)
        val lx = qx - g.dp(46f)
        val hp = g.text(g.fonts.semi, 11.5f, C.TEXT3)
        hp.letterSpacing = 0.12f
        if (!landscape) g.drawTextCenter(c, "СЕЙЧАС ИГРАЕТ", (rx + lx) / 2, cy - g.lineH(hp) / 2, hp, lx - rx - g.dp(44f))
        hp.letterSpacing = 0f
        if (pressedKey == "queue") g.circle(c, qx, cy, g.dp(20f), C.SEL)
        g.iconQueue(c, qx, cy, g.dp(20f), C.TEXT2)
        hit(qx - g.dp(22f), y0, qx + g.dp(22f), y0 + headerH, "queue") { push(Scr(Kind.QUEUE)) }
        menuButton(c, cy)
        // lyrics button: bright when the song has lyrics, accent when they are shown
        val lyr = tr?.let { com.kasseta.player.Lyrics.get(it) }
        if (tr != null && !com.kasseta.player.Lyrics.loaded(tr)) com.kasseta.player.Lyrics.load(tr) { invalidate() }
        val lyrOn = showLyrics && lyr != null
        if (pressedKey == "lyrics") g.circle(c, lx, cy, g.dp(20f), C.SEL)
        g.iconLyrics(c, lx, cy, g.dp(22f), if (lyrOn) C.ACCENT else if (lyr != null) C.TEXT2 else C.hex(0x3A3A40))
        hit(lx - g.dp(22f), y0, lx + g.dp(22f), y0 + headerH, "lyrics") {
            if (lyr == null) {
                if (tr != null && !com.kasseta.player.Lyrics.loaded(tr)) toast("Ищу текст…")
                else if (tr != null) openSheet(Sheet("Текста нет", "Рядом с песней нет файла .lrc, и в тегах текста тоже нет", listOf(
                    SheetItem("Найти текст в интернете") { openLyricsPicker(tr) },
                ), closeOnTap = true))
            }
            else { showLyrics = !showLyrics; lyrScroll = -1f; invalidate() }
        }

        if (tr == null) {
            g.drawTextCenter(c, "Ничего не играет", w / 2, height / 2f, g.text(g.fonts.semi, 18f, C.TEXT2))
            return
        }
        val albumIdx = App.albumOf(tr)
        val al = lib.albums.getOrNull(albumIdx)
        val title = tr.title
        val sub = "${tr.artist}  ·  ${tr.album.ifBlank { al?.name ?: "" }}"
        val prog = progress()
        // the part of the picture box actually used, so the info can sit right under it
        val typed = !tr.codec.startsWith("mp3")
        var usedTop = vy; var usedBot = vy + vh
        if (lyrOn) {
            drawLyricsPanel(c, lyr!!, vx, vy, vw, vh, landscape)
        } else if (staticCover) {
            val size = min(vw * 0.9f, vh)
            usedTop = vy + (vh - size) / 2
            usedBot = usedTop + size
            cover(c, albumIdx, vx + (vw - size) / 2, usedTop, size, 0f)
            if (!App.crimson) hit(vx, usedTop, vx + vw, usedBot, "visual") { nextVisual() }
            else hit(vx, usedTop, vx + vw, usedBot, "visual") { trackMenu(tr) }
        } else {
            val va = viewAnim
            val cw = min(vh * Cassette.CW / Cassette.CH, vw)
            val chh = cw * Cassette.CH / Cassette.CW
            // CD: in portrait a bigger case, the disc slides out a shorter way
            val discCompact = !landscape
            val tapeH = chh
            val discH = disc.height(vw, vh, discCompact)
            val usedH = (1f - va) * tapeH + va * discH
            if (!landscape) { usedTop = vy + (vh - usedH) * 0.12f; usedBot = usedTop + usedH }
            // portrait: the picture sits a bit above the middle of its box
            val shiftY = if (landscape) 0f else usedTop - (vy + (vh - usedH) / 2)
            c.save()
            c.translate(0f, shiftY)
            if (va < 1f) {
                val sc = 1f - 0.06f * va
                c.save()
                c.scale(sc, sc, vx + vw / 2, vy + vh / 2)
                if (va > 0f) c.saveLayerAlpha(vx - g.dp(8f), vy - g.dp(8f), vx + vw + g.dp(8f), vy + vh + g.dp(8f), ((1f - va) * 255).toInt())
                val (style, tag) = tapeFor(tr)
                cassette.draw(c, vx + (vw - cw) / 2, vy + (vh - chh) / 2, cw, prog, title, sub, reelL, reelR, style, tag, typed)
                if (va > 0f) c.restore()
                c.restore()
            }
            if (va > 0f) {
                val bmp = if (albumIdx >= 0) com.kasseta.player.Covers.get(lib, albumIdx, (min(vh * 0.94f, vw * 0.9f)).toInt()) else null
                val sc = 0.94f + 0.06f * va
                c.save()
                c.scale(sc, sc, vx + vw / 2, vy + vh / 2)
                if (va < 1f) c.saveLayerAlpha(vx - g.dp(8f), vy - g.dp(8f), vx + vw + g.dp(8f), vy + vh + g.dp(8f), (va * 255).toInt())
                disc.draw(c, vx, vy, vw, vh, bmp, al?.name ?: tr.album, discAngle, discOut, discCompact)
                if (va < 1f) c.restore()
                c.restore()
            }
            c.restore()
            hit(vx, usedTop, vx + vw, usedBot, "visual") { nextVisual() }
        }
        // info block: right under the picture in portrait, centred on the right in landscape
        val vizOn = App.vizMode != Viz.OFF
        val stripH = if (!vizOn) 0f else if (landscape) vizH + g.dp(12f) else vizH + g.dp(18f)
        val infoH = g.dp(250f) + stripH
        var iy = if (landscape) max(y0 + headerH, y0 + headerH + (bottom - y0 - headerH - infoH) / 2)
        else if (lyrOn) vy + vh + g.dp(16f)
        else usedBot + min(g.dp(30f), max(g.dp(14f), (bottom - usedBot - infoH) * 0.4f))
        // visualizer strip; a tap switches the style, the menu turns it off
        if (vizOn) {
            val sx0 = if (landscape) ix0 else insetLeft + g.dp(18f)
            val sx1 = if (landscape) ix1 else w - insetRight - g.dp(18f)
            val moving = viz.draw(c, engine, App.vizMode, sx0, iy, sx1 - sx0, vizH)
            if (moving) postInvalidateOnAnimation()
            hit(sx0, iy - g.dp(6f), sx1, iy + vizH + g.dp(6f), "viz") {
                App.vizMode = App.vizMode % 3 + 1
                toast("Визуализатор: " + vizName(App.vizMode))
                invalidate()
            }
            iy += stripH
        }

        // titles
        val icx = (ix0 + ix1) / 2
        val iw = ix1 - ix0
        if (App.crimson && !landscape) {
            val fav = Playlists.isFavorite(tr.id)
            val heart = ix0 + g.dp(19f)
            g.drawTextCenter(c, if (fav) "♥" else "♡", heart, iy, g.text(g.fonts.reg, 22f, if (fav) C.ACCENT else C.TEXT))
            hit(ix0, iy-g.dp(8f), ix0+g.dp(44f), iy+g.dp(34f), "favorite") {
                Playlists.toggle(Playlists.favorites, tr.id)
                invalidate()
            }
            g.iconMenu(c, ix1-g.dp(18f), iy+g.dp(12f), g.dp(18f), C.TEXT)
            hit(ix1-g.dp(44f), iy-g.dp(8f), ix1, iy+g.dp(34f), "details") { trackMenu(tr) }
            g.drawTextCenter(c, tr.qualityLine, icx, iy+g.dp(6f), g.text(g.fonts.reg,12f,C.TEXT2), iw-g.dp(90f))
            iy += g.dp(42f)
            g.drawTextCenter(c, tr.title, icx, iy, g.text(g.fonts.bold,20f,C.TEXT), iw)
            iy += g.dp(29f)
            g.drawTextCenter(c, tr.artist, icx, iy, g.text(g.fonts.reg,15f,C.TEXT2), iw)
            if (al != null) hit(ix0,iy,ix1,iy+g.dp(32f),"pal") { push(Scr(Kind.ALBUM, al.key)) }
            iy += g.dp(36f)
        } else {
            val tp = g.text(g.fonts.bold, 22f, C.TEXT)
            g.drawTextCenter(c, tr.title, icx, iy, tp, iw)
            iy += g.lineH(tp) + g.dp(2f)
            val sp = g.text(g.fonts.semi, 14.5f, C.ACCENT2)
            val subLine = if (App.crimson) tr.artist else "${tr.artist}  —  ${tr.album.ifBlank { al?.name ?: "" }}"
            g.drawTextCenter(c, subLine, icx, iy, sp, iw)
            if (al != null) hit(ix0, iy - g.dp(4f), ix1, iy + g.lineH(sp) + g.dp(4f), "pal") { push(Scr(Kind.ALBUM, al.key)) }
            iy += g.lineH(sp) + g.dp(10f)
            // format badge + output line
            val qp = g.text(g.fonts.semi, 11.5f, C.TEXT)
            val fmt = tr.formatName
            val qual = tr.qualityLine.removePrefix("$fmt · ")
            val bw = qp.measureText(fmt) + g.dp(14f)
            val qr = g.text(g.fonts.reg, 12.5f, C.TEXT2)
            val qw = bw + g.dp(8f) + qr.measureText(qual)
            val bx = icx - qw / 2
            val bh = g.dp(20f)
            g.rrect(c, bx, iy, bw, bh, g.dp(6f), if (tr.dsdRate > 0 || Track.isLossless(tr.codec)) C.hex(0x3A1220) else C.CHIP)
            qp.color = if (tr.dsdRate > 0 || Track.isLossless(tr.codec)) C.ACCENT2 else C.TEXT
            g.drawText(c, fmt, bx + g.dp(7f), iy + (bh - g.lineH(qp)) / 2, qp)
            g.drawText(c, qual, bx + bw + g.dp(8f), iy + (bh - g.lineH(qr)) / 2, qr)
            iy += bh + g.dp(6f)
            // landscape with the visualizer: no room for the output line
            if (!(landscape && vizOn)) {
                val out = engine.outputLine
                if (out.isNotEmpty()) g.drawTextCenter(c, out, icx, iy, g.text(g.fonts.reg, 11.5f, C.TEXT3), iw)
                iy += g.dp(26f)
            } else iy += g.dp(8f)
        }

        // progress
        val dur = tr.durMs
        val pos = if (scanDir != 0) scanPos.toLong() else if (seekDrag >= 0) (seekDrag * dur).toLong() else engine.positionMs()
        val px0 = ix0; val px1 = ix1
        val by = iy + g.dp(6f)
        val bar = g.dp(if (App.crimson) 1f else 2f)
        g.rrect(c, px0, by - bar, px1 - px0, bar*2, bar, C.hex(0x2A2A2F))
        val pw = (px1 - px0) * prog
        if (pw > 0) g.rrect(c, px0, by - bar, max(pw, bar*2), bar*2, bar, C.ACCENT)
        g.circle(c, px0 + pw, by, if (seekDrag >= 0) g.dp(9f) else g.dp(if (App.crimson) 4f else 7f), if (App.crimson) C.ACCENT else C.TEXT)
        val tpp = g.text(g.fonts.reg, 12f, C.TEXT2)
        g.drawText(c, fmtTime(pos), px0, by + g.dp(12f), tpp)
        g.drawTextRight(c, if (dur > 0) fmtTime(dur) else "–:––", px1, by + g.dp(12f), tpp)
        dragHit(px0 - g.dp(12f), by - g.dp(22f), px1 + g.dp(12f), by + g.dp(22f), "seek") { x, _, phase ->
            val f = ((x - px0) / (px1 - px0)).coerceIn(0f, 1f)
            when (phase) {
                0, 1 -> seekDrag = f
                2 -> { engine.seekTo((f * dur).toLong()); seekDrag = -1f }
                else -> seekDrag = -1f
            }
            invalidate()
        }
        iy = by + g.dp(46f)

        // controls
        val ccy = iy + g.dp(30f)
        playerControls(c,icx,iw,ccy)
    }

    private fun playerControls(c: Canvas, icx: Float, iw: Float, ccy: Float) {
        val span = min(iw - g.dp(24f), g.dp(320f))
        val cx0 = icx - span / 2
        val step = span / 4
        val xs = FloatArray(5) { cx0 + it * step }
        if (App.crimson) { xs[0] = cx0 + span; xs[4] = cx0 }
        // shuffle
        controlButton(c, xs[0], ccy, "shuf", g.dp(22f)) { engine.setShuffle(!engine.shuffle); toast(if (engine.shuffle) "Перемешивание включено" else "Перемешивание выключено") }
        g.iconShuffle(c, xs[0], ccy, g.dp(22f), if (engine.shuffle) C.ACCENT else C.TEXT2)
        if (engine.shuffle) g.circle(c, xs[0], ccy + g.dp(17f), g.dp(2f), C.ACCENT)
        controlButton(c, xs[1], ccy, "prev", g.dp(24f), hold = -1) { engine.prev() }
        g.iconSkip(c, xs[1], ccy, g.dp(26f), false, C.TEXT)
        // play
        val playing = engine.isPlaying || (scanDir != 0 && scanWasPlaying)
        if (!App.crimson) g.circle(c, xs[2], ccy, g.dp(34f), if (pressedKey == "play") C.ACCENT2 else C.ACCENT)
        g.iconPlay(c, xs[2] + if (playing) 0f else g.dp(2f), ccy, if(portraitCrimson) width*.092f else g.dp(28f), playing, C.TEXT)
        hit(xs[2] - g.dp(38f), ccy - g.dp(38f), xs[2] + g.dp(38f), ccy + g.dp(38f), "play") { engine.toggle() }
        controlButton(c, xs[3], ccy, "next", g.dp(24f), hold = 1) { engine.next() }
        g.iconSkip(c, xs[3], ccy, g.dp(26f), true, C.TEXT)
        val rep = engine.repeat
        controlButton(c, xs[4], ccy, "rep", g.dp(22f)) {
            engine.cycleRepeat()
            toast(when (engine.repeat) { Engine.Repeat.OFF -> "Повтор выключен"; Engine.Repeat.ALL -> "Повтор очереди"; Engine.Repeat.ONE -> "Повтор трека" })
        }
        g.iconRepeat(c, xs[4], ccy, g.dp(22f), rep == Engine.Repeat.ONE, if (rep != Engine.Repeat.OFF) C.ACCENT else C.TEXT2)
        if (rep != Engine.Repeat.OFF) g.circle(c, xs[4], ccy + g.dp(17f), g.dp(2f), C.ACCENT)
    }

    /** lyrics in the picture box: timed ones follow the song, plain ones scroll by finger */
    private fun drawLyricsPanel(c: Canvas, lyr: com.kasseta.player.Lyrics, x: Float, y: Float, w: Float, h: Float, landscape: Boolean) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lyrLast == 0L) 0f else min(0.1f, (now - lyrLast) / 1000f)
        lyrLast = now
        val tr = engine.currentTrack() ?: return
        val pad = g.dp(14f)
        val tw = w - 2 * pad
        val size = if (landscape) 19f else 20f
        val pBold = g.text(g.fonts.bold, size, C.TEXT)
        val pNorm = g.text(g.fonts.semi, size, C.TEXT)
        val lh = g.lineH(pBold)
        val gap = g.dp(if (lyr.synced) 14f else 6f)
        // layout (wrapped with the bold face so lines do not jump when they light up)
        val key = "${tr.id}|${tw.toInt()}|$size"
        if (key != lyrKey) {
            var yy = 0f
            val rows = ArrayList<LyrRow>()
            for ((i, l) in lyr.lines.withIndex()) {
                if (l.text.isEmpty()) {
                    val hh = if (lyr.synced) lh * 0.6f else lh * 0.5f
                    rows.add(LyrRow(emptyList(), yy, hh, i)); yy += hh + gap; continue
                }
                val parts = g.wrap(l.text, pBold, tw, 6)
                val hh = parts.size * lh
                rows.add(LyrRow(parts, yy, hh, i)); yy += hh + gap
            }
            lyrRows = rows; lyrTotal = yy; lyrKey = key; lyrScroll = -1f
        }
        val pos = if (scanDir != 0) scanPos.toLong() else if (seekDrag >= 0) (seekDrag * tr.durMs).toLong() else engine.positionMs()
        val cur = lyr.lineAt(pos)
        val maxScroll = max(0f, lyrTotal - h * 0.5f)
        var animating = false
        if (lyr.synced && now > lyrManualUntil) {
            val row = lyrRows.getOrNull(max(0, cur))
            val target = if (row == null) 0f else (row.y + row.h / 2 - h * 0.40f).coerceIn(-h * 0.40f, maxScroll)
            if (lyrScroll < -h) lyrScroll = target
            val d = target - lyrScroll
            if (abs(d) > 0.5f) { lyrScroll += d * min(1f, dt * 7f); animating = true } else lyrScroll = target
        } else {
            if (lyrScroll < -h) lyrScroll = 0f
            lyrScroll = lyrScroll.coerceIn(if (lyr.synced) -h * 0.4f else 0f, max(0f, lyrTotal - h + g.dp(24f)))
        }
        c.save()
        c.clipRect(x, y, x + w, y + h)
        for (row in lyrRows) {
            val ry = y + g.dp(10f) + row.y - lyrScroll
            if (ry + row.h < y || ry > y + h) continue
            if (row.text.isEmpty()) {
                if (lyr.synced && row.line == cur) {
                    // instrumental pause: three soft dots
                    for (k in 0..2) g.circle(c, x + w / 2 + (k - 1) * g.dp(12f), ry + row.h / 2, g.dp(3f), C.withAlpha(C.TEXT, 200))
                }
                continue
            }
            val alpha: Int; val paint: android.text.TextPaint
            if (!lyr.synced) { alpha = 225; paint = pNorm }
            else {
                val dist = if (cur < 0) row.line + 1 else row.line - cur
                alpha = when { dist == 0 -> 255; dist < 0 -> 70; dist == 1 -> 140; else -> 95 }
                paint = if (dist == 0) pBold else pNorm
            }
            paint.color = C.withAlpha(if (lyr.synced && row.line == cur) C.TEXT else C.hex(0xC9C9CF), alpha)
            for ((k, t) in row.text.withIndex()) {
                val ly = ry + k * lh
                if (landscape) g.drawText(c, t, x + pad, ly, paint) else g.drawTextCenter(c, t, x + w / 2, ly, paint)
            }
        }
        c.restore()
        // soft edges
        val fe = g.dp(36f)
        g.vgrad(c, x, y, w, fe, 0f, C.BG, C.withAlpha(C.BG, 0))
        g.vgrad(c, x, y + h - fe, w, fe, 0f, C.withAlpha(C.BG, 0), C.BG)
        // where the text came from
        val sp = g.text(g.fonts.reg, 11f, C.TEXT3)
        val note = if (lyr.synced) "Текст идёт за песней · ${lyr.source}" else "Текст · ${lyr.source}"
        if (landscape) g.drawText(c, note, x + pad, y + h - g.lineH(sp), sp, w - 2 * pad)
        else g.drawTextCenter(c, note, x + w / 2, y + h - g.lineH(sp), sp, w - 2 * pad)
        // finger: drag scrolls (timed lyrics come back after 4 s), tap on a timed line jumps there
        dragHit(x, y, x + w, y + h, "lyrpanel") { _, py, phase ->
            when (phase) {
                0 -> { lyrDragY = py; lyrDragStart = py; lyrDragMoved = false }
                1 -> {
                    if (abs(py - lyrDragStart) > g.dp(8f)) lyrDragMoved = true
                    if (lyrDragMoved) { lyrScroll -= py - lyrDragY; lyrManualUntil = SystemClock.uptimeMillis() + 4000 }
                    lyrDragY = py
                }
                2 -> if (!lyrDragMoved && lyr.synced) {
                    val ly = py - y - g.dp(10f) + lyrScroll
                    val row = lyrRows.firstOrNull { ly >= it.y - gap / 2 && ly <= it.y + it.h + gap / 2 }
                    val l = row?.let { lyr.lines[it.line] }
                    if (l != null && l.ms >= 0) { engine.seekTo(l.ms); lyrManualUntil = 0L }
                }
            }
            invalidate()
        }
        if (animating || now < lyrManualUntil || engine.isPlaying) postInvalidateOnAnimation()
    }

    /** cassette type by audio quality */
    private fun tapeFor(t: Track): Pair<TapeStyle, String> = when (t.tier) {
        4 -> TapeStyle.DSD to t.formatName.replace("DSD", "DSD ").replace("DST", "DST ")
        3 -> TapeStyle.METAL to (if (t.rate > 0) (t.rate / 1000).toString() else "IV")
        2 -> TapeStyle.CHROME to "TYPE II · CrO2"
        else -> TapeStyle.NORMAL to "TYPE I · C90"
    }

    /** [hold] != 0: press and hold winds the tape (1 forward, -1 back) */
    private fun controlButton(c: Canvas, cx: Float, cy: Float, key: String, r: Float, hold: Int = 0, tap: () -> Unit) {
        if (pressedKey == key) g.circle(c, cx, cy, r, if (scanDir != 0 && scanDir == hold) C.argb(90, 0xE5245E) else C.SEL)
        if (hold != 0) hit(cx - g.dp(28f), cy - g.dp(28f), cx + g.dp(28f), cy + g.dp(28f), key, long = { scanStart(hold) }, holdEnd = { scanEnd() }, tap = tap)
        else hit(cx - g.dp(28f), cy - g.dp(28f), cx + g.dp(28f), cy + g.dp(28f), key, tap = tap)
    }

    // ---------- special library states ----------

    private fun cassetteGlyph(c: Canvas, cx: Float, y: Float) {
        val w = g.dp(96f); val h = g.dp(60f)
        g.rrectStroke(c, cx - w / 2, y, w, h, g.dp(9f), g.dp(2.5f), C.TEXT3)
        g.ring(c, cx - w * 0.2f, y + h * 0.45f, g.dp(7f), g.dp(10f), C.TEXT3)
        g.ring(c, cx + w * 0.2f, y + h * 0.45f, g.dp(7f), g.dp(10f), C.TEXT3)
    }

    private fun drawPermission(c: Canvas, vTop: Float, vBot: Float) {
        val cx = width / 2f
        var y = (vTop + vBot) / 2 - g.dp(150f)
        cassetteGlyph(c, cx, y)
        y += g.dp(88f)
        val tp = g.text(g.fonts.bold, 21f, C.TEXT)
        for (l in g.wrap("Нужен доступ к музыке", tp, padR - padL, 2)) { g.drawTextCenter(c, l, cx, y, tp); y += g.lineH(tp) }
        y += g.dp(8f)
        val sp = g.text(g.fonts.reg, 14.5f, C.TEXT2)
        val msg = "Кассета сама найдёт все песни на устройстве и карте памяти, вместе с CUE-образами и DSD. Для этого нужно разрешение на чтение файлов."
        for (l in g.wrap(msg, sp, min(padR - padL, g.dp(340f)), 5)) { g.drawTextCenter(c, l, cx, y, sp); y += g.lineH(sp) }
        y += g.dp(22f)
        val bw = g.dp(220f); val bh = g.dp(48f)
        g.rrect(c, cx - bw / 2, y, bw, bh, bh / 2, if (pressedKey == "perm") C.ACCENT2 else C.ACCENT)
        g.drawTextCenter(c, "Разрешить доступ", cx, y + (bh - g.lineH(g.text(g.fonts.semi, 16f, C.TEXT))) / 2, g.text(g.fonts.semi, 16f, C.TEXT))
        hit(cx - bw / 2, y, cx + bw / 2, y + bh, "perm") { host.requestStorage() }
    }

    private fun drawScanning(c: Canvas, vTop: Float, vBot: Float) {
        val cx = width / 2f
        val cy = (vTop + vBot) / 2
        val rx = cx; val ry = cy - g.dp(90f); val r = g.dp(42f)
        g.circle(c, rx, ry, r, C.hex(0x1C1C20))
        g.ring(c, rx, ry, r * 0.55f, r * 0.95f, C.withAlpha(C.ACCENT, 60))
        g.circle(c, rx, ry, r * 0.42f, C.hex(0xDADADA))
        g.circle(c, rx, ry, r * 0.26f, C.BG)
        for (i in 0 until 6) {
            val a = t * 3 + i * PI.toFloat() / 3
            g.line(c, rx + kotlin.math.cos(a) * r * 0.14f, ry + kotlin.math.sin(a) * r * 0.14f, rx + kotlin.math.cos(a) * r * 0.27f, ry + kotlin.math.sin(a) * r * 0.27f, g.dp(3.5f), C.hex(0xDADADA))
        }
        val tp = g.text(g.fonts.bold, 21f, C.TEXT)
        g.drawTextCenter(c, if (App.loaded) "Ищу музыку на устройстве" else "Открываю библиотеку", cx, cy - g.dp(20f), tp, padR - padL)
        val pr = App.progress
        val line = if (pr.toProbe > 0) "Читаю теги: ${pr.probed.get()} из ${pr.toProbe}" else plural(pr.found, "файл найден", "файла найдено", "файлов найдено")
        g.drawTextCenter(c, line, cx, cy + g.dp(16f), g.text(g.fonts.reg, 14.5f, C.TEXT2), padR - padL)
        val cur = pr.current.substringAfter("/storage/").replace("emulated/0/", "")
        g.drawTextCenter(c, cur, cx, cy + g.dp(42f), g.text(g.fonts.reg, 12f, C.TEXT3), padR - padL)
    }

    private fun drawEmpty(c: Canvas, vTop: Float, vBot: Float) {
        val cx = width / 2f
        var y = (vTop + vBot) / 2 - g.dp(130f)
        cassetteGlyph(c, cx, y)
        y += g.dp(88f)
        g.drawTextCenter(c, "Музыка не найдена", cx, y, g.text(g.fonts.bold, 21f, C.TEXT), padR - padL)
        y += g.dp(36f)
        val sp = g.text(g.fonts.reg, 14.5f, C.TEXT2)
        for (l in g.wrap("Скопируйте музыку в любую папку на устройстве или карте памяти: FLAC, APE, WavPack, DSF/DFF, MP3, CUE-образы и другие.", sp, min(padR - padL, g.dp(340f)), 5)) {
            g.drawTextCenter(c, l, cx, y, sp); y += g.lineH(sp)
        }
        y += g.dp(22f)
        val bw = g.dp(200f); val bh = g.dp(46f)
        g.rrect(c, cx - bw / 2, y, bw, bh, bh / 2, if (pressedKey == "rescan") C.SEL else C.CHIP)
        val bp = g.text(g.fonts.semi, 15f, C.TEXT)
        g.drawTextCenter(c, "Обновить", cx, y + (bh - g.lineH(bp)) / 2, bp)
        hit(cx - bw / 2, y, cx + bw / 2, y + bh, "rescan") { App.rescan(false) }
    }

    // ---------- cover / lyrics search on the internet ----------

    private class Picker(val lyrics: Boolean, val title: String, val sub: String, val ai: Int, val track: Track?) {
        /** 0 searching, 1 results, 2 nothing found, 3 no connection */
        var state = 0
        var covers: List<com.kasseta.player.Online.CoverHit> = emptyList()
        var texts: List<com.kasseta.player.Online.LyricsHit> = emptyList()
        var scroll = 0f
        var maxScroll = 0f
        var saving = -1
        var dragY = 0f
        var dragStart = 0f
        var moved = false
        /** tappable results; taps go through the scroll handler so dragging over a result scrolls */
        val taps = ArrayList<Pair<FloatArray, () -> Unit>>()
    }
    private var picker: Picker? = null
    private var pickTapX = 0f

    private fun openCoverPicker(ai: Int) {
        val al = lib.albums.getOrNull(ai) ?: return
        val p = Picker(false, "Обложка из интернета", "${al.name} · ${al.artist}", ai, null)
        picker = p
        com.kasseta.player.Online.findCovers(al.artist, al.name, { hits ->
            if (picker !== p) return@findCovers
            p.covers = hits ?: emptyList()
            p.state = when { hits == null -> 3; hits.isEmpty() -> 2; else -> 1 }
            invalidate()
        }) { invalidate() }
        invalidate()
    }

    private fun openLyricsPicker(t: Track) {
        val p = Picker(true, "Текст из интернета", "${t.title} · ${t.artist}", -1, t)
        picker = p
        com.kasseta.player.Online.findLyrics(t) { hits ->
            if (picker !== p) return@findLyrics
            p.texts = hits ?: emptyList()
            p.state = when { hits == null -> 3; hits.isEmpty() -> 2; else -> 1 }
            invalidate()
        }
        invalidate()
    }

    private fun drawPicker(c: Canvas, now: Long): Boolean {
        val p = picker ?: return false
        p.taps.clear()
        val w = width.toFloat(); val h = height.toFloat()
        g.fill.color = C.BG
        c.drawRect(0f, 0f, w, h, g.fill)
        hit(0f, 0f, w, h, "pickbg") { }
        val x0 = insetLeft + g.dp(20f); val x1 = w - insetRight - g.dp(20f)
        // header
        val top = insetTop
        val cy = top + headerH / 2
        val bx = insetLeft + g.dp(28f)
        if (pressedKey == "pickclose") g.circle(c, bx, cy, g.dp(20f), C.SEL)
        g.iconClose(c, bx, cy, g.dp(18f), C.TEXT2)
        hit(insetLeft, top, insetLeft + g.dp(56f), top + headerH, "pickclose") { picker = null; invalidate() }
        val tp = g.text(g.fonts.bold, 18f, C.TEXT)
        val sp = g.text(g.fonts.reg, 13f, C.TEXT2)
        val tx = insetLeft + g.dp(60f)
        g.drawText(c, p.title, tx, cy - (g.lineH(tp) + g.lineH(sp)) / 2, tp, x1 - tx)
        g.drawText(c, p.sub, tx, cy - (g.lineH(tp) + g.lineH(sp)) / 2 + g.lineH(tp), sp, x1 - tx)
        val vTop = top + headerH + g.dp(6f)
        val noteP = g.text(g.fonts.reg, 11.5f, C.TEXT3)
        val vBot = h - insetBottom - g.dp(30f)
        g.drawTextCenter(c, if (p.lyrics) "Источник: LRCLIB · текст сохранится только в приложении" else "Источники: MusicBrainz, Deezer · обложка сохранится в приложении",
            w / 2, h - insetBottom - g.dp(22f), noteP, x1 - x0)
        var anim = false
        when (p.state) {
            0 -> {
                val r = g.dp(14f); val ccy = (vTop + vBot) / 2 - g.dp(20f)
                for (i in 0 until 8) {
                    val a = t * 6 + i * PI.toFloat() / 4
                    g.circle(c, w / 2 + kotlin.math.cos(a) * r, ccy + kotlin.math.sin(a) * r, g.dp(2.6f), C.withAlpha(C.ACCENT, 60 + i * 24))
                }
                g.drawTextCenter(c, "Ищу…", w / 2, ccy + g.dp(30f), g.text(g.fonts.semi, 15f, C.TEXT2))
                anim = true
            }
            2, 3 -> {
                val ccy = (vTop + vBot) / 2 - g.dp(40f)
                g.drawTextCenter(c, if (p.state == 2) "Ничего не нашлось" else "Нет связи с интернетом", w / 2, ccy, g.text(g.fonts.bold, 18f, C.TEXT), x1 - x0)
                val msg = if (p.state == 2) "Проверьте название и исполнителя в тегах" else "Проверьте Wi-Fi и попробуйте ещё раз"
                g.drawTextCenter(c, msg, w / 2, ccy + g.dp(30f), g.text(g.fonts.reg, 14f, C.TEXT2), x1 - x0)
                val bw = g.dp(180f); val bh = g.dp(44f); val by = ccy + g.dp(70f)
                g.rrect(c, w / 2 - bw / 2, by, bw, bh, bh / 2, if (pressedKey == "pickretry") C.SEL else C.CHIP)
                val bp = g.text(g.fonts.semi, 15f, C.TEXT)
                g.drawTextCenter(c, "Повторить", w / 2, by + (bh - g.lineH(bp)) / 2, bp)
                hit(w / 2 - bw / 2, by, w / 2 + bw / 2, by + bh, "pickretry") {
                    if (p.lyrics) p.track?.let { openLyricsPicker(it) } else openCoverPicker(p.ai)
                }
            }
            else -> {
                c.save()
                c.clipRect(0f, vTop, w, vBot)
                val contentH = if (p.lyrics) drawLyricHits(c, p, x0, x1, vTop - p.scroll) else drawCoverHits(c, p, x0, x1, vTop - p.scroll)
                c.restore()
                p.maxScroll = max(0f, contentH - (vBot - vTop))
                p.scroll = p.scroll.coerceIn(0f, p.maxScroll)
                g.vgrad(c, 0f, vTop, w, g.dp(14f), 0f, C.BG, C.withAlpha(C.BG, 0))
                if (p.saving >= 0) anim = true
            }
        }
        return anim
    }

    /** grid of found covers; returns the content height */
    private fun drawCoverHits(c: Canvas, p: Picker, x0: Float, x1: Float, y0: Float): Float {
        val land = width > height * 1.15f
        val cols = if (land) 4 else 2
        val gap = g.dp(14f)
        val cw = (x1 - x0 - gap * (cols - 1)) / cols
        val tp = g.text(g.fonts.semi, 13.5f, C.TEXT)
        val sp = g.text(g.fonts.reg, 12f, C.TEXT2)
        val rowH = cw + g.dp(8f) + g.lineH(tp) + g.lineH(sp) + g.dp(16f)
        for ((i, hit0) in p.covers.withIndex()) {
            val x = x0 + (i % cols) * (cw + gap)
            val y = y0 + (i / cols) * rowH
            if (y > height || y + rowH < 0) continue
            val tb = hit0.thumb
            if (tb != null) g.bitmapRounded(c, tb, x, y, cw, g.dp(8f), if (p.saving >= 0 && p.saving != i) 110 else 255)
            else {
                g.rrect(c, x, y, cw, cw, g.dp(8f), C.hex(0x18181C))
                g.drawTextCenter(c, "…", x + cw / 2, y + cw / 2 - g.dp(10f), g.text(g.fonts.semi, 16f, C.TEXT3))
            }
            if (pressedKey == "pc$i") g.rrect(c, x, y, cw, cw, g.dp(8f), C.argb(60, 0xFFFFFF))
            // source badge
            val bp = g.text(g.fonts.semi, 10.5f, C.TEXT)
            val bw = bp.measureText(hit0.source) + g.dp(12f)
            g.rrect(c, x + g.dp(6f), y + g.dp(6f), bw, g.dp(20f), g.dp(10f), C.argb(170, 0x000000))
            g.drawText(c, hit0.source, x + g.dp(12f), y + g.dp(6f) + (g.dp(20f) - g.lineH(bp)) / 2, bp)
            if (p.saving == i) {
                g.rrect(c, x, y, cw, cw, g.dp(8f), C.argb(150, 0x000000))
                g.drawTextCenter(c, "Сохраняю…", x + cw / 2, y + cw / 2 - g.dp(9f), g.text(g.fonts.semi, 14f, C.TEXT))
            }
            g.drawText(c, hit0.title, x, y + cw + g.dp(8f), tp, cw)
            g.drawText(c, listOf(hit0.artist, hit0.year).filter { it.isNotBlank() }.joinToString(" · "), x, y + cw + g.dp(8f) + g.lineH(tp), sp, cw)
            if (p.saving < 0) p.taps.add(floatArrayOf(x, max(y, insetTop + headerH), x + cw, y + cw) to {
                p.saving = i
                com.kasseta.player.Online.fetchFull(hit0) { bytes ->
                    val al = lib.albums.getOrNull(p.ai)
                    if (bytes != null && al != null && com.kasseta.player.Covers.setUserCover(al, bytes)) {
                        artworkChanged(al.key)
                        toast("Обложка сохранена")
                        if (picker === p) picker = null
                    } else {
                        toast("Не удалось скачать обложку")
                        p.saving = -1
                    }
                    invalidate()
                }
                invalidate()
            })
        }
        pickerScroll(p)
        return ((p.covers.size + cols - 1) / cols) * rowH
    }

    private val lrcTime = Regex("""\[\d{1,3}:\d{1,2}(?:[.:]\d{1,3})?]""")

    /** list of found lyrics; returns the content height */
    private fun drawLyricHits(c: Canvas, p: Picker, x0: Float, x1: Float, y0: Float): Float {
        var y = y0
        val tp = g.text(g.fonts.bold, 15f, C.TEXT)
        val sp = g.text(g.fonts.reg, 12.5f, C.TEXT2)
        val pp = g.text(g.fonts.reg, 13f, C.TEXT3)
        for ((i, hl) in p.texts.withIndex()) {
            val preview = hl.text.lineSequence().map { it.replace(lrcTime, "").trim() }.filter { it.isNotEmpty() }.take(2).toList()
            val rh = g.dp(14f) + g.lineH(tp) + g.lineH(sp) + g.dp(6f) + preview.size * g.lineH(pp) + g.dp(14f)
            if (y + rh > 0 && y < height) {
                if (pressedKey == "pl$i" || p.saving == i) g.rrect(c, x0 - g.dp(8f), y, x1 - x0 + g.dp(16f), rh, g.dp(12f), C.SEL)
                var yy = y + g.dp(14f)
                // badge: timed lyrics follow the song
                val bp = g.text(g.fonts.semi, 11f, if (hl.isSynced) C.TEXT else C.TEXT2)
                val bl = if (hl.isSynced) "с таймингом" else "только текст"
                val bw = bp.measureText(bl) + g.dp(14f)
                g.rrect(c, x1 - bw, yy, bw, g.dp(22f), g.dp(11f), if (hl.isSynced) C.ACCENT else C.CHIP)
                g.drawText(c, bl, x1 - bw + g.dp(7f), yy + (g.dp(22f) - g.lineH(bp)) / 2, bp)
                g.drawText(c, hl.title + "  —  " + hl.artist, x0, yy, tp, x1 - x0 - bw - g.dp(10f)); yy += g.lineH(tp)
                val dur = if (hl.durSec > 0) fmtTime(hl.durSec * 1000L) else ""
                g.drawText(c, listOf(hl.album, dur).filter { it.isNotBlank() }.joinToString(" · "), x0, yy, sp, x1 - x0); yy += g.lineH(sp) + g.dp(6f)
                for (l in preview) { g.drawText(c, l, x0, yy, pp, x1 - x0); yy += g.lineH(pp) }
                g.line(c, x0, y + rh, x1, y + rh, 1f, C.LINE)
                if (p.saving < 0) p.taps.add(floatArrayOf(x0, max(y, insetTop + headerH), x1, y + rh) to tap@{
                    val t = p.track ?: return@tap
                    p.saving = i
                    try {
                        com.kasseta.player.Lyrics.saveUser(t, hl.text)
                        com.kasseta.player.Lyrics.load(t) { invalidate() }
                        toast("Текст сохранён")
                        if (engine.currentTrack()?.id == t.id) { showLyrics = true; lyrKey = "" }
                    } catch (_: Exception) {
                        toast("Не удалось сохранить текст")
                    }
                    picker = null
                    invalidate()
                })
            }
            y += rh
        }
        pickerScroll(p)
        return y - y0
    }

    private fun pickerScroll(p: Picker) {
        dragHit(0f, insetTop + headerH, width.toFloat(), height.toFloat(), "pickscroll") { px, py, phase ->
            pickTapX = px
            when (phase) {
                0 -> { p.dragY = py; p.dragStart = py; p.moved = false }
                1 -> { if (abs(py - p.dragStart) > slop) p.moved = true; if (p.moved) p.scroll = (p.scroll - (py - p.dragY)).coerceIn(0f, p.maxScroll); p.dragY = py }
                2 -> if (!p.moved) {
                    val x = pickTapX
                    p.taps.lastOrNull { (r, _) -> x >= r[0] && x <= r[2] && py >= r[1] && py <= r[3] }?.second?.invoke()
                }
            }
            invalidate()
        }
    }

    // ---------- toast ----------

    private fun drawToast(c: Canvas, now: Long): Boolean {
        if (now > toastUntil || toastText.isEmpty()) return false
        val left = toastUntil - now
        val a = min(1f, left / 300f) * min(1f, (2600 - left) / 150f)
        val p = g.text(g.fonts.semi, 14f, C.withAlpha(C.TEXT, (255 * a).toInt()))
        val tw = min(p.measureText(toastText), width - g.dp(80f))
        val w = tw + g.dp(36f); val h = g.dp(40f)
        val x = (width - w) / 2
        val y = height - insetBottom - (if (hasMini() && topScr.kind != Kind.PLAYER) miniH else 0f) - h - g.dp(16f)
        g.rrect(c, x, y, w, h, h / 2, C.withAlpha(C.hex(0x26262B), (240 * a).toInt()))
        g.drawText(c, toastText, x + g.dp(18f), y + (h - g.lineH(p)) / 2, p, tw)
        return true
    }

    // ---------- sheets ----------

    private fun drawSheet(c: Canvas, dt: Float): Boolean {
        val s = sheet ?: return false
        val target = if (sheetClosing) 0f else 1f
        sheetAnim += (target - sheetAnim) * min(1f, dt * 14f)
        if (abs(sheetAnim - target) < 0.01f) sheetAnim = target
        if (sheetClosing && sheetAnim <= 0f) { sheet = null; return true }
        val a = sheetAnim
        g.fill.color = C.argb((160 * a).toInt(), 0x000000)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), g.fill)
        // tap outside closes (no input while the sheet is closing)
        val interactive = !sheetClosing
        if (interactive) hit(0f, 0f, width.toFloat(), height.toFloat(), "sheetbg") { closeSheet() }
        val rh = g.dp(52f)
        val drawer = App.crimson && (s.title == "Kasseta" || s.title == "Меню")
        val w = min((width - insetLeft - insetRight) * (if (drawer) 0.94f else 1f), g.dp(if (drawer) 380f else 520f))
        val x = if (drawer) insetLeft - w * (1f - ease(a)) else (width - w) / 2
        val tp = g.text(g.fonts.bold, 18f, C.TEXT)
        val headH = g.dp(20f) + g.lineH(tp) + (if (s.sub.isNotEmpty()) g.dp(20f) else 0f) + g.dp(10f)
        val cardsH = if (s.cards.isEmpty()) 0f else g.dp(98f)
        val fullH = headH + cardsH + s.items.size * rh + g.dp(12f) + insetBottom
        val maxH = height - insetTop - g.dp(40f)
        val h = if (drawer) height - insetTop else min(fullH, maxH)
        s.maxScroll = max(0f, fullH - h)
        s.scroll = s.scroll.coerceIn(0f, s.maxScroll)
        val y = if (drawer) insetTop else height - h * ease(a)
        g.rrect(c, x, y, w, h + g.dp(24f), g.dp(20f), C.hex(0x141417))
        g.rrectStroke(c, x, y, w, h + g.dp(24f), g.dp(20f), 1.2f, C.hex(0x2C2C32))
        if (App.crimson) {
            g.rrect(c,x,y,w,h,0f,C.BG)
            g.vgrad(c,x,y,w,h*.3f,0f,C.hex(0x79001B),C.BG)
        }
        if (interactive) hit(x, y, x + w, height.toFloat(), "sheet") { }
        if(drawer) {
            g.iconClose(c,x+w-g.dp(28f),y+g.dp(30f),g.dp(18f),C.TEXT)
            if(interactive) hit(x+w-g.dp(56f),y,x+w,y+g.dp(51f),"dismiss") { closeSheet() }
        } else g.rrect(c, x + w / 2 - g.dp(18f), y + g.dp(8f), g.dp(36f), g.dp(4f), g.dp(2f), C.hex(0x3A3A40))
        c.save()
        c.clipRect(x, y, x + w, height.toFloat())
        var yy = y + g.dp(20f) - s.scroll
        g.drawText(c, s.title, x + g.dp(24f), yy, tp, w - g.dp(48f))
        yy += g.lineH(tp)
        if (s.sub.isNotEmpty()) { g.drawText(c, s.sub, x + g.dp(24f), yy + g.dp(2f), g.text(g.fonts.reg, 13f, C.TEXT2), w - g.dp(48f)); yy += g.dp(20f) }
        yy += g.dp(10f)
        if (s.cards.isNotEmpty()) {
            val gap = g.dp(12f)
            val cw = (w - 3*gap)/2
            for ((i, card) in s.cards.withIndex()) {
                val left = x + gap + i*(cw+gap)
                val ch = cardsH-gap
                g.vgrad(c,left,yy,cw,ch,g.dp(3f),C.hex(0x21212D),C.hex(0x50152B))
                g.drawText(c,card.label,left+gap,yy+gap,g.text(g.fonts.semi,14f,C.TEXT),cw-2*gap)
                if (i==0) g.iconQueue(c,left+cw-2*gap,yy+ch-2*gap,g.dp(20f),C.ACCENT)
                else g.drawTextRight(c,"♥",left+cw-gap,yy+ch-g.dp(38f),g.text(g.fonts.bold,22f,C.ACCENT))
                if (interactive && a>.9f && yy+ch>y)
                    hit(left,max(y,yy),left+cw,yy+ch,"card$i") { card.action() }
            }
            yy += cardsH
        }
        val lp = g.text(g.fonts.reg, 15.5f, C.TEXT)
        for ((i, it) in s.items.withIndex()) {
            if (yy + rh < y) { yy += rh; continue }
            if (yy > height) break
            val key = "si$i"
            if (pressedKey == key) g.rrect(c, x + g.dp(10f), yy + g.dp(2f), w - g.dp(20f), rh - g.dp(4f), g.dp(12f), C.SEL)
            val v = it.value?.invoke()
            val vp = g.text(g.fonts.semi, 14f, C.ACCENT2)
            val vw = if (v != null) vp.measureText(v) else 0f
            lp.color = C.TEXT
            val mosaic = it.mosaic
            val marked = drawer && s.title=="Kasseta"
            val art = if(marked) g.dp(34f) else if (mosaic == null) 0f else g.dp(44f)
            if(marked) {
                val cx=x+g.dp(31f); val cy=yy+rh/2; val sz=g.dp(18f)
                when(it.label) {
                    "Поиск" -> g.iconSearch(c,cx,cy,sz,C.ACCENT)
                    "Сейчас играет" -> g.iconPlay(c,cx,cy,sz,false,C.ACCENT)
                    "Альбомы","Приложения" -> gridMark(c,cx,cy,sz/2)
                    "Избранное" -> g.drawTextCenter(c,"♡",cx,cy-sz*.7f,g.text(g.fonts.reg,18f,C.ACCENT))
                    else -> g.iconQueue(c,cx,cy,sz,C.ACCENT)
                }
            }
            if (mosaic != null) {
                val size = g.dp(18f)
                for (j in 0..3) {
                    val id = mosaic.getOrNull(j)
                    val album = id?.let { trackId -> lib.tracks.getOrNull(lib.indexOf(trackId))?.albumIdx } ?: -1
                    cover(c, album, x + g.dp(18f) + (j%2)*size, yy + (rh-2*size)/2 + (j/2)*size, size, 0f)
                }
            }
            val grip = if (it.reorder == null) 0f else g.dp(40f)
            g.drawText(c, it.label, x + g.dp(24f) + art, yy + (rh - g.lineH(lp)) / 2, lp, w - g.dp(60f) - vw - art - grip)
            if (v != null) g.drawTextRight(c, v, x + w - g.dp(24f) - grip, yy + (rh - g.lineH(vp)) / 2, vp)
            if (interactive && yy + rh > y && a > 0.9f) hit(x, max(yy, y), x + w, yy + rh, key) {
                it.action()
                if (s.closeOnTap && sheet === s) closeSheet()
                invalidate()
            }
            val move = it.reorder
            if (move != null && interactive && a > 0.9f) {
                val mid = yy + rh/2
                for (dy in listOf(-3f,3f)) g.line(c, x+w-g.dp(34f), mid+g.dp(dy), x+w-g.dp(14f), mid+g.dp(dy), g.dp(2f), C.TEXT2)
                dragHit(x+w-grip, max(yy,y), x+w, yy+rh, "move$i") { _, py, phase ->
                    if (phase == 2) move(kotlin.math.round((py-mid)/rh).toInt())
                }
            }
            yy += rh
        }
        c.restore()
        return a < 1f || sheetClosing
    }

    private fun onOff(b: Boolean) = if (b) "вкл" else "выкл"

    private fun libraryTab(i: Int) {
        while (stack.size > 1) stack.removeAt(stack.lastIndex)
        trFrom = null
        trProgress = 1f
        setTab(i)
    }

    fun returnHome() {
        if (aodStart >= 0) closeAod()
        cfDragKey = null
        box = null
        picker = null
        sheet = null
        sheetClosing = false
        sheetAnim = 0f
        libraryTab(tab)
        homeVisible = true
        updateSearchField()
    }

    private fun openSystem(action: String) {
        try {
            context.startActivity(android.content.Intent(action).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: android.content.ActivityNotFoundException) {
            if (action == android.provider.Settings.ACTION_HOME_SETTINGS) openSystem(android.provider.Settings.ACTION_SETTINGS)
            else toast("Настройки недоступны на этом устройстве")
        } catch (_: SecurityException) {
            toast("Система ограничила доступ к настройкам")
        }
    }

    private fun launcherItems(items: MutableList<SheetItem>) {
        items.add(SheetItem("Приложения") { applications() })
        items.add(SheetItem("Настройки Android") { openSystem(android.provider.Settings.ACTION_SETTINGS) })
        items.add(SheetItem("Лаунчер по умолчанию") { openSystem(android.provider.Settings.ACTION_HOME_SETTINGS) })
    }

    private fun applications() {
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val pm = context.packageManager
        val entries = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.exported && it.activityInfo.packageName != context.packageName }
            .map { it.loadLabel(pm).toString() to android.content.ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
            .sortedBy { it.first.lowercase() }
        val items = entries.map { (label, component) ->
            SheetItem(label) {
                try {
                    context.startActivity(android.content.Intent.makeMainActivity(component)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                } catch (_: android.content.ActivityNotFoundException) {
                    toast("Приложение недоступно")
                } catch (_: SecurityException) {
                    toast("Система запретила запуск приложения")
                }
            }
        }
        openSheet(Sheet("Приложения", "На устройстве: " + items.size, items, true))
    }

    private fun navigation() {
        val items = ArrayList<SheetItem>()
        items.add(SheetItem("Сейчас играет") { if (hasMini()) openPlayer() else toast("Выберите трек") })
        items.add(SheetItem("Поиск") { openSearch() })
        tabNames.forEachIndexed { i, name -> items.add(SheetItem(name) { libraryTab(i) }) }
        items.add(SheetItem("Плейлисты") { playlists() })
        items.add(SheetItem("Избранное") { savedList(Playlists.favorites) })
        items.add(SheetItem("История") { collection("История", lib.tracks.filter { Playlists.time(it.id) > 0 }.sortedByDescending { Playlists.time(it.id) }) })
        items.add(SheetItem("Папки") {
            val folders = lib.tracks.groupBy { it.path.substringBeforeLast('/') }
            openSheet(Sheet("Папки", "", folders.keys.sorted().map { path ->
                SheetItem(path.substringAfterLast('/')) { collection(path, folders.getValue(path)) }
            }, true))
        })
        items.add(SheetItem("Очередь") { push(Scr(Kind.QUEUE)) })
        items.add(SheetItem("Альбом дня") { openAod() })
        items.add(SheetItem("Приложения") { applications() })
        items.add(SheetItem("Обновления") { updates() })
        items.add(sleepItem())
        items.add(SheetItem("Настройки") { openMenu() })
        openSheet(Sheet("Kasseta", "", items, true))
    }

    private fun collection(name: String, tracks: List<Track>, editable: Boolean = false) {
        val items = ArrayList<SheetItem>()
        if (editable) items.add(SheetItem("Изменить список") {
            val key = "list:$name"
            val ids = Playlists.read(key).toMutableList()
            val choices = ids.map { id -> lib.tracks.getOrNull(lib.indexOf(id))?.title ?: id.substringAfterLast('/') }
            android.app.AlertDialog.Builder(context).setTitle("Выберите трек")
                .setItems(choices.toTypedArray()) { _, i ->
                    android.app.AlertDialog.Builder(context).setTitle(choices[i])
                        .setItems(arrayOf("Выше", "Ниже", "Убрать из списка")) { _, op ->
                            val id = ids.removeAt(i)
                            if (op != 2) ids.add((i + if (op == 0) -1 else 1).coerceIn(0, ids.size), id)
                            Playlists.save(key, ids)
                            savedList(name)
                        }.show()
                }.show()
        })
        tracks.forEachIndexed { i, t ->
            items.add(SheetItem(t.title + " · " + t.artist) { playList(tracks, i); openPlayer() })
        }
        openSheet(Sheet(name, "Треков: " + tracks.size, items, true))
    }

    private fun savedList(name: String) {
        collection(name, Playlists.read("list:$name").mapNotNull { lib.tracks.getOrNull(lib.indexOf(it)) }, true)
    }

    private fun playlists(add: Track? = null) {
        val items = ArrayList<SheetItem>()
        items.add(SheetItem("+ Создать плейлист") {
            val input = android.widget.EditText(context).apply { setSingleLine() }
            android.app.AlertDialog.Builder(context).setTitle("Новый плейлист").setView(input)
                .setPositiveButton("Создать") { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isBlank() || name in Playlists.names()) toast("Укажите уникальное название")
                    else {
                        Playlists.save("names", Playlists.read("names") + name)
                        if (add != null) Playlists.toggle(name, add.id)
                        playlists()
                    }
                }.setNegativeButton("Отмена", null).show()
        })
        if (add == null) {
            items.add(SheetItem("Часто слушаю") {
                collection("Часто слушаю", lib.tracks.filter { Playlists.count(it.id) > 0 }.sortedByDescending { Playlists.count(it.id) }.take(100))
            })
            items.add(SheetItem("Недавние файлы") {
                collection("Недавние файлы", lib.tracks.sortedByDescending { App.fileTime(it) }.take(100))
            })
        }
        for (name in Playlists.names()) {
            val ids = Playlists.read("list:$name")
            val checked = add != null && add.id in ids
            items.add(SheetItem(name, { if (checked) "✓" else ids.size.toString() }) {
                if (add == null) savedList(name)
                else {
                    Playlists.toggle(name, add.id)
                    toast(if (checked) "Убрано из списка" else "Добавлено в плейлист")
                }
            }.also { row ->
                row.mosaic = ids.take(4)
                if (add == null && name != Playlists.favorites) row.reorder = { distance ->
                    val names = Playlists.read("names").toMutableList()
                    val from = names.indexOf(name)
                    if (from >= 0 && distance != 0) {
                        names.removeAt(from)
                        names.add((from + distance).coerceIn(0, names.size), name)
                        Playlists.save("names", names)
                        playlists()
                    }
                }
            })
        }
        val screen = Sheet("Плейлисты", add?.title ?: "", items, true)
        if (add == null && App.crimson) {
            screen.cards = listOf(
                SheetItem("Недавние") {
                    collection("Недавние", lib.tracks.filter { Playlists.time(it.id) > 0 }.sortedByDescending { Playlists.time(it.id) })
                },
                SheetItem("Избранное") { savedList(Playlists.favorites) }
            )
            items.add(SheetItem("Очередь") { push(Scr(Kind.QUEUE)) })
        }
        openSheet(screen)
    }

    private fun crimsonNav(c: Canvas) {
        val y = height - insetBottom
        val h = navHeight
        val w = width.toFloat()
        val mid = y + h / 2
        g.fill.color = C.BG
        c.drawRect(0f, y, w, y + h, g.fill)
        val r = g.dp(9f)
        gridMark(c,w/6,mid,r)
        val x = w/2
        g.line(c, x-r, mid, x, mid-r, 2f, C.TEXT)
        g.line(c, x, mid-r, x+r, mid, 2f, C.TEXT)
        g.line(c, x-r, mid, x-r, mid+r, 2f, C.TEXT)
        g.line(c, x+r, mid, x+r, mid+r, 2f, C.TEXT)
        g.line(c, x-r, mid+r, x+r, mid+r, 2f, C.TEXT)
        g.iconBack(c, w*5/6, mid, r*2, C.TEXT)
        hit(0f,y,w/3,y+h,"library") { playlists() }
        hit(w/3,y,w*2/3,y+h,"home") { returnHome() }
        hit(w*2/3,y,w,y+h,"goBack") { if (!back()) navigation() }
    }

    private fun sleepItem() = SheetItem("Таймер сна", {
        val remaining = App.sleepMinutes()
        if (remaining > 0) "$remaining мин" else "выкл"
    }) {
        openSheet(Sheet("Таймер сна", "Поставить музыку на паузу", listOf(0, 15, 30, 45, 60, 90).map { minutes ->
            SheetItem(if (minutes == 0) "Выключить" else "$minutes мин") { App.sleepIn(minutes) }
        }, true))
    }

    private var checking = false
    private var updateStatus = "Готово к проверке"
    private fun updates() {
        val updater = com.kasseta.player.Updater
        val installed = updater.currentVersion(context)
        val check = SheetItem("Проверить обновления") {
            if (!checking) {
                checking = true
                updateStatus = "Проверяю GitHub…"
                val owner = sheet
                updater.check(context, force=true, onFailure={
                    checking = false
                    updateStatus = "Ошибка проверки"
                    invalidate()
                }) { release ->
                    checking = false
                    updateStatus = if (release == null) "Версия актуальна" else "Доступна версия " + release.version
                    if (release != null && sheet === owner && !sheetClosing && isAttachedToWindow) offerUpdate(release)
                    invalidate()
                }
            }
        }
        openSheet(Sheet("Обновления","Kasseta " + installed,listOf(check,
            SheetItem("Статус", { updateStatus }) {},
            SheetItem("Закрыть") { closeSheet() }),false))
    }

    private fun openMenu() {
        val items = ArrayList<SheetItem>()
        items.add(SheetItem("Обновления", { com.kasseta.player.Updater.currentVersion(context) }) { updates() })
        launcherItems(items)
        items.add(SheetItem("Тема интерфейса", { if (App.crimson) "Crimson" else "Kasseta Classic" }) {
            App.crimson = !App.crimson
            scroller.forceFinished(true)
            closeSheet()
            if (App.crimson) homeVisible = true
            invalidate()
        })
        if (App.crimson) items.add(SheetItem("Динамический фон", { onOff(App.prefs.getBoolean("dynamicCover", true)) }) {
            App.prefs.edit().putBoolean("dynamicCover", !App.prefs.getBoolean("dynamicCover", true)).apply()
        })
        if (!App.crimson) items.add(SheetItem("Вид плеера", {
            if (App.coverView) "обложка" else if (App.cdView) "CD" else "кассета"
        }) { nextVisual() })
        items.add(SheetItem("Плейлисты") { playlists() })
        items.add(SheetItem("Ориентация экрана", { if (App.landscape) "горизонтальная" else "вертикальная" }) {
            App.landscape = !App.landscape; host.applyOrientation()
        })
        items.add(SheetItem("Визуализатор", { vizName(App.vizMode) }) {
            App.vizMode = (App.vizMode + 1) % 4; invalidate()
        })
        items.add(sleepItem())
        items.add(SheetItem("Звуки кассет и коробок", { onOff(App.sounds) }) { App.sounds = !App.sounds })
        items.add(SheetItem("Плеер на экране блокировки", {
            if (App.lockScreen && !host.hasOverlayPermission()) "нет разрешения" else onOff(App.lockScreen)
        }) {
            if (App.lockScreen && !host.hasOverlayPermission()) host.ensureOverlayPermission()
            else if (!App.lockScreen) {
                if (host.ensureOverlayPermission()) App.lockScreen = true
                else { App.lockScreen = true; toast("Разрешите «Поверх других приложений» и вернитесь") }
            } else App.lockScreen = false
        })
        items.add(SheetItem("Перемешивание", { onOff(engine.shuffle) }) { engine.setShuffle(!engine.shuffle) })
        items.add(SheetItem("Повтор", {
            when (engine.repeat) { Engine.Repeat.OFF -> "выкл"; Engine.Repeat.ALL -> "очередь"; Engine.Repeat.ONE -> "один трек" }
        }) { engine.cycleRepeat() })
        items.add(SheetItem("Перемешать всю музыку") {
            if (lib.tracks.isNotEmpty()) { engine.play(lib.tracks, lib.tracks.indices.random(), true); closeSheet(); openPlayer() }
        })
        items.add(SheetItem("Частота вывода", { "до ${App.maxRate / 1000} кГц" }) {
            App.maxRate = when (App.maxRate) { 192000 -> 96000; 96000 -> 48000; else -> 192000 }
        })
        items.add(SheetItem("Разрядность вывода", { if (App.output16) "16 бит" else "32 бит float" }) { App.output16 = !App.output16 })
        items.add(SheetItem("ReplayGain", { arrayOf("выкл", "трек", "альбом")[App.replayGain] }) { App.replayGain = (App.replayGain + 1) % 3 })
        items.add(SheetItem("DSD: +6 дБ громкости", { onOff(App.dsdBoost) }) { App.dsdBoost = !App.dsdBoost })
        items.add(SheetItem("DSD: фильтр ультразвука", { onOff(App.dsdFilter) }) { App.dsdFilter = !App.dsdFilter })
        items.add(SheetItem("Обновить библиотеку") {
            closeSheet()
            if (!App.hasStoragePermission()) host.requestStorage()
            else { toast("Обновляю библиотеку…"); App.rescan(false) { n -> if (n >= 0) toast("Готово: " + plural(n, "трек", "трека", "треков")) } }
        })
        items.add(SheetItem("Пересканировать всё заново") {
            closeSheet()
            if (!App.hasStoragePermission()) host.requestStorage()
            else { toast("Сканирую заново…"); App.rescan(true) { n -> if (n >= 0) toast("Готово: " + plural(n, "трек", "трека", "треков")) } }
        })
        val n = lib.tracks.size
        openSheet(Sheet("Меню", if (n > 0) "В библиотеке " + plural(n, "трек", "трека", "треков") else "", items, closeOnTap = false))
    }

    private fun trackMenu(tr: Track) {
        val items = ArrayList<SheetItem>()
        items.add(SheetItem("В плейлист…") { playlists(tr) })
        items.add(SheetItem("Играть следующим") { engine.enqueue(listOf(tr), true); toast("Будет следующим") })
        items.add(SheetItem("В конец очереди") { engine.enqueue(listOf(tr), false); toast("Добавлено в очередь") })
        val ai = lib.indexOf(tr.id).let { if (it >= 0) lib.tracks[it].albumIdx else -1 }
        if (ai >= 0) items.add(SheetItem("Открыть альбом") { push(Scr(Kind.ALBUM, lib.albums[ai].key)) })
        val artist = if (ai >= 0) lib.albums[ai].artist else tr.artist
        if (lib.artistIndex(artist) >= 0) items.add(SheetItem("Открыть исполнителя") { push(Scr(Kind.ARTIST, artist)) })
        items.add(SheetItem("Найти текст в интернете") { openLyricsPicker(tr) })
        if (com.kasseta.player.Lyrics.hasUser(tr)) items.add(SheetItem("Убрать скачанный текст") {
            com.kasseta.player.Lyrics.removeUser(tr); toast("Скачанный текст убран")
        })
        if (ai >= 0) items.add(SheetItem("Выбрать обложку из файла") { host.chooseArtwork(lib.albums[ai].key) })
        if (ai >= 0) items.add(SheetItem("Найти обложку альбома") { openCoverPicker(ai) })
        val info = listOf(tr.formatName, tr.qualityLine.removePrefix(tr.formatName + " · "), fmtTime(tr.durMs)).joinToString(" · ")
        openSheet(Sheet(tr.title, "${tr.artist} · $info", items, closeOnTap = true))
    }

    private fun albumMenu(ai: Int) {
        val al = lib.albums[ai]
        val tracks = albumTracks(al)
        val items = ArrayList<SheetItem>()
        items.add(SheetItem("Слушать") { playList(tracks, 0) })
        items.add(SheetItem("Перемешать") { playList(tracks, tracks.indices.random(), true) })
        items.add(SheetItem("Выбрать обложку из файла") { host.chooseArtwork(al.key) })
        items.add(SheetItem("Играть следующим") { engine.enqueue(tracks, true); toast("Альбом будет следующим") })
        items.add(SheetItem("В конец очереди") { engine.enqueue(tracks, false); toast("Альбом добавлен в очередь") })
        if (lib.artistIndex(al.artist) >= 0) items.add(SheetItem("Открыть исполнителя") { push(Scr(Kind.ARTIST, al.artist)) })
        items.add(SheetItem("Найти обложку в интернете") { openCoverPicker(ai) })
        if (com.kasseta.player.Covers.hasUserCover(al)) items.add(SheetItem("Вернуть исходную обложку") {
            com.kasseta.player.Covers.removeUserCover(al); artworkChanged(al.key); toast("Исходная обложка восстановлена")
        })
        openSheet(Sheet(al.name, al.artist, items, closeOnTap = true))
    }

    private fun artistMenu(name: String) {
        val ai = lib.artistIndex(name)
        if (ai < 0) return
        val ar = lib.artists[ai]
        val tracks = ar.albums.flatMap { albumTracks(lib.albums[it]) }
        val items = ArrayList<SheetItem>()
        items.add(SheetItem("Слушать всё") { playList(tracks, 0) })
        items.add(SheetItem("Перемешать всё") { playList(tracks, tracks.indices.random(), true) })
        items.add(SheetItem("В конец очереди") { engine.enqueue(tracks, false); toast("Добавлено в очередь") })
        openSheet(Sheet(ar.name, plural(tracks.size, "трек", "трека", "треков"), items, closeOnTap = true))
    }
}
