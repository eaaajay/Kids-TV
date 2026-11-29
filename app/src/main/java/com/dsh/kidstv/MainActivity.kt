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

@OptIn(UnstableApi::class)
class MainActivity : Activity() {

    internal lateinit var cfg: NasConfig

    internal lateinit var tabWatch: TextView
    internal lateinit var tabAll: TextView
    internal lateinit var tabBooks: TextView
    internal lateinit var tabParent: TextView
    internal lateinit var pageWatch: View
    internal lateinit var pageAll: View
    internal lateinit var pageBooks: View
    internal lateinit var pageParent: ParentPanel
    internal lateinit var booksHost: LinearLayout
    internal lateinit var watchList: LinearLayout
    internal lateinit var allHost: LinearLayout
    internal var searchAll: LinearLayout? = null
    internal var allSearchBox: EditText? = null

    // 扫描状态：顶部那行要能看出「还在动」，而不是卡死
    internal var scanStep: String = "连接 NAS"
    internal var scanStartAt: Long = 0L
    internal var scanTicker: Runnable? = null
    internal val handler = Handler(Looper.getMainLooper())
    internal var seriesRenderJob: Runnable? = null
    /** 这次按键是不是左右方向键：用来判断 tab 焦点是「横移过来的」还是「下往上顶过来的」 */
    internal var horizontalKey = false
    internal var searchBooks: LinearLayout? = null
    internal var videoQuery: String = ""
    internal var bookQuery: String = ""
    internal var watchQuery: String = ""
    internal var watchAll: List<Video> = emptyList()
    internal lateinit var previewBox: FrameLayout
    /** 视频目录页的预览容器（和随心看共用同一个播放器，切 tab 时挪过去） */
    internal lateinit var libPreviewBox: FrameLayout
    internal lateinit var libPreviewSeries: TextView
    internal lateinit var libPreviewEpisode: TextView
    internal lateinit var seriesStripHost: LinearLayout
    internal lateinit var seriesStripScroll: ScrollView
    internal lateinit var episodeList: LinearLayout
    internal val seriesTabBinds = ArrayList<(Boolean) -> Unit>()
    internal var selectedSeries = 0
    internal var seriesExpanded = false
    internal var libSection: Section? = null
    internal var libIndex = 0
    /** 分集行的选中态重绘；触摸和遥控器共用 */
    internal val libRowBinds = ArrayList<(Boolean) -> Unit>()
    internal var libScroller: ScrollView? = null
    /** 已看过的 url，用来在分集列表里点一个圆点 */
    internal var historyUrls: Set<String> = emptySet()
    /** 预览播放器当前挂在哪个容器里 */
    internal var previewHost: FrameLayout? = null
    internal lateinit var previewSeries: TextView
    internal lateinit var previewEpisode: TextView
    internal lateinit var subtitle: TextView

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal var sections: List<Section> = emptyList()
    /** 当前显示的是不是演示片（用来判断"连不上 NAS"要不要盖掉演示墙） */
    internal var showingDemo = false
    /** 启动时盖在内容上的「正在扫描」，扫完才露出主界面 */
    internal lateinit var splash: View
    internal lateinit var splashStep: TextView
    internal var books: List<Book> = emptyList()
    internal var booksLoaded = false
    internal var shuffled: List<Video> = emptyList()
    internal var tab = 0

    /** 每集属于哪个系列（随心看只拿得到扁平列表） */
    internal var seriesOf: Map<String, String> = emptyMap()
    /** 系列 -> 用来抽封面的那一集（每个系列只抽一次） */
    internal var coverUrlFor: Map<String, String> = emptyMap()
    /** url -> Video，历史卡片查封面用 */
    internal var videoByUrl: Map<String, Video> = emptyMap()
    internal var previewPlayer: ExoPlayer? = null
    internal var previewView: PlayerView? = null
    /** 预览起不来时盖在上面的封面和提示；和 PlayerView 一起随 tab 挪容器 */
    internal var previewFallback: FrameLayout? = null
    internal var previewFallbackImage: ImageView? = null
    internal var previewJob: Job? = null
    internal var currentPreview: String? = null
    /** 最近一次「焦点落在可预览行」上的时间 */
    internal var previewActiveAt: Long = 0L
    internal var previewIdleJob: Runnable? = null
    /**
     * 正在重建内容区。
     * removeAllViews 会让焦点短暂悬空，系统可能把焦点塞给最近的 tab，
     * 这时 tab 的「焦点即切页」会误触发（点开一个目录却跳回随心看）。
     */
    internal var rebuilding: Boolean = false

