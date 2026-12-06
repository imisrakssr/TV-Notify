package com.israk.tvnotify.common

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.israk.tvnotify.App
import com.israk.tvnotify.R

/** Tiny programmatic UI kit (no AppCompat / Compose: keeps the APK and RAM small on the Mi TV Stick). */
object Ui {
    const val BG = 0xFF0E1116.toInt()
    const val CARD = 0xFF1A1F27.toInt()
    const val CARD_HI = 0xFF263244.toInt()
    const val ACCENT = 0xFF4CC2FF.toInt()
    const val TEXT = 0xFFF3F5F8.toInt()
    const val SUB = 0xFF9AA4B2.toInt()
    const val GOOD = 0xFF3DDC84.toInt()
    const val WARN = 0xFFFFB547.toInt()
    const val BAD = 0xFFFF6B6B.toInt()

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
    fun dp(ctx: Context, v: Int): Int = dp(ctx, v.toFloat())

    fun round(color: Int, radius: Float, strokeColor: Int = 0, strokeWidth: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            if (strokeWidth > 0) setStroke(strokeWidth, strokeColor)
        }

    /** Card background that lights up with an accent outline when the remote focuses it. */
    fun focusBg(ctx: Context, radiusDp: Int = 14): Drawable {
        val r = dp(ctx, radiusDp).toFloat()
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), round(CARD_HI, r, ACCENT, dp(ctx, 2)))
            addState(intArrayOf(android.R.attr.state_pressed), round(CARD_HI, r))
            addState(intArrayOf(), round(CARD, r))
        }
    }

    fun text(ctx: Context, s: CharSequence, sp: Float, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            textSize = sp
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
        }

    fun dialog(ctx: Context): AlertDialog.Builder = AlertDialog.Builder(ctx, R.style.Theme_TvNotify_Dialog)

    fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT) =
        LinearLayout.LayoutParams(w, h)

    /** Small rounded label like "On" / "Connected". */
    fun pill(ctx: Context, s: String, color: Int): TextView = text(ctx, s, 13f, color, true).apply {
        val p = dp(ctx, 10)
        setPadding(p, dp(ctx, 5), p, dp(ctx, 5))
        background = round((color and 0x00FFFFFF) or 0x26000000, dp(ctx, 50).toFloat())
    }
}

/** One settings / action row: title, optional subtitle, optional value on the right. */
class Row(ctx: Context) : LinearLayout(ctx) {
    val title: TextView = Ui.text(ctx, "", 16f, Ui.TEXT, true)
    val sub: TextView = Ui.text(ctx, "", 13f, Ui.SUB).apply { visibility = View.GONE }
    val value: TextView = Ui.text(ctx, "", 14f, Ui.ACCENT, true).apply { visibility = View.GONE }

    init {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        isClickable = true
        background = Ui.focusBg(ctx)
        val p = Ui.dp(ctx, 16)
        setPadding(p, Ui.dp(ctx, 13), p, Ui.dp(ctx, 13))
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
            addView(sub, Ui.lp().apply { topMargin = Ui.dp(ctx, 4) })
        }
        addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        value.maxLines = 1
        value.ellipsize = TextUtils.TruncateAt.END
        addView(value, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = Ui.dp(ctx, 12) })
    }

    fun setSub(s: CharSequence?, color: Int = Ui.SUB) {
        sub.text = s ?: ""
        sub.setTextColor(color)
        sub.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    fun setValue(s: CharSequence?, color: Int = Ui.ACCENT) {
        value.text = s ?: ""
        value.setTextColor(color)
        value.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
    }
}

/** Vertical list of rows with section headers. */
class Form(val ctx: Context) {
    val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val gap = Ui.dp(ctx, 8)
    private val refreshers = mutableListOf<() -> Unit>()

    fun header(t: String): TextView = Ui.text(ctx, t.uppercase(), 12f, Ui.SUB, true).apply {
        letterSpacing = 0.08f
        root.addView(this, Ui.lp().apply { topMargin = Ui.dp(ctx, 18); bottomMargin = gap; leftMargin = Ui.dp(ctx, 6) })
    }

    fun note(t: CharSequence, color: Int = Ui.SUB): TextView = Ui.text(ctx, t, 13f, color).apply {
        setLineSpacing(0f, 1.2f)
        root.addView(this, Ui.lp().apply { bottomMargin = gap; leftMargin = Ui.dp(ctx, 6); rightMargin = Ui.dp(ctx, 6) })
    }

    fun add(v: View, bottom: Int = gap): View {
        root.addView(v, Ui.lp().apply { bottomMargin = bottom })
        return v
    }

    fun action(title: String, sub: String? = null, onClick: (Row) -> Unit): Row = Row(ctx).apply {
        this.title.text = title
        setSub(sub)
        setOnClickListener { onClick(this) }
        add(this)
    }

    /**
     * Value picker. On TV: OK / → next value, ← previous. On a phone: tap opens a list.
     */
    fun choice(title: String, options: List<String>, get: () -> Int, sub: String? = null, set: (Int) -> Unit): Row {
        val row = Row(ctx)
        row.title.text = title
        row.setSub(sub)
        val show = { row.setValue(options[get().coerceIn(0, options.lastIndex)]) }
        show()
        refreshers += show
        fun pick(i: Int) { set((i + options.size) % options.size); show() }
        val tv = App.isTv(ctx)
        row.setOnClickListener {
            if (tv) pick(get() + 1)
            else Ui.dialog(ctx).setTitle(title)
                .setSingleChoiceItems(options.toTypedArray(), get()) { d, which -> pick(which); d.dismiss() }
                .show()
        }
        row.setOnKeyListener { _, code, e ->
            if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { pick(get() - 1); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { pick(get() + 1); true }
                else -> false
            }
        }
        add(row)
        return row
    }

    fun toggle(title: String, sub: String? = null, get: () -> Boolean, set: (Boolean) -> Unit): Row =
        choice(title, listOf("Off", "On"), { if (get()) 1 else 0 }, sub) { set(it == 1) }

    /** Re-reads every value row (after settings changed elsewhere). */
    fun refresh() = refreshers.forEach { it() }
}
