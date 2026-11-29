package com.dsh.kidstv

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.util.TypedValue
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoSize
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import okhttp3.Credentials
import java.util.concurrent.atomic.AtomicLong

@OptIn(UnstableApi::class)
class PlayerActivity : Activity() {

    private var player: ExoPlayer? = null
    private var subsOn = true
    private val subtitleUrls = ArrayList<String>()
    private lateinit var playerView: PlayerView
    private lateinit var spinner: ProgressBar
    private lateinit var bufferTip: TextView
    private lateinit var pauseIcon: FrameLayout
    private lateinit var errorView: TextView
    private var playbackFailed = false
    private var failedItem = 0
    private var failedPosition = 0L

    /** 底部横幅：标题 + 缓存进度 + 下载速度 + 倍速，3 秒后自动收起 */
    private lateinit var banner: LinearLayout
    private lateinit var statsView: TextView
    private lateinit var bufferBar: ProgressBar
    /** 横幅里的两个按钮：0 = 播放/暂停，1 = 速度 */
    private lateinit var playBtn: TextView
    private lateinit var speedBtn: TextView
    private lateinit var subsBtn: TextView
    /** 已播放进度（叠在缓存进度上面） */
    private lateinit var playedBar: ProgressBar
    private val speedMenuRows = ArrayList<TextView>()
    private lateinit var speedMenu: LinearLayout
    /** -1 = 横幅里没有焦点（此时 OK 直接播放暂停） */
    private var focusOn = -1
    private var menuOpen = false
    private var menuSel = 1

    private var urls = ArrayList<String>()
    private var titles = ArrayList<String>()
    private var seriesNames = ArrayList<String>()
    private var startIndex = 0

    private val ui = Handler(Looper.getMainLooper())

    // ---- 倍速 ----
    private val speeds = floatArrayOf(0.75f, 0.9f, 1f, 1.25f)
    private val speedLabels = arrayOf("0.75", "0.9", "1", "1.25")
    private var speedIndex = 2   // 默认 1.0×（索引 2）

    // ---- 缓存 / 速度 ----
    private val transferred = AtomicLong(0)
    private var lastBytes = 0L

    private var resumeAfterPause = false

    private val hideBanner = Runnable { fadeOutBanner() }
    private var lastProgressWrite = 0L

    private val ticker = object : Runnable {
        override fun run() {
            updateStats()
            // 每 15 秒记一次进度，别把电视闪存写穿
            val now = System.currentTimeMillis()
            if (now - lastProgressWrite >= 15_000L) {
                lastProgressWrite = now
                recordProgress()
            }
            ui.postDelayed(this, 1000)
        }
    }

    // ---- 画面卡死自愈 ----
    private var lastWatchPos = -1L
    private var lastWatchAt = 0L
    private var stallRecovered = false

    /**
     * 保守的卡死检测：只看「播放位置」有没有前进。
     *
     * 不要用「多少毫秒没有新帧」来判断 —— 实测这台电视（MStar）
     * 不会回调 onVideoFrameProcessingOffset，frameCount 永远是 0，
     * 那样会每 6 秒误判一次，反而自己把画面重建黑掉。
     *
     * 只在「在播但位置连续 20 秒不动」时，重新挂一次 surface；
     * 每集只救一次，避免反复抖动。
     */
    private val watchDog = object : Runnable {
        override fun run() {
            checkStall()
            ui.postDelayed(this, 2000)
        }
    }

    private fun logTick() {
        val p = player ?: return
        PlayerLog.add(
            this,
            "tick pos=${p.currentPosition} play=${p.playbackState}" +
                " playing=${p.isPlaying} v=${p.videoSize.width}x${p.videoSize.height}" +
                " surf=${if (playerView.videoSurfaceView?.isAttachedToWindow == true) "on" else "off"}"
        )
    }