    internal fun beginRebuild() {
        rebuilding = true
        Handler(Looper.getMainLooper()).postDelayed({ rebuilding = false }, 700)
    }


    /** 窄屏（手机竖屏）紧凑排版；电视上仍是 10 尺大字 */
    internal val compact: Boolean get() = resources.configuration.screenWidthDp < 600
    internal val padH: Int get() = dp(if (compact) 18 else 52)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        Thumbs.init(this)
        Frames.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()

        cfg = Prefs.load(this)
        setContentView(buildUi())

        if (cfg.ready) {
            // 和 kidsbox 一样：每次冷启动都过一遍启动页。
            // 但有缓存时不让人干等 —— 露个脸就淡出，扫描继续在后台跑。
            val hadCache = showCached()
            showSplash()
            // 计时要从“启动页真的画出来”开始算，否则 onCreate 到首帧就过去了 1 秒，
            // banner 等于没显示。先 post 等布局完成，再延时。
            if (hadCache) splash.post { splash.postDelayed({ hideSplash() }, 700) }
            refresh()
        } else {
            renderDemo()
            // 还没配置 NAS：直接展示内嵌的家长页，不再另起一个 Activity。
            if (savedInstanceState == null) switchTab(3)
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemUi()
        // 两个视频页返回前台都要恢复预览；以前只处理 tab 0，
        // 从全屏播放返回视频目录时会停在暂停帧。
        val preview = currentPreview
        if ((tab == 0 || tab == 1) && preview != null) {
            if (previewPlayer?.currentMediaItem == null) {
                // onPause 可能刚好取消了尚未执行的延迟起播，重新设一次片源
                videoByUrl[preview]?.let { showPreview(it, force = true) }
            } else {
                previewPlayer?.play()
            }
        }
        // 看完一集回到列表，「已看」小圆点要立刻更新，不能等下次全量扫描
        val watchedNow = History.load(this).map { it.url }.toSet()
        if (watchedNow != historyUrls && sections.isNotEmpty()) {
            historyUrls = watchedNow
            renderAll(sections)
        }
        // 整份配置比对，不能只比 cacheKey（scheme+host+port+path）：
        // 只改账号或密码时地址没变，旧代码会一直拿旧密码去请求，只有杀进程才生效。
        val now = Prefs.load(this)
        if (now != cfg) applyConfig(now)
        if (tab == 3) pageParent.onShow()
    }

    /** 家长页保存配置后，不退出主页也能立即重扫。 */
    internal fun applyConfig(now: NasConfig) {
        cfg = now
        booksLoaded = false
        books = emptyList()
        currentPreview = null
        if (now.ready) {
            if (!showCached()) showSplash()
            refresh()
        } else {
            // 家长把 NAS 清空了：退回演示墙，别继续显示上一份内容
            sections = emptyList()
            seriesOf = emptyMap()
            renderDemo()
        }
        // 停在绘本页时也要跟着换掉旧 NAS 的书（否则卡片还在，点开却全是旧地址）
        if (tab == 2) loadBooks()
    }

    override fun onPause() {
        super.onPause()
        // 连延迟起播也一起取消，否则退到播放页后，260ms 前的预览任务还会在后台开流
        previewJob?.cancel()
        previewPlayer?.pause()
        pageParent.onHide()
    }

    override fun onDestroy() {
        previewIdleJob?.let { handler.removeCallbacks(it) }
        pageParent.onHide()
        scope.cancel()
        previewView?.player = null
        previewPlayer?.release()
        previewPlayer = null
        super.onDestroy()
    }

    internal fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    // ---------------- 骨架 ----------------

