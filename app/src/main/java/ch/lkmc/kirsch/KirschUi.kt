package ch.lkmc.kirsch

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal enum class Type(val sp: Float, val weight: Int, val color: Int = R.color.ink) {
    TITLE(26f, 700),
    SECTION(19f, 650),
    LABEL(16f, 550),
    BODY(16f, 400),
    NOTE(14f, 400, R.color.muted),
    ACTION(15f, 600),
}

internal fun Context.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

internal fun Context.rounded(color: Int, radius: Int = 20) = GradientDrawable().also {
    it.cornerRadius = dp(radius).toFloat()
    it.setColor(getColor(color))
}

internal fun Context.pressable(color: Int, radius: Int = 20, ripple: Int = R.color.ink): Drawable =
    RippleDrawable(
        ColorStateList.valueOf(getColor(ripple)).withAlpha(42),
        rounded(color, radius),
        rounded(R.color.ink, radius),
    )

internal fun Context.symbol(icon: Int, color: Int = R.color.ink, size: Int = 24) =
    requireNotNull(getDrawable(icon)).mutate().apply {
        setTint(getColor(color))
        setBounds(0, 0, dp(size), dp(size))
    }

internal fun TextView.style(type: Type, color: Int = type.color) {
    textSize = type.sp
    typeface = Typeface.create(Typeface.DEFAULT, type.weight, false)
    setTextColor(context.getColor(color))
    includeFontPadding = false
    letterSpacing = if (type == Type.TITLE) -0.025f else 0f
    if (type == Type.NOTE || type == Type.BODY) setLineSpacing(context.dp(2).toFloat(), 1f)
    isAccessibilityHeading = type == Type.TITLE || type == Type.SECTION
}

internal fun Context.label(type: Type, value: CharSequence = "", color: Int = type.color) = TextView(this).apply {
    style(type, color)
    text = value
}

internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

internal fun Context.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

internal fun LinearLayout.append(view: View, top: Int = 0, bottom: Int = 0) {
    addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = context.dp(top)
        bottomMargin = context.dp(bottom)
    })
}

internal fun LinearLayout.fill(view: View) {
    val vertical = orientation == LinearLayout.VERTICAL
    val size = if (vertical) LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
    else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    addView(view, size)
}

internal fun View.show(visible: Boolean) {
    visibility = if (visible) View.VISIBLE else View.GONE
}

/** Limit line length on unfolded phones and tablets, including after a window resize. */
internal fun Context.readingWidth(content: View, limit: Int = 640) = object : FrameLayout(this) {
    init {
        addView(content, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val gutter = ((MeasureSpec.getSize(widthMeasureSpec) - dp(limit)) / 2).coerceAtLeast(0)
        setPadding(gutter, 0, gutter, 0)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal fun Context.topBar(
    title: Int,
    heading: TextView = label(Type.TITLE, getString(title)),
    back: () -> Unit,
): LinearLayout = row().apply {
    setPadding(dp(12), dp(8), dp(20), dp(8))
    addView(ImageButton(context).apply {
        setImageDrawable(symbol(R.drawable.ic_back))
        background = pressable(android.R.color.transparent, 24)
        contentDescription = getString(R.string.back)
        setOnClickListener { back() }
    }, dp(48), dp(48))
    fill(heading.apply { setPaddingRelative(dp(8), 0, 0, 0) })
}

internal fun Activity.page(title: Int, content: LinearLayout) {
    val root = column()
    root.append(readingWidth(topBar(title) { finish() }))
    root.fill(ScrollView(this).apply {
        addView(readingWidth(content))
    })
    SystemBars.pad(root, left = true, top = true, right = true, bottom = true, includeIme = true)
    setContentView(root)
}

internal fun Context.action(title: Int, primary: Boolean = false) = Button(this).apply {
    isAllCaps = false
    style(Type.ACTION)
    setText(title)
    minWidth = 0
    minimumWidth = 0
    minHeight = dp(52)
    setPadding(dp(16), dp(12), dp(16), dp(12))
    stateListAnimator = null
    elevation = 0f
    val enabled = intArrayOf(android.R.attr.state_enabled)
    fun colors(on: Int, off: Int) = ColorStateList(
        arrayOf(enabled, intArrayOf()), intArrayOf(getColor(on), getColor(off)),
    )
    setTextColor(colors(if (primary) R.color.on_gold else R.color.ink, R.color.muted))
    val shape = rounded(R.color.soft, 48)
    shape.color = colors(if (primary) R.color.gold else R.color.soft, R.color.soft)
    background = RippleDrawable(ColorStateList.valueOf(0x26000000), shape, null)
}

internal fun Context.field() = EditText(this).apply {
    id = View.generateViewId()
    style(Type.BODY)
    setHintTextColor(getColor(R.color.muted))
    isSingleLine = true
    minHeight = dp(52)
    setPadding(dp(16), dp(12), dp(16), dp(12))
    background = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(R.color.surface, 14).also {
            it.setStroke(dp(2), getColor(R.color.accent))
        })
        addState(intArrayOf(), rounded(R.color.surface, 14).also {
            it.setStroke(dp(1), getColor(R.color.muted))
        })
    }
}

internal fun LinearLayout.addField(title: Int, input: EditText) {
    append(context.label(Type.LABEL, context.getString(title)).apply { labelFor = input.id }, 16, 8)
    append(input)
}

internal fun Context.option(
    title: CharSequence,
    detail: CharSequence,
    icon: Int? = null,
    endIcon: Int? = R.drawable.ic_next,
    onClick: (() -> Unit)? = null,
): LinearLayout = row().apply {
    minimumHeight = dp(56)
    setPadding(dp(16), dp(14), dp(16), dp(14))
    if (icon != null) {
        addView(ImageView(context).apply { setImageDrawable(symbol(icon, R.color.accent)) }, dp(24), dp(24))
    }
    fill(column().apply {
        setPaddingRelative(if (icon == null) 0 else dp(16), 0, dp(8), 0)
        append(label(Type.LABEL, title))
        if (detail.isNotEmpty()) append(label(Type.NOTE, detail), 4)
    })
    if (endIcon != null) {
        addView(ImageView(context).apply { setImageDrawable(symbol(endIcon, R.color.muted)) }, dp(20), dp(20))
    }
    if (onClick != null) {
        background = pressable(R.color.surface)
        isFocusable = true
        setOnClickListener { onClick() }
    }
}