    private fun checkStall() {
        logTick()
        val p = player ?: return
        if (!p.isPlaying) {
            lastWatchPos = -1L
            return
        }
        val pos = p.currentPosition
        if (pos != lastWatchPos) {
            lastWatchPos = pos
            lastWatchAt = System.currentTimeMillis()
            stallRecovered = false
            return
        }
        if (System.currentTimeMillis() - lastWatchAt < 20_000L || stallRecovered) return

        stallRecovered = true
        PlayerLog.add(this, "位置 20 秒没动 pos=$pos，重新挂一次 surface")
        val keep = p
        playerView.player = null
        playerView.post { runCatching { playerView.player = keep } }
    }

    private fun recordProgress() {
        val p = player ?: return
        val url = urls.getOrNull(p.currentMediaItemIndex) ?: return
        History.recordProgress(this, url, p.currentPosition, p.duration)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()

        urls = intent.getStringArrayListExtra("urls") ?: ArrayList()
        titles = intent.getStringArrayListExtra("titles") ?: ArrayList()
        seriesNames = intent.getStringArrayListExtra("series") ?: ArrayList()
        startIndex = intent.getIntExtra("index", 0).coerceIn(0, (urls.size - 1).coerceAtLeast(0))
        val saved = Prefs.speed(this)
        speedIndex = speeds.indices.minByOrNull { kotlin.math.abs(speeds[it] - saved) } ?: 2

        setContentView(buildUi())
        startPlayback()
        rememberCurrent()
        paintBannerButtons()
        showBanner()
        ui.post(ticker)
    }

    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        playerView = layoutInflater.inflate(R.layout.player_surface, root, false) as PlayerView
        playerView.apply {
            useController = false
            setShutterBackgroundColor(Palette.bg)
            // 换集/重新 prepare 时保留最后一帧，别立刻刷成黑屏
            runCatching { setKeepContentOnPlayerReset(true) }
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            keepScreenOn = true
        }
        root.addView(playerView, MATCH_PARENT, MATCH_PARENT)
        styleSubtitles()

