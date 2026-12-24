package com.wujing.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/**
 * 统一暗夜影室视觉规范（Deep Obsidian Mist Studio）。
 * 所有页面共用这里的颜色、圆角、渐变、描边与控件工厂。
 */
object Ui {

    val BG = Color.parseColor("#0A1015")
    val SURFACE = Color.parseColor("#131C24")
    val SURFACE_ALT = Color.parseColor("#1A2631")
    val BRAND = Color.parseColor("#2DD4BF")
    val BRAND_DARK = Color.parseColor("#0D9488")
    val BRAND_SOFT = Color.parseColor("#153139")
    val TEXT = Color.parseColor("#F1F5F9")
    val MUTED = Color.parseColor("#94A3B8")
    val HINT = Color.parseColor("#64748B")
    val LINE = Color.parseColor("#223240")
    val PREVIEW_BG = Color.parseColor("#060A0E")

    fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(color: Int, radiusDp: Float, ctx: Context, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp.toInt()).toFloat()
            setColor(color)
            if (stroke != null) setStroke(dp(ctx, 1), stroke)
        }

    fun gradientRounded(
        startColor: Int,
        endColor: Int,
        radiusDp: Float,
        ctx: Context,
        stroke: Int? = null
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.LEFT_RIGHT,
        intArrayOf(startColor, endColor)
    ).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(ctx, radiusDp.toInt()).toFloat()
        if (stroke != null) setStroke(dp(ctx, 1), stroke)
    }

    private fun pressable(base: Drawable, ripple: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(ripple), base, null)

    fun styleSeekBar(sb: SeekBar) {
        sb.progressTintList = ColorStateList.valueOf(BRAND)
        sb.thumbTintList = ColorStateList.valueOf(Color.WHITE)
        sb.progressBackgroundTintList = ColorStateList.valueOf(0xFF243442.toInt())
    }

    fun pillBadge(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 11f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(0xFF5EEAD4.toInt())
        background = rounded(0x262DD4BF, 999f, ctx, 0x4D2DD4BF)
        setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
    }

    fun bottomBarContainer(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xFF0F171E.toInt())
        addView(View(ctx).apply {
            setBackgroundColor(0xFF1E2C38.toInt())
        }, LinearLayout.LayoutParams(-1, dp(ctx, 1)))
    }

    // ------------------------------------------------------------ 文本

    fun h1(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 26f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(TEXT)
        includeFontPadding = false
    }

    fun h2(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 16f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(TEXT)
    }

    fun body(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 13.5f
        setTextColor(MUTED)
        setLineSpacing(dp(ctx, 3).toFloat(), 1f)
    }

    fun caption(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 11.5f
        setTextColor(HINT)
    }

    fun label(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 12f
        setTextColor(MUTED)
    }

    fun value(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(BRAND)
    }

    /** 小节标题：左侧一道发光青绿竖条 + 亮白标题。 */
    fun section(ctx: Context, text: String): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(View(ctx).apply {
            background = rounded(BRAND, 2f, ctx)
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 3), dp(ctx, 15))
        })
        addView(TextView(ctx).apply {
            this.text = text
            textSize = 15.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(TEXT)
            setPadding(dp(ctx, 9), 0, 0, 0)
        })
    }

    // ------------------------------------------------------------ 容器

    fun card(ctx: Context, padding: Int = 16): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(SURFACE, 20f, ctx, 0xFF1F2F3D.toInt())
        setPadding(dp(ctx, padding), dp(ctx, padding), dp(ctx, padding), dp(ctx, padding))
        elevation = 0f
    }

    fun spacer(ctx: Context, h: Int): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, h)
        )
    }

    // ------------------------------------------------------------ 按钮

    fun action(
        ctx: Context,
        text: String,
        primary: Boolean = true,
        enabled: Boolean = true,
        onClick: () -> Unit
    ): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 15f
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(
            when {
                !enabled -> 0xFF475569.toInt()
                primary -> Color.WHITE
                else -> 0xFFE2E8F0.toInt()
            }
        )
        val bg = when {
            !enabled -> rounded(0xFF111920.toInt(), 14f, ctx, 0xFF1B2733.toInt())
            primary -> gradientRounded(BRAND_DARK, 0xFF14B8A6.toInt(), 14f, ctx, 0x405EEAD4)
            else -> rounded(0xFF17232E.toInt(), 14f, ctx, 0xFF2A3D4F.toInt())
        }
        background = pressable(
            bg,
            if (primary && enabled) 0x33FFFFFF else 0x1FFFFFFF
        )
        setPadding(dp(ctx, 18), dp(ctx, 14), dp(ctx, 18), dp(ctx, 14))
        isClickable = enabled
        isEnabled = enabled
        if (enabled) setOnClickListener { onClick() }
    }

    /** 紧凑的次级按钮，用于卡片内的操作组。 */
    fun mini(ctx: Context, text: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(0xFF5EEAD4.toInt())
        background = pressable(rounded(BRAND_SOFT, 10f, ctx, 0xFF234E59.toInt()), 0x262DD4BF)
        setPadding(dp(ctx, 12), dp(ctx, 9), dp(ctx, 12), dp(ctx, 9))
        isClickable = true
        setOnClickListener { onClick() }
    }

    fun chip(ctx: Context, text: String, selected: Boolean, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = 13f
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (selected) 0xFF5EEAD4.toInt() else 0xFFCBD5E1.toInt())
            background = pressable(
                rounded(
                    if (selected) 0xFF153840.toInt() else SURFACE,
                    12f, ctx,
                    if (selected) BRAND else LINE
                ),
                if (selected) 0x262DD4BF else 0x1AFFFFFF
            )
            setPadding(dp(ctx, 6), dp(ctx, 11), dp(ctx, 6), dp(ctx, 11))
            isClickable = true
            setOnClickListener { onClick() }
        }

    /** 三选一的分段控件，选中项高亮。 */
    fun segment(
        ctx: Context,
        items: List<String>,
        selectedIndex: Int,
        onSelect: (Int) -> Unit
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        background = rounded(0xFF0D141B.toInt(), 12f, ctx, 0xFF1D2C3A.toInt())
        setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
        items.forEachIndexed { i, s ->
            val on = i == selectedIndex
            val tv = TextView(ctx).apply {
                text = s
                textSize = 13f
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (on) BRAND else 0xFF8A9FB2.toInt())
                background = if (on) rounded(0xFF1C2E3C.toInt(), 9f, ctx, 0xFF2B4C59.toInt()) else null
                setPadding(0, dp(ctx, 9), 0, dp(ctx, 9))
                isClickable = true
                setOnClickListener { onSelect(i) }
            }
            addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }

    // ------------------------------------------------------------ 滑杆

    class SliderHandle(val bar: SeekBar, val valueText: TextView, val display: (Int) -> String)

    fun setSlider(row: LinearLayout, v: Int) {
        val h = row.tag as? SliderHandle ?: return
        h.bar.progress = v
        h.valueText.text = h.display(h.bar.progress)
    }

    /** 带标题与数值的滑杆行。 */
    fun sliderRow(
        ctx: Context,
        title: String,
        max: Int,
        value: Int,
        display: (Int) -> String,
        onStop: (Int) -> Unit
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val safeMax = max.coerceAtLeast(0)
        val safeVal = value.coerceIn(0, safeMax)
        val valueTv = value(ctx, display(safeVal))
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(ctx, title), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(valueTv)
        }
        addView(head)
        val sb = SeekBar(ctx).apply {
            this.max = safeMax
            progress = safeVal
            styleSeekBar(this)
            var tracking = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    valueTv.text = display(p)
                    if (fromUser && !tracking) onStop(p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { tracking = true }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    tracking = false
                    onStop(sb?.progress ?: 0)
                }
            })
        }
        addView(sb)
        tag = SliderHandle(sb, valueTv, display)
    }

    // ------------------------------------------------------------ 顶栏

    fun topBar(
        ctx: Context,
        title: String,
        onBack: (() -> Unit)?,
        rightText: String? = null,
        onRight: (() -> Unit)? = null
    ): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 16), dp(ctx, 8))
            if (onBack != null) {
                addView(TextView(ctx).apply {
                    text = "‹"
                    textSize = 22f
                    setTextColor(TEXT)
                    gravity = Gravity.CENTER
                    background = pressable(rounded(0xFF15202B.toInt(), 999f, ctx, 0xFF243645.toInt()), 0x1FFFFFFF)
                    setPadding(0, 0, 0, dp(ctx, 2))
                    isClickable = true
                    setOnClickListener { onBack() }
                }, LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36)).apply {
                    marginEnd = dp(ctx, 10)
                })
            }
            addView(TextView(ctx).apply {
                this.text = title
                textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(TEXT)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (rightText != null && onRight != null) {
                addView(TextView(ctx).apply {
                    text = rightText
                    textSize = 12.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(0xFFCBD5E1.toInt())
                    background = pressable(rounded(0xFF15202B.toInt(), 999f, ctx, 0xFF243645.toInt()), 0x1FFFFFFF)
                    setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
                    isClickable = true
                    setOnClickListener { onRight() }
                })
            }
        }

    /** 横向排列若干等宽子视图。 */
    fun row(ctx: Context, gap: Int, vararg views: View): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEachIndexed { i, v ->
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                if (i > 0) lp.marginStart = dp(ctx, gap)
                addView(v, lp)
            }
        }

    fun fmtDuration(ms: Long): String {
        val total = ms / 1000.0
        return String.format(java.util.Locale.US, "%.1f", total)
    }

    fun fmtSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(
            java.util.Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0
        )
        bytes >= 1024L -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
