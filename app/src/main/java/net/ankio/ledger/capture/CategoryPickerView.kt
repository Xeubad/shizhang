package net.ankio.ledger.capture

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import net.ankio.ledger.data.CategoryNode
import net.ankio.ledger.data.displayLabel
import net.ankio.ledger.data.findCategory

/** 一级和二级共用一块可滚动区域，只有确认操作会把草稿交给调用方。 */
internal class CategoryPickerView(context: Context) : LinearLayout(context) {
    private val colors = ResultColors(context)
    private fun dp(value: Int) = colors.dp(value)
    private val back = colors.action("‹").apply {
        tag = "category-back"
        contentDescription = "返回一级分类"
        setOnClickListener { navigate(null) }
    }
    private val title = colors.text("", 16, true).apply {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
    }
    private val error = colors.text("", 14).apply {
        tag = "category-error"
        setTextColor(colors.error)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val message = ScrollView(context).apply {
        tag = "category-error-scroll"
        addView(error)
        visibility = GONE
    }
    private val heading = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(back, LayoutParams(dp(48), dp(48)))
        addView(title, LayoutParams(0, -2, 1f))
        addView(message, LayoutParams(0, -2, 1f))
    }
    private val grid = LinearLayout(context).apply { orientation = VERTICAL }
    private val scroll = ScrollView(context).apply {
        tag = "category-menu-scroll"
        addView(grid)
        isSmoothScrollingEnabled = false
        isVerticalFadingEdgeEnabled = false
    }
    private val confirm = colors.action("只改这笔").apply { tag = "category-confirm" }
    private val cancel = colors.action("取消").apply { tag = "category-cancel" }
    private var roots = emptyList<CategoryNode>()
    private var parentNode: CategoryNode? = null
    private var pending: CategoryNode? = null
    private var columns = 0
    private var font = 16
    private val cells = mutableMapOf<CategoryNode, View>()

    init {
        orientation = VERTICAL
        accessibilityPaneTitle = "选择分类"
        addView(heading, LayoutParams(-1, dp(48)))
        addView(scroll, LayoutParams(-1, -2))
        val actions = LinearLayout(context).apply {
            addView(cancel, LayoutParams(0, -1, 1f))
            addView(confirm, LayoutParams(0, -1, 1f))
        }
        addView(actions, LayoutParams(-1, dp(48)).apply { topMargin = dp(4) })
    }

    fun open(nodes: List<CategoryNode>, selected: String, textSp: Int,
             onConfirm: (CategoryNode) -> String?, onCancel: () -> Unit) {
        roots = nodes
        font = textSp
        title.textSize = font.toFloat()
        error.textSize = font - 2f
        pending = roots.findCategory(selected)
        navigate(roots.firstOrNull { it.key == pending?.parentKey })
        cancel.setOnClickListener { onCancel() }
        confirm.setOnClickListener {
            if (!confirm.isEnabled) return@setOnClickListener
            val node = pending ?: return@setOnClickListener
            val problem = onConfirm(node) ?: return@setOnClickListener
            title.isVisible = false
            message.isVisible = true
            message.scrollTo(0, 0)
            error.text = problem
        }
    }

    private fun navigate(group: CategoryNode?) {
        parentNode = group
        back.isVisible = group != null
        message.isVisible = false
        title.isVisible = true
        columns = 0
        requestLayout()
        updateSelection()
    }

    private fun updateSelection() {
        val group = parentNode
        val choice = pending
        title.text = group?.label ?: choice?.let { roots.displayLabel(it) } ?: "选择分类"
        confirm.isEnabled = choice != null && (group == null || choice == group || choice.parentKey == group.key)
        confirm.setTextColor(if (confirm.isEnabled) colors.primary else colors.secondary)
        cells.forEach { (node, cell) ->
            val active = node == choice || (group == null && node.key == choice?.parentKey)
            cell.isSelected = active
            cell.background = colors.ripple(if (active) colors.background(colors.selection, 12) else null)
        }
    }

    private fun option(node: CategoryNode): View {
        val only = node == parentNode
        val branch = !only && node.children.isNotEmpty()
        val label = if (only) "仅本级" else node.label
        val cell = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            tag = if (only) "category-only" else "category-option:${node.key.path}"
            contentDescription = when {
                only -> "${node.label}，仅本级"
                branch -> "${node.label}，查看二级分类"
                else -> node.label
            }
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener {
                if (branch) navigate(node) else {
                    pending = node
                    message.isVisible = false
                    title.isVisible = true
                    updateSelection()
                }
            }
        }
        cell.addView(ImageView(context).apply {
            tag = "category-icon"
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(colors.categoryPictogram(context, node.key.path, node.icon))
        }, LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(6) })
        cell.addView(colors.text(label, font).apply {
            setSingleLine()
            includeFontPadding = false
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(0, -2, 1f))
        if (branch) cell.addView(View(context).apply { background = colors.symbol("chevron") },
            LayoutParams(dp(12), dp(12)))
        cells[node] = cell
        return cell
    }

    private fun arrange(count: Int) {
        columns = count
        cells.clear()
        grid.removeAllViews()
        val nodes = parentNode?.let { listOf(it) + it.children } ?: roots
        for (items in nodes.chunked(count)) {
            val row = LinearLayout(context).apply { weightSum = count.toFloat() }
            for (node in items) row.addView(option(node), LayoutParams(0, -1, 1f))
            grid.addView(row, LayoutParams(-1, dp(48)))
        }
        updateSelection()
        scroll.doOnNextLayout {
            val selected = cells.values.firstOrNull { it.isSelected }
            scroll.scrollTo(0, (selected?.parent as? View)?.top ?: 0)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val cellWidth = dp(54) + (title.textSize * 4).toInt()
        val count = if (height < dp(240)) 1 else (width / cellWidth).coerceIn(1, 4)
        if (columns != count) arrange(count)
        val action = dp(48)
        val footer = action + dp(4)
        // 错误独立滚动，至少留出一个完整选项和底部操作区。
        val needed = if (message.isVisible) {
            val available = (width - if (back.isVisible) action else 0).coerceAtLeast(1)
            error.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            error.measuredHeight
        } else 0
        val rows = resultPickerHeight(height, needed, action, footer, grid.childCount * action)
        heading.layoutParams.height = maxOf(needed, action).coerceAtMost((height - footer - rows).coerceAtLeast(0))
        scroll.layoutParams.height = rows
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
