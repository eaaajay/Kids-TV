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

internal fun MainActivity.searchBar(
        hint: String,
        initial: String,
        onChange: (String) -> Unit,
        onBox: ((EditText) -> Unit)? = null
    ): LinearLayout {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val box = EditText(this).apply {
            this.hint = hint
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = if (compact) 13f else 15f
            setTextColor(Palette.ink)
            setHintTextColor(Palette.ink3)
            background = shape(Palette.card, dp(22).toFloat(), dp(1), Palette.paper2)
            setPadding(dp(16), dp(9), dp(16), dp(9))
            isFocusable = true
            isFocusableInTouchMode = true
            // 不主动弹键盘：遥控器/手指按一下才出来，否则一进页面就被输入法糊住
            showSoftInputOnFocus = false
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnClickListener { showKeyboard(this) }
            if (initial.isNotEmpty()) {
                setText(initial)
                setSelection(initial.length)
            }
        }
        line.addView(box, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        onBox?.invoke(box)

        val clear = label("清空", if (compact) 11 else 13, Palette.ink2).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = shape(Palette.card, dp(18).toFloat(), dp(1), Palette.paper2)
            isFocusable = true
            isClickable = true
            noDefaultFocusRing()
            visibility = if (box.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            setOnClickListener {
                box.setText("")
                onChange("")
            }
            setOnFocusChangeListener { v, has ->
                v.background = shape(
                    if (has) Palette.ink else Palette.card,
                    dp(18).toFloat(), dp(1), if (has) Palette.ink else Palette.paper2
                )
                (v as TextView).setTextColor(if (has) Palette.paper else Palette.ink2)
            }
        }
        line.addView(clear, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8) })
        wrap.addView(line)

        // 历史记录
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val chipScroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(0, dp(10), 0, 0)
            addView(chips)
        }
        wrap.addView(chipScroller)

        fun refreshChips() {
            chips.removeAllViews()
            val recent = SearchHistory.load(this)
            val show = recent.isNotEmpty() && box.text.isEmpty()
            chipScroller.visibility = if (show) View.VISIBLE else View.GONE
            if (!show) return

            chips.addView(label("最近", if (compact) 11 else 13, Palette.ink3).apply {
                setPadding(0, 0, dp(10), 0)
            })

            recent.take(6).forEach { q ->
                val chip = label(q, if (compact) 11 else 13, Palette.ink2).apply {
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = shape(Palette.card, dp(16).toFloat(), dp(1), Palette.paper2)
                    isFocusable = true
                    isClickable = true
                    noDefaultFocusRing()
                    setOnClickListener {
                        box.setText(q)
                        box.setSelection(q.length)
                        onChange(q)
                    }
                    setOnFocusChangeListener { v, has ->
                        v.background = shape(
                            if (has) Palette.coral else Palette.card,
                            dp(16).toFloat(), dp(1), if (has) Palette.coral else Palette.paper2
                        )
                        (v as TextView).setTextColor(if (has) Palette.paper else Palette.ink2)
                    }
                }
                chips.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(8) })
            }
        }
        refreshChips()

        box.setOnFocusChangeListener { _, has ->
            if (has) refreshChips()
        }

        // 搜索防抖：输入法每敲一个字母都触发一次全量过滤，
        // 长列表会卡。停笔 150ms 再筛；清空（length=0）要立即恢复列表，不延迟。
        var searchJob: Runnable? = null
        box.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                clear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                chipScroller.visibility =
                    if (s.isNullOrEmpty() && SearchHistory.load(this@searchBar).isNotEmpty()) View.VISIBLE else View.GONE
                val text = s?.toString() ?: ""
                searchJob?.let { handler.removeCallbacks(it) }
                val job = Runnable { onChange(text) }
                searchJob = job
                handler.postDelayed(job, if (text.isEmpty()) 0L else 150L)
            }
        })

        // 输入法按「搜索」：记一条历史，收键盘
        box.setOnEditorActionListener { _, _, _ ->
            val q = box.text.toString().trim()
            if (q.isNotEmpty()) {
                SearchHistory.add(this, q)
                refreshChips()
            }
            hideKeyboard()
            true
        }

        wrap.setPadding(0, 0, 0, dp(12))
        return wrap
    }

internal fun MainActivity.showKeyboard(v: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
    }

internal fun MainActivity.hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(currentFocus?.windowToken, 0)
        currentFocus?.clearFocus()
    }
