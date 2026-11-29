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

internal fun MainActivity.buildAllPage(): View {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val box = searchBar(
            "搜系列名（比如 小猪佩奇 / Little Fox）", videoQuery,
            onChange = { q ->
                videoQuery = q
                selectedSeries = 0
                renderAll(sections)
            },
            onBox = { allSearchBox = it }
        )
        searchAll = box
        page.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 二级 tab：一个系列一个胶囊，焦点一到就切换
        // 系列胶囊按行排布：一屏看得到十几个，不用横着滑半天找。
        // 但这块必须有高度上限 —— 之前它把整个页面吃掉 751px，
        // 下面的分集列表被挤成 0 高度，看起来就是「剧集里没有任何视频」。
        seriesStripHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(6))
            clipChildren = false
        }
        seriesStripScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(seriesStripHost, MATCH_PARENT, WRAP_CONTENT)
        }
        page.addView(
            seriesStripScroll,
            LinearLayout.LayoutParams(MATCH_PARENT, dp(if (compact) 132 else 196))
        )

        val body = LinearLayout(this).apply {
            orientation = if (compact) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            clipChildren = false
        }
        page.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        episodeList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(if (compact) 4 else 12), dp(16))
        }
        scroller.addView(episodeList, MATCH_PARENT, WRAP_CONTENT)
        libScroller = scroller
        scroller.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val sec = libSection ?: return@setOnScrollChangeListener
            val shown = sec.videos
            if (episodeList.childCount >= shown.size) return@setOnScrollChangeListener
            val child = episodeList.getChildAt(episodeList.childCount - 1) ?: return@setOnScrollChangeListener
            if (child.bottom - scrollY < scroller.height + dp(200)) {
                appendEpisodes(sec, episodeList.childCount)
            }
        }
        allHost = episodeList

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(if (compact) 4 else 20), 0, 0, 0)
        }
        libPreviewBox = aspectBox()
        right.addView(libPreviewBox, MATCH_PARENT, WRAP_CONTENT)

        libPreviewSeries = label("", if (compact) 18 else 26, Palette.ink, display = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(if (compact) 8 else 14), 0, 0)
        }
        right.addView(libPreviewSeries)

        libPreviewEpisode = label("", if (compact) 12 else 15, Palette.ink2).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        right.addView(libPreviewEpisode)

        val playRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(if (compact) 8 else 12), 0, 0)
        }
        playRow.addView(label("▶", if (compact) 10 else 12, Palette.ink3).apply { setPadding(0, 0, dp(6), 0) })
        playRow.addView(
            label("OK 全屏播放 · 预览静音", if (compact) 10 else 12, Palette.ink3),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        )
        playRow.addView(playPill("看正片") { libSection?.let { sec -> playList(sec.videos, libIndex) } })
        right.addView(playRow)

        if (compact) {
            body.addView(right, MATCH_PARENT, WRAP_CONTENT)
            body.addView(scroller, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        } else {
            body.addView(scroller, LinearLayout.LayoutParams(dp(340), MATCH_PARENT))
            body.addView(right, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        return page
    }

internal fun MainActivity.aspectBox(): FrameLayout = object : FrameLayout(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val cap = (resources.displayMetrics.heightPixels * 0.42f).toInt()
            setMeasuredDimension(w, minOf((w * 9) / 16, cap))
        }
    }.apply {
        background = shape(Palette.bg, dp(if (compact) 12 else 20).toFloat())
        clipToOutline = true
    }

internal fun MainActivity.playPill(text: String, onClick: () -> Unit): TextView =
        label(text, if (compact) 11 else 13, Palette.onAccent, display = true).apply {
            setPadding(
                dp(if (compact) 12 else 16), dp(if (compact) 6 else 8),
                dp(if (compact) 12 else 16), dp(if (compact) 6 else 8)
            )
            background = shape(Palette.coral, dp(999).toFloat())
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, has ->
                v.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f)
                    .setDuration(120).start()
                v.background = shape(if (has) Palette.ink else Palette.coral, dp(999).toFloat())
                (v as TextView).setTextColor(Palette.onAccent)
            }
        }

internal fun MainActivity.renderAll(list: List<Section>) {
        beginRebuild()
        seriesStripHost.removeAllViews()
        episodeList.removeAllViews()
        seriesTabBinds.clear()
        libSection = null

        val q = videoQuery.trim()
        val shown = if (q.isEmpty()) list else list.filter { it.title.lowercase().contains(q.lowercase()) }

        if (shown.isEmpty()) {
            libPreviewSeries.text = ""
            libPreviewEpisode.text = ""
            episodeList.addView(
                centered(
                    if (q.isEmpty()) "NAS 上还没找到视频" else "没有名字包含「$q」的系列",
                    Palette.ink2,
                    if (q.isEmpty()) "去「家长」里检查目录" else "点搜索框右边「清空」看全部"
                )
            )
            return
        }

        if (selectedSeries >= shown.size) selectedSeries = 0
        fillSeriesTabs(shown)
        paintSeriesTabs()
        renderEpisodes(shown, shown[selectedSeries])
    }

