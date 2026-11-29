package com.dsh.kidstv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Credentials

internal fun MainActivity.buildWatchPage(): View {
        val row = LinearLayout(this).apply {
            orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            clipChildren = false
        }

        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        watchList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(if (compact) 4 else 12), 0)
        }
        scroller.addView(watchList, MATCH_PARENT, WRAP_CONTENT)

        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
        }
        leftCol.addView(
            searchBar(
                if (compact) "搜这一集的名字" else "搜分集名字，比如 Muddy Puddles",
                watchQuery,
                onChange = { q ->
                    watchQuery = q
                    renderWatch(watchAll)
                }
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        leftCol.addView(scroller, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // 右边一大块：当前选中剧集的实时预览
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (compact) 4 else 20), 0, 0, 0)
        }

        previewBox = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                val w = MeasureSpec.getSize(widthMeasureSpec)
                // 高度不能只按 16:9 算：手机上横屏时整屏宽算出来 450dp 高，
                // 会把下面那栏列表挤得一点不剩。给个屏幕高度的上限。
                val cap = (resources.displayMetrics.heightPixels * 0.42f).toInt()
                setMeasuredDimension(w, minOf((w * 9) / 16, cap))
            }
        }.apply {
            background = shape(Palette.bg, dp(if (compact) 12 else 22).toFloat())
            clipToOutline = true
        }
        previewBox.isClickable = true
        previewBox.setOnClickListener { playFromPreview() }
        right.addView(previewBox, MATCH_PARENT, WRAP_CONTENT)

        previewSeries = label("", if (compact) 18 else 28, Palette.ink, display = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(if (compact) 8 else 16), 0, 0)
        }
        right.addView(previewSeries)

        previewEpisode = label("", if (compact) 12 else 15, Palette.ink2).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        right.addView(previewEpisode)

        // 底部一行：▶ 提示文字 …… 珊瑚色「全屏播放」胶囊（遥控器能聚焦）
        val hintRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(if (compact) 8 else 12), 0, 0)
        }
        hintRow.addView(
            label("▶", if (compact) 10 else 12, Palette.ink3).apply {
                setPadding(0, 0, dp(6), 0)
            }
        )
        hintRow.addView(
            label("OK 全屏播放 · 预览静音", if (compact) 10 else 12, Palette.ink3).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        val playPill = label("全屏播放", if (compact) 11 else 13, Palette.card, display = true).apply {
            setPadding(dp(if (compact) 12 else 16), dp(if (compact) 6 else 8),
                dp(if (compact) 12 else 16), dp(if (compact) 6 else 8))
            background = shape(Palette.coral, dp(999).toFloat())
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
            setOnClickListener { playFromPreview() }
            setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f)
                    .setDuration(120).start()
                v.background = shape(if (has) Palette.ink else Palette.coral, dp(999).toFloat())
                (v as TextView).setTextColor(if (has) Palette.paper else Palette.card)
            }
        }
        hintRow.addView(playPill)
        right.addView(hintRow)

        // 预览区变窄时别把列表挤没：给预览一个最大宽度
        right.minimumWidth = 0

        if (compact) {
            // 竖屏：预览在上、列表在下
            row.addView(right, MATCH_PARENT, WRAP_CONTENT)
            row.addView(leftCol, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        } else {
            // 电视：左列表、右预览
            row.addView(leftCol, LinearLayout.LayoutParams(dp(340), MATCH_PARENT))
            row.addView(right, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        return row
    }

internal fun MainActivity.renderWatch(list: List<Video>) {
        beginRebuild()
        watchAll = list

        val q = watchQuery.trim()
        val shown = if (q.isEmpty()) list else {
            val key = q.lowercase()
            // 随心看这一栏只按「分集名字」筛，整部剧的名字去「视频目录」搜
            list.filter { it.title.lowercase().contains(key) }
        }

        watchList.removeAllViews()
        if (q.isNotEmpty() && shown.isEmpty()) {
            watchList.addView(centered("没找到「$q」", Palette.ink, "换个关键词，或点搜索框右边「清空」"))
            watchRowBinds.clear()
            return
        }
        shuffled = shown
        if (shown.isEmpty()) {
            watchList.addView(centered("这里还是空的", Palette.ink2, "去「视频目录」看看"))
            return
        }
        watchRowBinds.clear()
        // 刷新后尽量停回原来那一集，而不是跳回第一行
        val keepUrl = previewUrl
        selectedWatch = keepUrl?.let { u -> shown.indexOfFirst { it.url == u } }?.takeIf { it >= 0 } ?: 0
        // 搜索时不显示"最近看过"，免得干扰结果
        if (q.isEmpty()) addRecentStrip()
        shown.forEachIndexed { i, v -> watchList.addView(watchRow(v, i)) }
        watchRowBinds.forEachIndexed { i, bind -> bind(i == selectedWatch) }
        if (tab == 0) {
            watchList.post { watchList.getChildAt(selectedWatch)?.requestFocus() }
            shown.getOrNull(selectedWatch)?.let { showPreview(it, force = true) }
        }
    }

internal fun MainActivity.watchRow(v: Video, index: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(10), dp(6))
            background = shape(Color.TRANSPARENT, dp(14).toFloat())
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
        }
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.bottomMargin = dp(2)
        row.layoutParams = lp

        val thumbW = dp(if (compact) 84 else 124)
        val thumbH = thumbW * 9 / 16
        val thumb = FrameLayout(this).apply {
            background = shape(Palette.cover(index), dp(8).toFloat())
            clipToOutline = true
        }
        thumb.addView(
            label(v.title.take(1), if (compact) 17 else 26, 0x66FFFFFF, display = true).apply {
                gravity = Gravity.CENTER
            },
            MATCH_PARENT, MATCH_PARENT
        )
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        thumb.addView(img, MATCH_PARENT, MATCH_PARENT)
        bindCover(img, v.thumb, coverUrlFor[seriesOf[v.url]], thumbW, thumbH)
        row.addView(thumb, thumbW, thumbH)

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        val seriesName = seriesOf[v.url].orEmpty().ifBlank { "随心看" }
        val seriesLabel = label(seriesName, if (compact) 12 else 17, Palette.ink, display = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val episodeLabel = label(v.title, if (compact) 10 else 14, Palette.ink2).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        texts.addView(seriesLabel)
        texts.addView(episodeLabel)
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        // 选中行右侧浮出的珊瑚色播放圆点（电视上提示"按 OK 就播这一集"）
        val dotSize = dp(if (compact) 24 else 30)
        val playDot = label("▶", if (compact) 10 else 12, Palette.card, display = true).apply {
            gravity = Gravity.CENTER
            background = shape(Palette.coral, dp(999).toFloat())
            visibility = View.GONE
        }
        row.addView(playDot, LinearLayout.LayoutParams(dotSize, dotSize))

        fun bind(on: Boolean) {
            row.background = shape(
                if (on) Palette.card else Color.TRANSPARENT,
                dp(14).toFloat(),
                if (on) dp(2.5f) else 0,
                Palette.ink
            )
            seriesLabel.setTextColor(if (on) Palette.ink else Palette.ink2)
            episodeLabel.setTextColor(if (on) Palette.ink2 else Palette.ink3)
            playDot.visibility = if (on) View.VISIBLE else View.GONE
        }
        watchRowBinds.add(::bind)
        bind(false)

        // 遥控器：焦点即预览，OK 直接播
        row.setOnFocusChangeListener { _, has ->
            bind(has)
            if (has) {
                selectedWatch = index
                showPreview(v)
            }
        }
        // 触摸：点一行只是"选中"并预览；播放交给大画面或「全屏播放」
        row.setOnClickListener {
            if (watchQuery.isNotBlank()) SearchHistory.add(this, watchQuery)
            if (row.isInTouchMode) selectRow(index) else playList(shuffled, index)
        }
        return row
    }

internal fun MainActivity.addRecentStrip() {
        // 快看完的（>95%）不再提示"继续看"
        val items = History.load(this).filterNot { it.nearlyFinished }
        if (items.isEmpty()) return
        watchList.addView(
            label("继续看", if (compact) 13 else 18, Palette.ink, display = true).apply {
                setPadding(dp(8), dp(2), 0, dp(8))
            }
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
        }
        // 只放最近 6 个：再多就要横滑找，反而不如直接往下翻列表
        items.take(6).forEach { h -> row.addView(recentCard(h)) }
        val strip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(row, WRAP_CONTENT, WRAP_CONTENT)
        }
        watchList.addView(
            strip,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(18) }
        )
    }