        spinner = ProgressBar(this).apply {
            indeterminateTintList = ColorStateList.valueOf(0xCCFFF7ED.toInt())
            visibility = View.GONE
        }
        root.addView(spinner, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))

        bufferTip = TextView(this).apply {
            text = "缓冲中…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(0xCCFFF7ED.toInt())
            visibility = View.GONE
        }
        root.addView(
            bufferTip,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER).apply { topMargin = dp(96) }
        )

        // 暂停图标：圆底两条竖杠，不依赖字体
        val bars = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        bars.addView(View(this).apply { setBackgroundColor(0xFFFFF7ED.toInt()) }, dp(7), dp(34))
        bars.addView(
            View(this).apply { setBackgroundColor(0xFFFFF7ED.toInt()) },
            LinearLayout.LayoutParams(dp(7), dp(34)).apply { leftMargin = dp(7) }
        )
        pauseIcon = FrameLayout(this).apply {
            visibility = View.GONE
            background = shape(0x99000000.toInt(), dp(999).toFloat())
        }
        pauseIcon.addView(bars, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        root.addView(pauseIcon, FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER))

        errorView = label("", 18, 0xFFFFF7ED.toInt(), display = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(18), dp(28), dp(18))
            background = shape(0xCC000000.toInt(), dp(16).toFloat())
            visibility = View.GONE
        }
        root.addView(errorView, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        root.addView(
            buildBanner(),
            FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply {
                leftMargin = dp(28)
                rightMargin = dp(28)
                bottomMargin = dp(22)
            }
        )

        root.addView(
            buildSpeedMenu(),
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER)
        )

        // 手机/触摸屏：点一下就是播放暂停，同时把横幅叫回来
        root.isClickable = true
        root.setOnClickListener { togglePlay() }
        return root
    }

    private fun buildBanner(): View {
        banner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = shape(0xD9101316.toInt(), dp(16).toFloat(), dp(1), 0x33FFF7ED)
        }

        // 一行放完：左边时间/缓存/速度，右边三个按钮
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statsView = label("", 13, 0xCCFFF7ED.toInt()).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(statsView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        playBtn = label("⏸", 14, 0xCCFFF7ED.toInt(), display = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(4), dp(14), dp(4))
            isClickable = true
            setOnClickListener {
                if (playbackFailed) retryPlayback()
                else if (player?.playWhenReady == false) resumeFromBar()
                else pauseToControlBar()
            }
        }
        row.addView(playBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(10) })

        speedBtn = label("速度 1×", 13, 0xCCFFF7ED.toInt(), display = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(4), dp(12), dp(4))
            isClickable = true
            setOnClickListener { openSpeedMenu() }
        }
        row.addView(speedBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })

        subsBtn = label("字幕 开", 13, 0xCCFFF7ED.toInt(), display = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(4), dp(12), dp(4))
            isClickable = true
            setOnClickListener { toggleSubs(); paintBannerButtons() }
        }
        row.addView(subsBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })

        banner.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 两条细进度条叠在一起：浅色是已缓存，珊瑚色是已播放
        val track = FrameLayout(this)
        bufferBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(0x59FFF7ED)
            progressBackgroundTintList = ColorStateList.valueOf(0x22FFFFFF)
        }
        track.addView(bufferBar, FrameLayout.LayoutParams(MATCH_PARENT, dp(4), Gravity.CENTER_VERTICAL))
        playedBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(Palette.coral)
            progressBackgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        }
        track.addView(playedBar, FrameLayout.LayoutParams(MATCH_PARENT, dp(4), Gravity.CENTER_VERTICAL))
        banner.addView(
            track,
            LinearLayout.LayoutParams(MATCH_PARENT, dp(4)).apply { topMargin = dp(8) }
        )
        return banner
    }

    private fun buildSpeedMenu(): View {
        speedMenu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(16), dp(26), dp(16))
            background = shape(0xF2101316.toInt(), dp(20).toFloat(), dp(2), 0x44FFF7ED)
            visibility = View.GONE
        }
        speedMenu.addView(
            label("播放速度", 13, 0x99FFF7ED.toInt()).apply {
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(6))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )
        speeds.indices.forEach { i ->
            val row = label(speedLabels[i] + "×", 20, 0xCCFFF7ED.toInt(), display = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(36), dp(8), dp(36), dp(8))
                isClickable = true
                setOnClickListener {
                    menuSel = i
                    applyMenuSpeed()
                }
            }
            speedMenuRows += row
            speedMenu.addView(
                row,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) }
            )
        }
        return speedMenu
    }

    private fun openSpeedMenu() {
        menuOpen = true
        menuSel = speedIndex
        speedMenu.visibility = View.VISIBLE
        speedMenu.alpha = 0f
        speedMenu.animate().alpha(1f).setDuration(120).start()
        paintSpeedMenu()
        ui.removeCallbacks(hideBanner)
    }

    private fun closeSpeedMenu() {
        menuOpen = false
        speedMenu.visibility = View.GONE
        // 暂停时把焦点还回「速度」按钮，播放时收回焦点让横幅能自动收起
        focusOn = if (player?.playWhenReady == false) 1 else -1
        paintBannerButtons()
        showBanner()
    }

    private fun applyMenuSpeed() {
        speedIndex = menuSel
        applySpeed()
        closeSpeedMenu()
    }

    private fun paintSpeedMenu() {
        speedMenuRows.forEachIndexed { i, row ->
            val on = i == menuSel
            row.setTextColor(if (on) Palette.onAccent else 0xCCFFF7ED.toInt())
            row.background = shape(if (on) Palette.coral else 0x00000000, dp(12).toFloat())
        }
    }

    /** 上一集 / 下一集：电视遥控器上下键 */
    private fun prevEpisode(autoPlay: Boolean = false) {
        val p = player ?: return
        if (p.hasPreviousMediaItem()) {
            p.seekToPreviousMediaItem()
            if (autoPlay) {
                p.play()
                focusOn = -1
                paintBannerButtons()
            }
        } else {
            toast("已经是第一集")
        }
        showBanner()
    }

    private fun nextEpisode(autoPlay: Boolean = false) {
        val p = player ?: return
        if (p.hasNextMediaItem()) {
            p.seekToNextMediaItem()
            if (autoPlay) {
                p.play()
                focusOn = -1
                paintBannerButtons()
            }
        } else {
            toast("已经是最后一集")
        }
        showBanner()
    }

    private fun pauseToControlBar() {
        val p = player ?: return
        p.pause()
        focusOn = 0
        paintBannerButtons()
        showBanner()
    }

    private fun resumeFromBar() {
        player?.play()
        focusOn = -1
        paintBannerButtons()
        showBanner()
    }

    /** 控制条模式下 OK：执行当前聚焦的按钮 */
    private fun activateFocused() {
        when (focusOn) {
            1 -> openSpeedMenu()
            2 -> {
                toggleSubs()
                paintBannerButtons()
            }
            else -> resumeFromBar()
        }
    }

    /** 左右键调进度（播放中） */
    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration
        var target = (p.currentPosition + deltaMs).coerceAtLeast(0L)
        if (dur > 0 && dur != C.TIME_UNSET) target = target.coerceAtMost(dur)
        p.seekTo(target)
        updateStats()
        showBanner()
    }

    private fun fmtTime(ms: Long): String {
        if (ms <= 0) return "00:00"
        val t = ms / 1000
        val h = t / 3600
        val m = (t % 3600) / 60
        val sec = t % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%02d:%02d", m, sec)
    }

    // ---------------- 横幅显隐 ----------------

    private fun showBanner() {
        banner.animate().cancel()
        banner.visibility = View.VISIBLE
        banner.animate().alpha(1f).setDuration(150).start()
        ui.removeCallbacks(hideBanner)
        // 暂停时别自动消失，否则屏幕上什么信息都没有
        if (player?.playWhenReady != false && focusOn == -1 && !menuOpen) ui.postDelayed(hideBanner, 3000)
    }

    private fun fadeOutBanner() {
        if (player?.playWhenReady == false || focusOn != -1 || menuOpen) return
        banner.animate().alpha(0f).setDuration(280)
            .withEndAction { if (banner.alpha < 0.05f) banner.visibility = View.GONE }
            .start()
    }

    private fun startPlayback() {
        if (urls.isEmpty()) {
            toast("没有可播放的视频")
            finish()
            return
        }
        val cfg = Prefs.load(this)
        val headers = HashMap<String, String>()
        if (cfg.user.isNotBlank()) {
            headers["Authorization"] = Credentials.basic(cfg.user, cfg.pass, Charsets.UTF_8)
        }
        val dataSource = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000)
            .setReadTimeoutMs(30000)
            .setTransferListener(object : TransferListener {
                override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
                override fun onBytesTransferred(
                    source: DataSource,
                    dataSpec: DataSpec,
                    isNetwork: Boolean,
                    byteCount: Int
                ) {
                    if (isNetwork) transferred.addAndGet(byteCount.toLong())
                }
            })

        // DefaultDataSource 让 file:// 演示片和 http(s):// NAS 视频走同一套播放器
        val base = DefaultDataSource.Factory(this, dataSource)
        // 中继偶尔抖：起播 1s、缓冲 10–25s、播中续 2s，默认的太容易卡
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 10_000,
                /* maxBufferMs = */ 25_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(base))
            .setLoadControl(loadControl)
            .build()

        // 电视切刷新率（24p/50p/60p）时 HDMI 会重新同步，表现就是黑屏一两秒。
        // 关掉它，宁可轻微 judder，也不要突然黑一下。
        runCatching {
            exo.setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        }

        exo.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true
        )
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) clearPlaybackError()
                val buffering = state == Player.STATE_BUFFERING
                spinner.visibility = if (buffering) View.VISIBLE else View.GONE
                bufferTip.visibility = if (buffering) View.VISIBLE else View.GONE
                PlayerLog.add(this@PlayerActivity, "state=" + when (state) {
                    Player.STATE_IDLE -> "IDLE"
                    Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"
                    Player.STATE_ENDED -> "ENDED"
                    else -> state.toString()
                })
                if (state == Player.STATE_ENDED) {
                    if (exo.hasNextMediaItem()) {
                        // 这一集放完了：位置归零，下次从头放
                        urls.getOrNull(exo.currentMediaItemIndex)?.let { History.recordFinished(this@PlayerActivity, it) }
                        exo.seekToNextMediaItem()
                        exo.play()
                        showBanner()
                    } else {
                        finish()
                    }
                }
                updateStats()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                clearPlaybackError()
                rememberCurrent()
                showBanner()
                updateStats()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                updatePauseIcon()
                showBanner()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updatePauseIcon()
            }

            override fun onPlayerError(error: PlaybackException) {
                spinner.visibility = View.GONE
                bufferTip.visibility = View.GONE
                PlayerLog.add(this@PlayerActivity, "播放错误 ${error.errorCodeName}: ${error.message?.take(120)}")
                failedItem = exo.currentMediaItemIndex
                failedPosition = exo.currentPosition
                playbackFailed = true
                errorView.text = "播放失败：${error.errorCodeName}\n按 OK 重试"
                errorView.visibility = View.VISIBLE
                // 焦点停在「重试」上，按一次 OK 就能重新拉流
                focusOn = 0
                paintBannerButtons()
                showBanner()
            }

            override fun onRenderedFirstFrame() {
                PlayerLog.add(this@PlayerActivity, "首帧已渲染")
            }

            override fun onSurfaceSizeChanged(width: Int, height: Int) {
                PlayerLog.add(this@PlayerActivity, "surface ${width}x$height")
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                PlayerLog.add(
                    this@PlayerActivity,
                    "画面 ${videoSize.width}x${videoSize.height} " +
                        "par=${"%.2f".format(videoSize.pixelWidthHeightRatio)}"
                )
            }

            override fun onIsLoadingChanged(isLoading: Boolean) {
                PlayerLog.add(this@PlayerActivity, "loading=$isLoading")
            }
        })

        val subs = intent.getStringArrayListExtra("subs")
        subtitleUrls.clear()
        urls.forEachIndexed { i, _ -> subtitleUrls.add(subs?.getOrNull(i) ?: "") }

        val items = urls.mapIndexed { i, u ->
            val cfg = subtitleFor(subtitleUrls[i])
            if (cfg == null) {
                MediaItem.fromUri(u)
            } else {
                MediaItem.Builder()
                    .setUri(u)
                    .setSubtitleConfigurations(listOf(cfg))
                    .build()
            }
        }
        // 有观看记录就从上次的位置接着放（片头 <30s 就从头放）
        val resumeMs = History.positionFor(this, urls.getOrNull(startIndex).orEmpty())
            ?.positionMs?.let { if (it < 30_000L) 0L else it } ?: 0L
        PlayerLog.add(this, "开始播放 ${urls.getOrNull(startIndex)?.substringAfterLast('/')} resume=${resumeMs}ms")
        exo.setMediaItems(items, startIndex, resumeMs)
        exo.playbackParameters = PlaybackParameters(speeds[speedIndex], 1f)
        // 有字幕就默认选上英文轨；没字幕时这段没有副作用
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage("en")
            .setSelectUndeterminedTextLanguage(true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subsOn)
            .build()
        exo.prepare()
        exo.playWhenReady = true
        ui.removeCallbacks(watchDog)
        ui.postDelayed(watchDog, 2000)
        player = exo
        playerView.player = exo
    }

    // ---------------- 播放 / 暂停 ----------------

    /** 记一条观看历史（同一集反复看不重复记） */
    private fun rememberCurrent() {
        val p = player ?: return
        val i = p.currentMediaItemIndex
        val url = urls.getOrNull(i) ?: return
        History.record(this, url, titles.getOrNull(i) ?: "", seriesNames.getOrNull(i) ?: "")
    }

    private fun retryPlayback() {
        val p = player ?: return
        playbackFailed = false
        errorView.visibility = View.GONE
        focusOn = -1
        p.seekTo(failedItem, failedPosition)
        p.prepare()
        p.playWhenReady = true
        paintBannerButtons()
        showBanner()
    }

    private fun clearPlaybackError() {
        if (!playbackFailed && errorView.visibility != View.VISIBLE) return
        playbackFailed = false
        errorView.visibility = View.GONE
        paintBannerButtons()
    }

    private fun togglePlay() {
        if (playbackFailed) {
            retryPlayback()
            return
        }
        val p = player ?: return
        if (p.playWhenReady) p.pause() else p.play()
        updatePauseIcon()
        showBanner()
    }

    private fun updatePauseIcon() {
        val paused = player?.playWhenReady == false
        pauseIcon.visibility = if (paused) View.VISIBLE else View.GONE
        paintBannerButtons()
        if (paused) ui.removeCallbacks(hideBanner)
    }

    // ---------------- 倍速 ----------------

    private fun applySpeed() {
        player?.playbackParameters = PlaybackParameters(speeds[speedIndex], 1f)
        Prefs.setSpeed(this, speeds[speedIndex])
        paintBannerButtons()
        updateStats()
        showBanner()
    }

    private fun paintBannerButtons() {
        val paused = player?.playWhenReady == false
        playBtn.text = when {
            playbackFailed -> "重试"
            paused -> "▶ 继续"
            else -> "⏸"
        }
        speedBtn.text = "速度 ${speedLabels[speedIndex]}×"
        subsBtn.text = if (subsOn) "字幕 开" else "字幕 关"
        listOf(playBtn, speedBtn, subsBtn).forEachIndexed { i, b ->
            val on = focusOn == i
            b.setTextColor(if (on) Palette.onAccent else 0xCCFFF7ED.toInt())
            b.background = shape(if (on) Palette.coral else 0x22FFFFFF, dp(999).toFloat())
        }
    }

    // ---------------- 缓存 / 速度 ----------------

    private fun updateStats() {
        val p = player ?: return
        val bytes = transferred.get()
        val perSec = (bytes - lastBytes).coerceAtLeast(0L)
        lastBytes = bytes
        val rate = human(perSec) + "/s"

        val dur = p.duration
        val buf = p.bufferedPosition
        val pos = p.currentPosition
        if (dur > 0 && dur != C.TIME_UNSET) {
            val bufPct = (buf.coerceAtMost(dur) * 100 / dur).toInt().coerceIn(0, 100)
            val posPct = (pos.coerceAtMost(dur) * 100 / dur).toInt().coerceIn(0, 100)
            bufferBar.progress = bufPct
            playedBar.progress = posPct
            statsView.text = "${fmtTime(pos)} / ${fmtTime(dur)} · 缓存 $bufPct% · $rate"
        } else {
            // 时长还没拿到（刚起播）就报已缓存多少
            bufferBar.progress = 0
            playedBar.progress = 0
            statsView.text = "已缓存 ${human(bytes)} · $rate"
        }
    }

    private fun human(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** 同名外挂字幕 → ExoPlayer 的 SubtitleConfiguration */
    private fun subtitleFor(url: String?): MediaItem.SubtitleConfiguration? {
        if (url.isNullOrBlank()) return null
        val mime = when {
            url.endsWith(".srt", true) -> MimeTypes.APPLICATION_SUBRIP
            url.endsWith(".vtt", true) -> MimeTypes.TEXT_VTT
            url.endsWith(".ass", true) || url.endsWith(".ssa", true) -> MimeTypes.TEXT_SSA
            else -> return null
        }
        return runCatching {
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(url))
                .setMimeType(mime)
                .setLanguage("en")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
        }.getOrNull()
    }

    private fun styleSubtitles() {
        playerView.subtitleView?.apply {
            setStyle(
                CaptionStyleCompat(
                    Color.WHITE,
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                    Color.BLACK,
                    null
                )
            )
            setFractionalTextSize(0.055f)
            setBottomPaddingFraction(0.08f)
            setApplyEmbeddedStyles(true)
        }
    }

    private fun toggleSubs() {
        subsOn = !subsOn
        player?.let { exo ->
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !subsOn)
                .build()
        }
        toast(if (subsOn) "字幕：开" else "字幕：关")
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)

        // 1) 速度弹窗打开时，方向键和 OK 都归它
        if (menuOpen) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    menuSel = (menuSel - 1 + speeds.size) % speeds.size
                    paintSpeedMenu()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    menuSel = (menuSel + 1) % speeds.size
                    paintSpeedMenu()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    applyMenuSpeed()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    closeSpeedMenu()
                    return true
                }
            }
            return true
        }

        if (event.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)

        val playing = player?.playWhenReady != false
        when (event.keyCode) {
            // ---------- 上下：换集（两种模式都可以） ----------
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (event.repeatCount == 0) prevEpisode(autoPlay = !playing)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.repeatCount == 0) nextEpisode(autoPlay = !playing)
                return true
            }
            // ---------- 左右：播放时调进度，暂停时移焦点 ----------
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (playing) seekBy(-SEEK_STEP_MS) else if (event.repeatCount == 0) moveFocus(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (playing) seekBy(SEEK_STEP_MS) else if (event.repeatCount == 0) moveFocus(1)
                return true
            }
            // ---------- OK：播放时暂停，暂停时执行当前按钮 ----------
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (event.repeatCount == 0) {
                    if (playbackFailed) retryPlayback()
                    else if (playing) pauseToControlBar()
                    else activateFocused()
                }
                return true
            }
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_CAPTIONS -> {
                if (event.repeatCount == 0) {
                    toggleSubs()
                    paintBannerButtons()
                    showBanner()
                }
                return true
            }
        }
        if (event.repeatCount == 0) showBanner()
        return super.dispatchKeyEvent(event)
    }

    private companion object {
        /** 左右键每次快进/快退多少 */
        const val SEEK_STEP_MS = 10_000L
    }

    /** 左右键在横幅的两个按钮之间移动焦点；一有焦点就暂停自动收起 */
    private fun moveFocus(delta: Int) {
        if (banner.visibility != View.VISIBLE) {
            banner.alpha = 1f
            banner.visibility = View.VISIBLE
        }
        focusOn = if (focusOn == -1) {
            if (delta > 0) 1 else 0
        } else {
            (focusOn + delta).coerceIn(0, 2)
        }
        paintBannerButtons()
        showBanner()
    }

    /** 记录系统级的亮屏/息屏/屏保事件：用来区分「电视自己待机」和「App 画面丢了」 */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val what = when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> "系统 SCREEN_OFF"
                Intent.ACTION_SCREEN_ON -> "系统 SCREEN_ON"
                Intent.ACTION_DREAMING_STARTED -> "屏保开始"
                Intent.ACTION_DREAMING_STOPPED -> "屏保结束"
                else -> intent.action ?: "?"
            }
            PlayerLog.add(this@PlayerActivity, "$what interactive=${pm.isInteractive}")
        }
    }

    private fun registerScreen() {
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_DREAMING_STARTED)
            addAction(Intent.ACTION_DREAMING_STOPPED)
        }
        runCatching { registerReceiver(screenReceiver, f) }
    }

    override fun onStart() {
        super.onStart()
        registerScreen()
    }

    override fun onStop() {
        super.onStop()
        runCatching { unregisterReceiver(screenReceiver) }
        PlayerLog.add(this, "onStop")
    }

    override fun onPause() {
        super.onPause()
        // 前后台切换后这些定时任务必须停掉，否则后台还在跑（也会一直写日志）
        ui.removeCallbacks(watchDog)
        ui.removeCallbacks(ticker)
        PlayerLog.add(this, "onPause")
        recordProgress()
        History.flush(this)
        ui.removeCallbacks(watchDog)
        resumeAfterPause = player?.playWhenReady == true
        player?.pause()
        showBanner()
    }

    override fun onResume() {
        super.onResume()
        PlayerLog.add(this, "onResume")
        // 之前只在 setupPlayer 里 post 一次，切后台再回来卡死自愈就失效了
        if (player != null) {
            ui.removeCallbacks(watchDog)
            ui.postDelayed(watchDog, 2000)
            ui.removeCallbacks(ticker)
            ui.post(ticker)
        }
        if (resumeAfterPause) player?.play()
        resumeAfterPause = false
        showBanner()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        playerView.player = null
        player?.release()
        player = null
        super.onDestroy()
    }
}
