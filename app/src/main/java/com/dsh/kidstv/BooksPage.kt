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

internal fun MainActivity.buildBooksPage(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val box = searchBar("搜绘本名字", bookQuery, onChange = { q ->
            bookQuery = q
            renderBooks(books)
        })
        searchBooks = box
        page.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val scroller = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        booksHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            setPadding(0, dp(6), 0, dp(24))
        }
        scroller.addView(booksHost, MATCH_PARENT, WRAP_CONTENT)
        booksHost.addView(centered("正在找绘本…", Palette.ink2, "扫 NAS 上的 PDF"))
        page.addView(scroller, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        return page
    }

internal fun MainActivity.loadBooks() {
        if (booksLoaded) return
        if (!cfg.ready) {
            booksHost.removeAllViews()
            booksHost.addView(centered("还没有接入 NAS", Palette.ink2, "点右上角「家长」填一下地址"))
            return
        }
        booksLoaded = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { Books.scan(cfg) } }
            result.onSuccess { list ->
                books = list
                renderBooks(list)
            }.onFailure { e ->
                booksHost.removeAllViews()
                booksHost.addView(centered("读不到绘本目录", Palette.ink, e.message ?: "检查 NAS 连接"))
            }
        }
    }

internal fun MainActivity.renderBooks(all: List<Book>) {
        beginRebuild()
        booksHost.removeAllViews()

        val q = bookQuery.trim()
        val list = if (q.isEmpty()) all else all.filter { it.title.lowercase().contains(q.lowercase()) }

        // 手机上点之前没有"焦点"这个动作，先把最前面几本预取上
        list.take(3).forEach { BookCache.prefetch(this, it.url) }
        if (q.isNotEmpty() && list.isEmpty()) {
            booksHost.addView(centered("没找到「$q」", Palette.ink, "换个关键词试试"))
            return
        }
        if (list.isEmpty()) {
            booksHost.addView(centered("还没有绘本", Palette.ink2, "往「${cfg.booksRoot}」里放 PDF 就会出现在这里"))
            return
        }
        val perRow = gridColumns
        list.chunked(perRow).forEachIndexed { rowIndex, row ->
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                setPadding(0, 0, 0, dp(if (compact) 8 else 14))
            }
            row.forEachIndexed { i, book ->
                rowView.addView(bookCard(book, rowIndex * perRow + i))
            }
            booksHost.addView(rowView)
        }
    }

internal fun MainActivity.bookCard(book: Book, index: Int): View {
        val w = gridCardW
        val h = w * 131 / 100
        val radius = dp(if (compact) 12 else 16).toFloat()

        val frame = object : FrameLayout(this) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                super.onMeasure(widthSpec, heightSpec)
                val width = MeasureSpec.getSize(widthSpec)
                setMeasuredDimension(width, width * 131 / 100)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(w, h).apply {
                rightMargin = gridGap
            }
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
            clipToOutline = true
            elevation = dp(2).toFloat()
            background = shape(Palette.card, radius, dp(2), Palette.paper2)
        }

        // 书脊色块
        frame.addView(
            View(this).apply { setBackgroundColor(Palette.cover(index)) },
            FrameLayout.LayoutParams(dp(if (compact) 8 else 12), MATCH_PARENT, Gravity.START)
        )
        frame.addView(
            label(book.title.take(1), if (compact) 44 else 60, 0x33000000, display = true).apply {
                gravity = Gravity.CENTER
            },
            MATCH_PARENT, MATCH_PARENT
        )

        val cover = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        frame.addView(cover, MATCH_PARENT, MATCH_PARENT)
        book.cover?.let { url ->
            val cached = Thumbs.cached(url)
            if (cached != null) {
                cover.setImageBitmap(cached)
            } else {
                Thumbs.load(url, cfg.user, cfg.pass, w, h) { bmp ->
                    if (bmp != null) cover.setImageBitmap(bmp)
                }
            }
        }

        val title = label(book.title, if (compact) 11 else 14, Palette.ink, display = true).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(if (compact) 14 else 20), dp(if (compact) 10 else 14), dp(8), 0)
        }
        frame.addView(title, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        frame.addView(
            label("PDF", if (compact) 9 else 11, Palette.ink3).apply {
                setPadding(dp(if (compact) 14 else 20), 0, 0, dp(if (compact) 8 else 12))
            },
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM)
        )

        frame.setOnFocusChangeListener { v, has ->
            // 焦点到这本就先下载，点开基本秒开
            if (has) BookCache.prefetch(this, book.url)
            v.animate().scaleX(if (has) 1.04f else 1f).scaleY(if (has) 1.04f else 1f)
                .setDuration(120).start()
            v.elevation = dp(if (has) 14 else 2).toFloat()
            v.background = shape(
                Palette.card, radius,
                dp(if (has) 4 else 2),
                if (has) Palette.ink else Palette.paper2
            )
        }
        frame.setOnClickListener {
            if (bookQuery.isNotBlank()) SearchHistory.add(this, bookQuery)
            startActivity(Intent(this, BookActivity::class.java).apply {
                putExtra("url", book.url)
                putExtra("title", book.title)
            })
        }
        return frame
    }