internal fun MainActivity.recentCard(h: HistoryItem): View {
        val w = dp(if (compact) 150 else 230)
        val hgt = w * 9 / 16
        val card = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(w, hgt).apply { rightMargin = dp(10) }
            background = shape(Palette.cover(h.url.hashCode()), dp(10).toFloat())
            clipToOutline = true
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(img, MATCH_PARENT, MATCH_PARENT)
        videoByUrl[h.url]?.thumb?.let { url ->
            val cached = Thumbs.cached(url)
            if (cached != null) img.setImageBitmap(cached)
            else Thumbs.load(url, cfg.user, cfg.pass, w, hgt) { bmp -> if (bmp != null) img.setImageBitmap(bmp) }
        }
        // 底部小进度条：看过多少一眼能看出来
        if (h.positionMs > 0L) {
            val pct = (h.fraction * 100).toInt()
            val timeText = if (h.durationMs > 0) {
                val m = h.positionMs / 60000
                val total = h.durationMs / 60000
                "看到 ${m}/${total} 分钟"
            } else "看过"
            card.addView(
                label(timeText, if (compact) 9 else 11, Palette.paper).apply {
                    gravity = Gravity.END
                    setPadding(dp(8), dp(3), dp(8), 0)
                    setShadowLayer(2f, 0f, 1f, 0xCC000000.toInt())
                },
                FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)
            )
            val track = View(this).apply { setBackgroundColor(0x33FFFFFF) }
            val fill = View(this).apply { setBackgroundColor(Palette.coral) }
            card.addView(track, FrameLayout.LayoutParams(MATCH_PARENT, dp(3), Gravity.BOTTOM))
            card.addView(
                fill,
                FrameLayout.LayoutParams((w * h.fraction).toInt().coerceAtLeast(dp(4)), dp(3), Gravity.BOTTOM)
            )
        }

        val caption = label(h.title, if (compact) 10 else 12, Palette.card).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = shape(0xCC000000.toInt(), 0f, radii = floatArrayOf(0f, 0f, 0f, 0f, dp(10).toFloat(), dp(10).toFloat(), 0f, 0f))
        }
        card.addView(caption, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        card.setOnFocusChangeListener { v, has ->
            v.animate().scaleX(if (has) 1.05f else 1f).scaleY(if (has) 1.05f else 1f).setDuration(120).start()
        }
        card.setOnClickListener {
            val sec = sections.firstOrNull { s -> s.videos.any { it.url == h.url } }
            if (sec != null) {
                val i = sec.videos.indexOfFirst { it.url == h.url }
                playList(sec.videos, i.coerceAtLeast(0))
            } else {
                playList(listOf(Video(h.title, h.url, null)), 0)
            }
        }
        return card
    }