internal fun MainActivity.fillSeriesTabs(shown: List<Section>) {
        seriesStripHost.removeAllViews()
        seriesTabBinds.clear()

        val perRow = if (compact) 2 else 4
        val twoRows = perRow * 2
        val limit = if (seriesExpanded || shown.size <= twoRows) shown.size else twoRows

        var index = 0
        while (index < limit) {
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                setPadding(0, 0, 0, dp(6))
            }
            val end = (index + perRow).coerceAtMost(limit)
            for (i in index until end) {
                rowView.addView(seriesTab(shown[i], i, shown))
            }
            seriesStripHost.addView(rowView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            index = end
        }

        // 高度跟着内容走：内容只有两行时不要把 196dp 全占掉（那样中间会空一大块）
        val cap = dp(if (compact) 132 else 196)
        seriesStripHost.post {
            val content = seriesStripHost.height
            val target = if (content in 1 until cap) content else cap
            val lp = seriesStripScroll.layoutParams
            if (lp.height != target) {
                lp.height = target
                seriesStripScroll.layoutParams = lp
                seriesStripScroll.requestLayout()
            }
        }

        if (shown.size > twoRows) {
            val more = label(
                if (seriesExpanded) "收起" else "全部 ${shown.size} 个系列 ▽",
                if (compact) 11 else 14, Palette.ink3
            ).apply {
                setPadding(dp(12), dp(6), dp(12), dp(6))
                isFocusable = true
                isClickable = true
                noDefaultFocusRing()
                setOnClickListener {
                    seriesExpanded = !seriesExpanded
                    fillSeriesTabs(shown)
                    paintSeriesTabs()
                }
                setOnFocusChangeListener { v, has ->
                    (v as TextView).setTextColor(if (has) Palette.ink else Palette.ink3)
                }
            }
            seriesStripHost.addView(more, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            })
        }
    }

internal fun MainActivity.seriesTab(sec: Section, index: Int, shown: List<Section>): View {
        val tv = label(sec.title, if (compact) 12 else 15, Palette.ink2, display = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(
                dp(if (compact) 10 else 14), dp(if (compact) 5 else 7),
                dp(if (compact) 10 else 14), dp(if (compact) 5 else 7)
            )
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
            setOnFocusChangeListener { v, has ->
                v.scaleX = if (has) 1.06f else 1f
                v.scaleY = if (has) 1.06f else 1f
                if (!has) return@setOnFocusChangeListener
                if (selectedSeries != index) {
                    selectedSeries = index
                    paintSeriesTabs()
                    // 遥控器连按时焦点会快速划过一串 tab：
                    // 停 90ms 再渲染，划过去的那些不白建列表（否则大系列要卡好几秒）
                    seriesRenderJob?.let { handler.removeCallbacks(it) }
                    val job = Runnable { renderEpisodes(shown, shown[index]) }
                    seriesRenderJob = job
                    handler.postDelayed(job, 90)
                } else {
                    paintSeriesTabs()
                }
            }
            setOnClickListener {
                seriesRenderJob?.let { handler.removeCallbacks(it) }
                selectedSeries = index
                renderEpisodes(shown, shown[index], grabFocus = true)
                paintSeriesTabs()
            }
        }
        val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        lp.rightMargin = dp(8)
        tv.layoutParams = lp
        seriesTabBinds.add { on ->
            tv.setTextColor(if (on) Palette.onAccent else Palette.ink2)
            tv.background = shape(if (on) Palette.coral else Palette.card, dp(999).toFloat())
        }
        return tv
    }

internal fun MainActivity.paintSeriesTabs() {
        seriesTabBinds.forEachIndexed { i, bind -> bind(i == selectedSeries) }
    }

internal fun MainActivity.renderEpisodes(shown: List<Section>, sec: Section, grabFocus: Boolean = false) {
        val same = libSection === sec && episodeList.childCount == sec.videos.size && sec.videos.isNotEmpty()
        libSection = sec
        if (!same) {
            libIndex = 0
            libRowBinds.clear()
            episodeList.removeAllViews()
            // 一次只建 60 行：Little Fox 这种 400+ 集的系列，全建一遍要卡一两秒
            appendEpisodes(sec, 0)
        }
        if (sec.videos.isNotEmpty()) showLibPreview(sec, libIndex.coerceIn(0, sec.videos.size - 1))
        // 只有「按 OK 选定这个系列」才把焦点送进分集列表；
        // 遥控器左右滑过 tab 时如果也抢焦点，就会一格都滑不动，直接被拽下来。
        if (grabFocus && tab == 1) episodeList.post { episodeList.getChildAt(0)?.requestFocus() }
    }