    internal fun buildUi(): View {
        val root = FrameLayout(this)
        root.addView(DottedPaperView(this), MATCH_PARENT, MATCH_PARENT)

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, dp(if (compact) 14 else 26), padH, dp(if (compact) 8 else 16))
        }
        root.addView(column, MATCH_PARENT, MATCH_PARENT)

        column.addView(header())

        val content = FrameLayout(this)
        column.addView(content, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        pageWatch = buildWatchPage()
        pageAll = buildAllPage()
        pageBooks = buildBooksPage()
        pageParent = ParentPanel(this, ::applyConfig)
        content.addView(pageWatch, MATCH_PARENT, MATCH_PARENT)
        content.addView(pageAll, MATCH_PARENT, MATCH_PARENT)
        content.addView(pageBooks, MATCH_PARENT, MATCH_PARENT)
        content.addView(pageParent, MATCH_PARENT, MATCH_PARENT)
        pageAll.visibility = View.INVISIBLE
        pageBooks.visibility = View.INVISIBLE
        pageParent.visibility = View.INVISIBLE

        paintTabs()
        startPreviewIdleWatch()
        root.addView(buildSplash(), MATCH_PARENT, MATCH_PARENT)
        return root
    }

    internal fun buildSplash(): View {
        val wrap = FrameLayout(this).apply {
            setBackgroundColor(Palette.paper)
            visibility = View.GONE
            isClickable = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        col.addView(label("夏夏爱学习", if (compact) 26 else 40, Palette.ink, display = true).apply {
            gravity = Gravity.CENTER
        })
        // 圆角进度条：系统 ProgressBar 的轨道是直角的，套一层圆角容器裁一下
        val track = FrameLayout(this).apply {
            background = shape(Palette.paper2, dp(999).toFloat())
            clipToOutline = true
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Palette.coral)
            progressBackgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
        }
        track.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, dp(if (compact) 5 else 6), Gravity.CENTER_VERTICAL))
        col.addView(
            track,
            LinearLayout.LayoutParams(dp(if (compact) 220 else 420), dp(if (compact) 5 else 6)).apply { topMargin = dp(26) }
        )
        splashStep = label("正在连接 NAS…", if (compact) 13 else 16, Palette.ink2).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        col.addView(splashStep)
        col.addView(
            label("第一次扫描会慢一点，之后有缓存就秒开", if (compact) 11 else 13, Palette.ink3).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(8), 0, 0)
            }
        )
        wrap.addView(col, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        splash = wrap
        return wrap
    }

    internal fun showSplash() {
        splash.alpha = 1f
        splash.visibility = View.VISIBLE
        splashStep.text = "正在连接 NAS…"
        // 中继慢的时候别把人永远锁在启动页：45 秒还没扫完就先放行
        scope.launch {
            delay(45_000)
            if (splash.visibility == View.VISIBLE) hideSplash()
        }
    }

    internal fun hideSplash() {
        if (splash.visibility != View.VISIBLE) return
        splash.animate().alpha(0f).setDuration(220)
            .withEndAction { splash.visibility = View.GONE }
            .start()
    }

    internal fun header(): View {
        // 状态一行、四个 tab 居中一行（都放在屏幕中间，不再挤右上角）
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, dp(if (compact) 8 else 14))
        }

        subtitle = label("", if (compact) 11 else 13, Palette.ink3).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        col.addView(subtitle, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(if (compact) 6 else 10), 0, 0)
        }
        tabWatch = tabPill("随心看", 0)
        tabAll = tabPill("视频目录", 1)
        tabBooks = tabPill("绘本", 2)
        tabParent = tabPill("家长", 3)
        tabs.addView(tabWatch)
        tabs.addView(tabAll)
        tabs.addView(tabBooks)
        tabs.addView(tabParent)

        col.addView(tabs, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        return col
    }

    internal fun tabTextSize(): Float = if (compact) 15f else 22f
    internal fun tabPadH(): Int = dp(if (compact) 14 else 26)
    internal fun tabPadV(): Int = dp(if (compact) 7 else 11)

    internal fun tabPill(text: String, index: Int): TextView {
        val tv = label(text, tabTextSize(), Palette.ink2, display = true).apply {
            setPadding(tabPadH(), tabPadV(), tabPadH(), tabPadV())
            background = shape(Color.TRANSPARENT, dp(24).toFloat())
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
            setOnClickListener { switchTab(index) }
            // 焦点一到 tab 就切页，不用再按 OK
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    paintTabs()
                    return@setOnFocusChangeListener
                }
                if (rebuilding) {
                    paintTabs()
                    return@setOnFocusChangeListener
                }
                if (horizontalKey) {
                    // 左右键在 tab 之间移动：焦点到哪就切到哪，保持一碰就切的手感
                    if (tab != index) switchTab(index) else paintTabs()
                } else {
                    // 从内容区按 ↑ 上来的：把焦点拉回当前 tab，
                    // 否则会落到最左边的「随心看」上，直接把页面切走
                    val current = when (tab) {
                        0 -> tabWatch
                        1 -> tabAll
                        2 -> tabBooks
                        else -> tabParent
                    }
                    if (current !== this) {
                        current.post { current.requestFocus() }
                    }
                    paintTabs()
                }
            }
        }
        val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        lp.rightMargin = dp(if (compact) 6 else 10)
        tv.layoutParams = lp
        return tv
    }

    internal fun paintTabs() {
        listOf(tabWatch to 0, tabAll to 1, tabBooks to 2, tabParent to 3).forEach { (tv, i) ->
            val on = tab == i
            val focused = tv.hasFocus()
            tv.setTextColor(if (focused || on) Palette.paper else Palette.ink2)
            tv.background = shape(
                when {
                    focused -> Palette.coral
                    on -> Palette.ink
                    else -> Color.TRANSPARENT
                },
                dp(999).toFloat()
            )
            tv.scaleX = if (focused) 1.08f else 1f
            tv.scaleY = if (focused) 1.08f else 1f
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            horizontalKey = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onBackPressed() {
        // 任何非「随心看」的 tab，返回先回随心看；再按一次才退出。
        // 以前只有家长页这么处理，在视频目录/绘本里按返回会直接退出 App。
        if (tab != 0) {
            switchTab(0)
            tabWatch.post { tabWatch.requestFocus() }
            return
        }
        super.onBackPressed()
    }

    internal fun switchTab(index: Int) {
        if (tab == index) return
        // 换页时把输入法收掉，别让键盘盖着新页面
        if (currentFocus is EditText) hideKeyboard()
        tab = index
        paintTabs()
        // 用 INVISIBLE 而不是 GONE：GONE 的页面不参与测量，
        // 里面渲染出来的列表会按 0 宽高算，切过去就是一片空白
        pageWatch.visibility = if (index == 0) View.VISIBLE else View.INVISIBLE
        pageAll.visibility = if (index == 1) View.VISIBLE else View.INVISIBLE
        pageBooks.visibility = if (index == 2) View.VISIBLE else View.INVISIBLE
        pageParent.visibility = if (index == 3) View.VISIBLE else View.INVISIBLE
        // 焦点留在 tab 上：左右键换 tab，OK 选中，按下键进内容区
        previewHost = if (index == 0) previewBox else libPreviewBox
        if (index == 0) {
            previewPlayer?.play()
        } else {
            previewPlayer?.pause()
        }
        if (index == 1) {
            libSection?.let { sec -> showLibPreview(sec, libIndex) }
            previewPlayer?.play()
        }
        if (index == 2) loadBooks()
        // 家长页只在可见时开配对服务
        if (index == 3) pageParent.onShow() else pageParent.onHide()
    }

    // ---------------- Tab 1：随心看 ----------------



    /** 列表项：左边封面，右边上面剧名、下面集名 */

    internal var previewUrl: String? = null
    /** 触摸模式下当前"选中"的是第几行（手机上没有焦点概念） */
    internal var selectedWatch = 0
    /** 每一行怎么根据选中状态重绘自己 */
    internal val watchRowBinds = ArrayList<(Boolean) -> Unit>()

    /** 顶部「最近看过」横向条 */


    /** 手机上点一行：只切换预览，不直接播 */

    /** 点预览大画面：视频目录按当前系列起播，随心看按随机列表起播 */

    /** 点/聚焦「全屏播放」胶囊：从当前预览的这一集开始播 */

    /** 焦点落到哪一行，右边就播哪一集（静音、循环、260ms 防抖） */


    /** 失败提示跟播放器放在同一个容器里，切 tab 时一起挪 */



    // ---------------- Tab 2：视频目录 ----------------


    /** 16:9 预览框，高度不超过屏幕的 42%（手机上横屏时给列表留位置） */

    /** 珊瑚色「看正片」胶囊；焦点态变成浅色实心（和顶部 tab 一致） */

    /**
     * 搜索区：输入框 + 历史记录。
     * 遥控器按 OK 调出输入法；框里为空时把最近搜过的词摆出来，点一下就填回去。
     */




    /** 系列胶囊按行铺；默认两行，点「全部 N 个系列」展开 */

    /** 二级 tab 胶囊 */



    /** 往分集列表里再补一批（默认 60 行） */

    /** 视频目录里的分集行：已看标记 + 封面 + 集名 */


    /** 卡片间距 */
    internal val gridGap: Int get() = dp(if (compact) 10 else 18)

    /** 一行放几张：按可用宽度算，最小卡宽 190dp（手机 170dp），保证不会被裁 */
    internal val gridColumns: Int by lazy {
        val content = resources.displayMetrics.widthPixels - 2 * padH
        val minCard = dp(if (compact) 170 else 190)
        ((content + gridGap) / (minCard + gridGap)).coerceIn(2, 6)
    }

    /** 每张卡片实际宽度：把一行铺满，最后一行也不会忽宽忽窄 */
    internal val gridCardW: Int by lazy {
        val content = resources.displayMetrics.widthPixels - 2 * padH
        (content - (gridColumns - 1) * gridGap) / gridColumns
    }

    internal fun row(gap: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        clipChildren = false
        setPadding(0, 0, 0, dp(gap))
    }

    /** 有同名封面图就用图；没有就从视频里抽一帧；都不行就留彩色占位 */
    internal fun bindCover(img: ImageView, coverUrl: String?, frameUrl: String?, w: Int, h: Int) {
        if (coverUrl != null) {
            val cached = Thumbs.cached(coverUrl)
            if (cached != null) {
                img.setImageBitmap(cached)
                return
            }
            Thumbs.load(coverUrl, cfg.user, cfg.pass, w, h) { bmp ->
                if (bmp != null) {
                    img.alpha = 0f
                    img.setImageBitmap(bmp)
                    img.animate().alpha(1f).setDuration(180).start()
                }
            }
            return
        }
        if (frameUrl == null) return
        val cached = Frames.cached(frameUrl)
        if (cached != null) {
            img.setImageBitmap(cached)
            return
        }
        Frames.load(frameUrl, cfg.user, cfg.pass, w, h) { bmp ->
            if (bmp != null) {
                img.alpha = 0f
                img.setImageBitmap(bmp)
                img.animate().alpha(1f).setDuration(180).start()
            }
        }
    }





    // ---------------- 数据 ----------------

    /** 有缓存就直接渲染并返回 true；没有就返回 false（调用方决定要不要盖启动页） */
    internal fun showCached(): Boolean {
        val cached = Library.loadCache(this, cfg)
        if (cached != null && cached.isNotEmpty()) {
            showingDemo = false
            renderData(cached)
            return true
        }
        showStatus("正在连接 NAS…")
        return false
    }

    internal fun refresh() {
        startScanTicker()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    Library.scan(this@MainActivity, cfg) { step ->
                        scanStep = step
                        runOnUiThread {
                            subtitle.text = scanText()
                            if (splash.visibility == View.VISIBLE) splashStep.text = scanText()
                        }
                    }
                }
            }
            result.onSuccess { list ->
                stopScanTicker()
                // 演示模式下 sections 不是空的，以前用 sections.isEmpty() 判断，
                // 失败时错误会被整个吞掉，界面永远停在「正在连接 NAS…」，家长一脸懵。
                hideSplash()
                val wasDemo = showingDemo
                showingDemo = false
                if (list.isEmpty()) {
                    if (sections.isEmpty() || wasDemo) {
                        showEmpty("NAS 里还没有视频", "把英语视频放进 ${cfg.rootPath} 就行")
                    }
                    return@onSuccess
                }
                Library.saveCache(this@MainActivity, cfg, list)
                renderData(list)
            }.onFailure { e ->
                stopScanTicker()
                hideSplash()
                // 以前出错只改了列表区，顶部还挂着「扫描中…」，看着就像卡死
                subtitle.visibility = View.VISIBLE
                subtitle.text = "连不上 NAS"
                if (sections.isEmpty() || showingDemo) {
                    val why = e.message?.takeIf { it.isNotBlank() } ?: "连接超时"
                    showEmptyAction(
                        "连不上 NAS",
                        "$why\n${cfg.base}${cfg.rootPath}",
                        "重试"
                    ) { refresh() }
                }
            }
        }
    }

    internal fun renderData(list: List<Section>) {
        sections = list

        seriesOf = list.flatMap { sec -> sec.videos.map { it.url to sec.title } }.toMap()
        historyUrls = History.load(this).map { it.url }.toSet()
        coverUrlFor = list.mapNotNull { sec ->
            sec.videos.firstOrNull()?.let { sec.title to it.url }
        }.toMap()
        videoByUrl = list.flatMap { it.videos }.associateBy { it.url }
        val flat = list.flatMap { it.videos }
        // 状态行平时不显示：只在扫描中 / 出错时出现
        subtitle.text = ""
        subtitle.visibility = View.GONE
        // 随机顺序按"本地日期"固定：同一天怎么刷新都一样，孩子能找到刚看的那集；
        // 跨天自动换一批。素材变了列表自然会变。
        renderWatch(flat.shuffled(dayRandom()).take(if (compact) 30 else 40))
        renderAll(list)
        paintTabs()
    }

    /** 以本地日期为种子的随机源 */
    internal fun dayRandom(): kotlin.random.Random {
        val now = System.currentTimeMillis()
        val offset = java.util.TimeZone.getDefault().getOffset(now)
        return kotlin.random.Random((now + offset) / 86_400_000L)
    }

    internal fun renderDemo() {
        showingDemo = true
        runCatching {
            renderData(listOf(Demo.section(this)))
            subtitle.text = ""
            subtitle.visibility = View.GONE
        }.onFailure {
            showEmpty("还没有接入 NAS", "点右上角「家长」，用手机填一下 NAS 地址")
        }
    }

    internal fun showStatus(msg: String) {
        watchList.removeAllViews()
        watchList.addView(centered(msg, Palette.ink2, "正在读取 NAS 上的目录"))
        allHost.removeAllViews()
        allHost.addView(centered(msg, Palette.ink2, ""))
    }

    internal fun scanText(): String {
        val sec = if (scanStartAt == 0L) 0 else ((System.currentTimeMillis() - scanStartAt) / 1000).toInt()
        return if (sec < 3) "扫描中：$scanStep" else "扫描中：$scanStep · ${sec}s"
    }

    internal fun startScanTicker() {
        stopScanTicker()
        scanStep = "连接 NAS"
        scanStartAt = System.currentTimeMillis()
        subtitle.visibility = View.VISIBLE
        subtitle.text = scanText()
        val tick = object : Runnable {
            override fun run() {
                subtitle.text = scanText()
                if (splash.visibility == View.VISIBLE) splashStep.text = scanText()
                handler.postDelayed(this, 1000)
            }
        }
        scanTicker = tick
        handler.postDelayed(tick, 1000)
    }

    internal fun stopScanTicker() {
        scanTicker?.let { handler.removeCallbacks(it) }
        scanTicker = null
    }

    /** 空状态 + 一个能聚焦的「重试」按钮（电视上点得到） */
    internal fun showEmptyAction(title: String, detail: String, actionLabel: String, action: () -> Unit) {
        watchList.removeAllViews()
        allHost.removeAllViews()

        fun build(): LinearLayout {
            val box = centered(title, Palette.ink, detail) as LinearLayout
            val btn = label(actionLabel, if (compact) 13 else 16, Palette.paper, display = true).apply {
                setPadding(dp(26), dp(10), dp(26), dp(10))
                background = shape(Palette.coral, dp(24).toFloat())
                isFocusable = true
                isClickable = true
                noDefaultFocusRing()
                setOnClickListener { action() }
                setOnFocusChangeListener { v, has ->
                    v.background = shape(if (has) Palette.ink else Palette.coral, dp(24).toFloat())
                }
            }
            box.addView(btn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(18)
            })
            box.tag = btn
            return box
        }

        val a = build()
        val b = build()
        watchList.addView(a)
        allHost.addView(b)
        ((a.tag ?: b.tag) as? View)?.post { ((a.tag ?: b.tag) as? View)?.requestFocus() }
    }

    internal fun showEmpty(title: String, detail: String) {
        watchList.removeAllViews()
        watchList.addView(centered(title, Palette.ink, detail))
        allHost.removeAllViews()
        allHost.addView(centered(title, Palette.ink, detail))
    }

    internal fun centered(title: String, color: Int, detail: String): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(60), 0, dp(40))
        }
        box.addView(label(title, if (compact) 17 else 24, color, display = true))
        if (detail.isNotBlank()) {
            box.addView(
                label(detail, if (compact) 12 else 15, Palette.ink3).apply {
                    setPadding(0, dp(10), 0, 0)
                }
            )
        }
        return box
    }

    // ---------------- 交互 ----------------

    internal fun playList(list: List<Video>, index: Int) {
        val intent = Intent(this, PlayerActivity::class.java)
        intent.putStringArrayListExtra("urls", ArrayList(list.map { it.url }))
        intent.putStringArrayListExtra("titles", ArrayList(list.map { it.title }))
        intent.putStringArrayListExtra("series", ArrayList(list.map { seriesOf[it.url] ?: "" }))
        intent.putStringArrayListExtra("subs", ArrayList(list.map { it.sub ?: "" }))
        intent.putExtra("index", index)
        startActivity(intent)
    }

    internal fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

}