internal fun MainActivity.selectRow(index: Int) {
        if (index !in shuffled.indices) return
        selectedWatch = index
        watchRowBinds.forEachIndexed { i, bind -> bind(i == index) }
        showPreview(shuffled[index], force = true)
    }

internal fun MainActivity.playCurrentPreview() {
        if (previewHost == libPreviewBox) {
            libSection?.let { sec -> playList(sec.videos, libIndex) }
        } else {
            playFromPreview()
        }
    }

internal fun MainActivity.playFromPreview() {
        val url = previewUrl ?: return
        val i = shuffled.indexOfFirst { it.url == url }
        if (i >= 0) playList(shuffled, i)
    }

internal fun MainActivity.showPreview(v: Video, force: Boolean = false) {
        previewUrl = v.url
        // 有人盯着这一行才播；停下后由 previewIdle 定时器负责暂停 / 释放解码器
        previewActiveAt = System.currentTimeMillis()
        previewIdleJob?.let { handler.removeCallbacks(it) }
        previewIdleJob = null
        // 新的一集先撤掉上一次的失败提示；起播成功后也会再确认一次
        previewFallback?.visibility = View.GONE
        // 只有「随心看」那套标签需要跟着变；视频目录有自己的标题行
        if (previewHost == previewBox || previewHost == null) {
            previewSeries.text = seriesOf[v.url].orEmpty().ifBlank { "随心看" }
            previewEpisode.text = v.title
        }
        // 先把播放器（PlayerView）挪到当前容器的位置，再判断要不要换片源 ——
        // 否则两个 tab 预览同一集时，画面会留在上一个 tab 里
        val p = ensurePreviewPlayer()
        if (!force && currentPreview == v.url) return
        currentPreview = v.url
        previewJob?.cancel()
        previewJob = scope.launch {
            delay(if (force) 0L else 260L)
            p.setMediaItem(MediaItem.fromUri(v.url))
            p.prepare()
            p.play()
        }
    }

/** 5 秒检查一次：焦点不在列表上就暂停；暂停超过 60 秒就释放解码器，别一直占着 CPU */
internal fun MainActivity.startPreviewIdleWatch() {
        val job = object : Runnable {
            override fun run() {
                val p = previewPlayer
                if (p != null) {
                    val focused = previewHasFocus()
                    val idleMs = System.currentTimeMillis() - previewActiveAt
                    if (p.isPlaying && !focused && idleMs > 4_000L) {
                        p.pause()
                    } else if (!p.isPlaying && idleMs > 60_000L) {
                        // 长时间没人看：释放播放器，下次聚焦再重建
                        releasePreviewPlayer()
                    }
                }
                handler.postDelayed(this, 5_000L)
            }
        }
        previewIdleJob = job
        handler.postDelayed(job, 5_000L)
    }