internal fun MainActivity.appendEpisodes(sec: Section, from: Int) {
        val end = (from + 60).coerceAtMost(sec.videos.size)
        for (i in from until end) {
            episodeList.addView(libRow(sec, sec.videos[i], i))
        }
    }

internal fun MainActivity.libRow(sec: Section, v: Video, index: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(if (compact) 6 else 8), dp(12), dp(if (compact) 6 else 8))
            background = shape(Color.TRANSPARENT, dp(14).toFloat())
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
        }
        row.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(2) }

        // 左边的珊瑚竖条：焦点在哪一行，远看也一眼能认出来
        val bar = View(this).apply {
            background = shape(Palette.coral, dp(3).toFloat())
            visibility = View.INVISIBLE
        }
        row.addView(bar, dp(4), dp(if (compact) 26 else 40))

        // 已看 / 未看：比原来的 01/02 序号有用得多
        val watched = historyUrls.contains(v.url)
        val dotSize = dp(if (compact) 7 else 9)
        val mark = View(this).apply {
            background = if (watched) shape(Palette.coral, dp(99).toFloat())
            else shape(Color.TRANSPARENT, dp(99).toFloat(), dp(1), Palette.ink3)
        }
        row.addView(mark, LinearLayout.LayoutParams(dotSize, dotSize).apply {
            leftMargin = dp(10); rightMargin = dp(if (compact) 8 else 12)
        })

        val thumbW = dp(if (compact) 84 else 108)
        val thumbH = thumbW * 9 / 16
        val thumb = FrameLayout(this).apply {
            background = shape(Palette.cover(index), dp(8).toFloat())
            clipToOutline = true
        }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        thumb.addView(img, MATCH_PARENT, MATCH_PARENT)
        bindCover(img, v.thumb, coverUrlFor[sec.title], thumbW, thumbH)
        row.addView(thumb, thumbW, thumbH)

        val title = label(v.title, if (compact) 13 else 18, Palette.ink2).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(if (compact) 12 else 16), 0, 0, 0)
        }
        row.addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val dot = dp(if (compact) 24 else 32)
        val playDot = label("▶", if (compact) 10 else 13, Palette.onAccent, display = true).apply {
            gravity = Gravity.CENTER
            background = shape(Palette.coral, dp(999).toFloat())
            visibility = View.GONE
        }
        row.addView(playDot, LinearLayout.LayoutParams(dot, dot))

        fun bind(on: Boolean) {
            row.background = shape(
                if (on) Palette.card else Color.TRANSPARENT,
                dp(14).toFloat(),
                if (on) dp(1) else 0,
                if (on) Palette.ink else Color.TRANSPARENT
            )
            row.scaleX = if (on) 1.02f else 1f
            row.scaleY = if (on) 1.02f else 1f
            row.pivotX = 0f
            title.setTextColor(if (on) Palette.ink else Palette.ink2)
            bar.visibility = if (on) View.VISIBLE else View.INVISIBLE
            playDot.visibility = if (on) View.VISIBLE else View.GONE
        }
        libRowBinds.add(::bind)
        bind(false)

        row.setOnFocusChangeListener { _, has ->
            if (has) {
                libRowBinds.forEachIndexed { i, bind -> bind(i == index) }
                showLibPreview(sec, index)
                // 让焦点行停在大约屏幕 1/3 处，连按不会贴着上下边
                libScroller?.let { sc ->
                    val y = row.top - (sc.height / 3)
                    sc.smoothScrollTo(0, y.coerceAtLeast(0))
                }
            } else {
                bind(false)
            }
        }
        // 和「随心看」一致：手机上点行只选中并预览，播放交给右侧大画面/「看正片」
        row.setOnClickListener {
            if (row.isInTouchMode) {
                libRowBinds.forEachIndexed { i, bind -> bind(i == index) }
                showLibPreview(sec, index)
            } else {
                playList(sec.videos, index)
            }
        }
        return row
    }

internal fun MainActivity.showLibPreview(sec: Section, index: Int) {
        val v = sec.videos.getOrNull(index) ?: return
        libSection = sec
        libIndex = index
        libPreviewSeries.text = sec.title
        libPreviewEpisode.text = v.title
        // 只有「视频目录」在前台时才真的起播，否则会把随心看的预览抢走
        if (tab != 1) return
        previewHost = libPreviewBox
        showPreview(v)
    }