/** 焦点是否还停在可预览的行上（随心看列表 / 视频目录分集列表） */
internal fun MainActivity.previewHasFocus(): Boolean {
        val w = watchList.findFocus()
        val e = episodeList.findFocus()
        return w != null || e != null
    }

/** 彻底释放预览：停播 + 断开视图 + release，解码器立刻还给系统 */
internal fun MainActivity.releasePreviewPlayer() {
        previewJob?.cancel()
        previewJob = null
        currentPreview = null
        previewView?.player = null
        (previewView?.parent as? android.view.ViewGroup)?.removeView(previewView)
        previewView = null
        runCatching { previewPlayer?.release() }
        previewPlayer = null
        // 释放后不要留一块黑：把封面铺回去，视觉上还是那一集
        runCatching { showPreviewFallback() }
    }

internal fun MainActivity.ensurePreviewPlayer(): ExoPlayer {
        val host = previewHost ?: previewBox
        previewPlayer?.let { player ->
            val pv = previewView
            if (pv != null && pv.parent !== host) {
                // 换容器时先把 player 摘掉：带着正在渲染的 surface 直接 remove/add，
                // 部分电视会黑屏甚至 native crash
                pv.player = null
                (pv.parent as? ViewGroup)?.removeView(pv)
                host.addView(pv, MATCH_PARENT, MATCH_PARENT)
                pv.player = player
            }
            attachPreviewFallback(host)
            return player
        }
        val http = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(authHeaders())
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(30000)
        val base = DefaultDataSource.Factory(this, http)
        val p = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(base))
            .build()
        // 预览只是小窗：解码 4K 纯粹浪费，限到 540p
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(960, 540)
            .build()
        p.volume = 0f
        p.repeatMode = Player.REPEAT_MODE_ONE
        p.playWhenReady = true
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) previewFallback?.visibility = View.GONE
            }

            override fun onPlayerError(error: PlaybackException) {
                // 预览只是锦上添花：起不来就给封面和提示，别留一块黑
                android.util.Log.w("Preview", "预览失败：${error.errorCodeName}", error)
                currentPreview = null
                runCatching { p.stop() }
                showPreviewFallback()
            }
        })

        // 从 XML 里取：只有 XML 才能指定 surface_type=texture_view（可以安全换父容器）
        val pv = layoutInflater.inflate(R.layout.preview_player, host, false) as PlayerView
        pv.apply {
            useController = false
            setShutterBackgroundColor(Palette.bg)
            player = p
            // 预览层盖在 previewBox 上面，点击得挂它自己，否则父布局收不到
            isClickable = true
            setOnClickListener { playCurrentPreview() }
        }
        previewView = pv
        host.addView(pv, MATCH_PARENT, MATCH_PARENT)
        previewHost = host
        previewPlayer = p
        attachPreviewFallback(host)
        return p
    }

internal fun MainActivity.attachPreviewFallback(host: FrameLayout) {
        val fallback = previewFallback ?: run {
            val image = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            previewFallbackImage = image
            FrameLayout(this).apply {
                visibility = View.GONE
                isClickable = true
                setOnClickListener { playCurrentPreview() }
                addView(image, MATCH_PARENT, MATCH_PARENT)
                addView(
                    label("预览不可用 · 按 OK 播放", if (compact) 11 else 13, Palette.ink).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        background = shape(0xCC000000.toInt(), 0f)
                    },
                    FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM)
                )
            }.also { previewFallback = it }
        }
        if (fallback.parent !== host) {
            (fallback.parent as? ViewGroup)?.removeView(fallback)
            host.addView(fallback, MATCH_PARENT, MATCH_PARENT)
        }
    }

internal fun MainActivity.showPreviewFallback() {
        val image = previewFallbackImage ?: return
        val v = videoByUrl[previewUrl]
        image.setImageBitmap(null)
        image.setBackgroundColor(Palette.cover(v?.title?.hashCode() ?: 0))
        // 预览已经起不来了，只加载现成封面，不再额外从视频抽帧
        v?.thumb?.let { url ->
            val cached = Thumbs.cached(url)
            if (cached != null) {
                image.setImageBitmap(cached)
            } else {
                val w = previewBox.width.takeIf { it > 0 } ?: dp(320)
                val h = previewBox.height.takeIf { it > 0 } ?: dp(180)
                Thumbs.load(url, cfg.user, cfg.pass, w, h) { bmp ->
                    if (bmp != null) image.setImageBitmap(bmp)
                }
            }
        }
        previewFallback?.visibility = View.VISIBLE
    }

internal fun MainActivity.authHeaders(): Map<String, String> {
        val map = HashMap<String, String>()
        if (cfg.user.isNotBlank()) {
            map["Authorization"] = Credentials.basic(cfg.user, cfg.pass, Charsets.UTF_8)
        }
        return map
    }
