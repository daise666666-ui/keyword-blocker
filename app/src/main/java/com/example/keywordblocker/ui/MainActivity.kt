package com.example.keywordblocker.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.example.keywordblocker.R
import com.example.keywordblocker.data.RuleStore
import com.example.keywordblocker.model.Rule

class MainActivity : Activity() {

    private lateinit var store: RuleStore
    private lateinit var chipFlow: FlowLayout
    private lateinit var wordsInput: EditText
    private lateinit var statusView: TextView
    private lateinit var appChecks: Map<String, CheckBox>

    /** 用 LinkedHashSet 保序：界面上标签的顺序就是用户录入的顺序 */
    private val words = LinkedHashSet<String>()

    private val apps = listOf(
        "淘宝" to "com.taobao.taobao",
        "京东" to "com.jingdong.app.mall",
        "拼多多" to "com.xunmeng.pinduoduo",
        "抖音" to "com.ss.android.ugc.aweme"
    )

    companion object {
        /** 导出时用它分隔，保证是一行，方便粘贴到单行输入框 */
        private const val WORD_SEPARATOR = "|"
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun color(resId: Int) = getColor(resId)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = RuleStore(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
        }

        content.addView(TextView(this).apply {
            text = "屏蔽词"
            textSize = 24f
            setTextColor(color(R.color.kb_title))
        })

        content.addView(TextView(this).apply {
            text = "命中词后，整张商品卡（图片 + 文字）一起盖住"
            textSize = 13f
            setTextColor(color(R.color.kb_subtle))
            setPadding(0, dp(4), 0, 0)
        })

        // ---------- 生效 App ----------
        content.addView(sectionTitle("生效 App"))
        val appRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val selected = store.targetPackages()
        appChecks = apps.associate { (label, pkg) ->
            val cb = CheckBox(this).apply {
                text = label
                textSize = 15f
                isChecked = pkg in selected
                setPadding(0, 0, dp(12), 0)
                setOnCheckedChangeListener { _, _ -> commitApps() }
            }
            appRow.addView(cb)
            pkg to cb
        }
        content.addView(appRow)

        // ---------- 屏蔽词标签 ----------
        content.addView(sectionTitle("屏蔽词"))
        content.addView(TextView(this).apply {
            text = "多个词用 | 分隔；粘贴后按回车或点「录入」添加，点 × 删除"
            textSize = 12f
            setTextColor(color(R.color.kb_hint))
            setPadding(0, 0, 0, dp(8))
        })

        chipFlow = FlowLayout(this).apply {
            hGap = dp(8)
            vGap = dp(8)
        }
        content.addView(chipFlow)

        wordsInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
            maxLines = 1
            hint = "例如：德芙、罗技、剧透"
            textSize = 16f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(color(R.color.kb_input_bg))
                setStroke(dp(1), color(R.color.kb_input_stroke))
            }
        }
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        inputRow.addView(wordsInput, LinearLayout.LayoutParams(
            0,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            1f
        ))
        inputRow.addView(Button(this).apply {
            text = "录入"
            textSize = 14f
            setOnClickListener { addWordsFromButton() }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(8) })
        content.addView(inputRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        wordsInput.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.let {
                it.keyCode == KeyEvent.KEYCODE_ENTER && it.action == KeyEvent.ACTION_DOWN
            } ?: false
            if (actionId == EditorInfo.IME_ACTION_DONE || enter) {
                addWordsFromInput()
                true
            } else {
                false
            }
        }
        wordsInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                if (text.any { it == ',' || it == '，' || it == '\n' || it == '\r' || it == ';' || it == '；' || it == '|' || it == '｜' }) {
                    addWordsFromInput()
                }
            }
        })
        wordsInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) addWordsFromInput()
        }

        // ---------- 导出 ----------
        content.addView(Button(this).apply {
            text = "导出词表（复制到剪贴板）"
            textSize = 14f
            setOnClickListener { exportWords() }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        content.addView(TextView(this).apply {
            text = "导出为一行并用 | 分隔；可直接粘贴到微信/备忘录，换机时粘回输入框按回车即可"
            textSize = 12f
            setTextColor(color(R.color.kb_hint))
            setPadding(0, dp(6), 0, 0)
        })

        // ---------- 开关 ----------
        content.addView(sectionTitle("选项"))
        content.addView(TextView(this).apply {
            text = "滚动时遮罩会先隐藏，停下后再重新识别并盖上"
            textSize = 12f
            setTextColor(color(R.color.kb_hint))
            setPadding(0, 0, 0, dp(8))
        })
        content.addView(CheckBox(this).apply {
            text = "调试日志（排查用）"
            textSize = 14f
            isChecked = store.debugEnabled
            setOnCheckedChangeListener { _, checked -> store.debugEnabled = checked }
        })

        // ---------- 操作 ----------
        content.addView(Button(this).apply {
            text = "打开无障碍设置"
            setOnClickListener {
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    .onFailure { toast("无法打开无障碍设置") }
            }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) })

        content.addView(Button(this).apply {
            text = "抓取当前页面文字（看 Logcat）"
            textSize = 14f
            setOnClickListener {
                store.requestDump()
                toast("切到目标 App，约 1 秒后查看 Logcat 里的 KB-DUMP")
            }
        })

        statusView = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(14), 0, 0)
        }
        content.addView(statusView)

        // 恢复已存的词
        store.rules().flatMap { it.words }.forEach { words.add(it) }
        rebuildChips()

        setContentView(ScrollView(this).apply {
            setBackgroundColor(color(R.color.kb_bg))
            addView(content)
        })
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    override fun onPause() {
        addWordsFromInput()
        super.onPause()
    }

    // ---------------- 导出 ----------------

    private fun exportWords() {
        addWordsFromInput()
        if (words.isEmpty()) {
            toast("还没有屏蔽词可导出")
            return
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        val text = words.joinToString(separator = WORD_SEPARATOR)
        clipboard.setPrimaryClip(ClipData.newPlainText("KeywordBlocker 屏蔽词", text))
        toast("已复制 ${words.size} 个屏蔽词（用 | 分隔）")
    }

    private fun addWordsFromButton() {
        if (wordsInput.text?.isBlank() != false) {
            toast("先输入或粘贴屏蔽词")
            wordsInput.requestFocus()
            return
        }
        val before = words.size
        addWordsFromInput()
        if (words.size == before) toast("没有新增，词可能已经在列表里了")
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(color(R.color.kb_section))
        setPadding(0, dp(20), 0, dp(8))
    }

    // ---------------- 标签 ----------------

    private fun rebuildChips() {
        chipFlow.removeAllViews()
        for (word in words) chipFlow.addView(makeChip(word))
    }

    private fun makeChip(word: String): View {
        val chip = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(color(R.color.kb_chip_bg))
                setStroke(dp(1), color(R.color.kb_chip_stroke))
            }
        }
        chip.addView(TextView(this).apply {
            text = word
            textSize = 14f
            setTextColor(color(R.color.kb_text))
            setPadding(dp(12), dp(7), dp(22), dp(6))
        })
        chip.addView(TextView(this).apply {
            text = "×"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.kb_chip_x))
            setOnClickListener { removeWord(word) }
        }, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(2)
            rightMargin = dp(2)
        })
        return chip
    }

    private fun removeWord(word: String) {
        if (words.remove(word)) {
            rebuildChips()
            commitWords()
        }
    }

    private fun addWordsFromInput() {
        val raw = wordsInput.text?.toString().orEmpty()
        if (raw.isBlank()) return
        wordsInput.setText("")
        var changed = false
        for (part in raw.split(',', '，', '\n', '\r', ';', '；', '|', '｜')) {
            val w = part.trim()
            if (w.isNotEmpty() && words.add(w)) changed = true
        }
        if (changed) {
            rebuildChips()
            commitWords()
        }
    }

    // ---------------- 保存 ----------------

    private fun commitWords() {
        store.saveRules(listOf(Rule(apps = listOf("*"), words = words.toList())))
        updateStatus()
    }

    private fun commitApps() {
        val checked = appChecks.filterValues { it.isChecked }.keys
        store.saveTargetPackages(checked)
        updateStatus()
    }

    private fun updateStatus() {
        val enabled = isServiceEnabled()
        val appCount = appChecks.count { it.value.isChecked }

        statusView.text = buildString {
            append(if (enabled) "● 无障碍服务：已开启" else "● 无障碍服务：未开启（去「设置 → 无障碍」打开）")
            appendLine()
            if (appCount == 0) {
                append("● 生效 App：一个都没勾，屏蔽不会生效")
            } else {
                append("● 生效 App：").append(appChecks.filterValues { it.isChecked }.keys.size).append(" 个")
            }
            appendLine()
            append("● 屏蔽词：").append(words.size).append(" 个（改动即时保存）")
        }
        statusView.setTextColor(
            if (enabled && appCount > 0) color(R.color.kb_ok) else color(R.color.kb_warn)
        )
    }

    private fun isServiceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.contains(packageName)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /** 自动换行的标签容器（不引第三方库，自己量） */
    private class FlowLayout(context: Context) : ViewGroup(context) {

        var hGap = 0
        var vGap = 0

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthSize = MeasureSpec.getSize(widthMeasureSpec)
            val limit = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                Int.MAX_VALUE
            } else {
                widthSize - paddingLeft - paddingRight
            }

            var lineWidth = 0
            var lineHeight = 0
            var totalHeight = 0
            var maxLineWidth = 0

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                measureChild(
                    child,
                    MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                )
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (lineWidth > 0 && lineWidth + hGap + cw > limit) {
                    totalHeight += lineHeight + vGap
                    maxLineWidth = maxOf(maxLineWidth, lineWidth)
                    lineWidth = cw
                    lineHeight = ch
                } else {
                    lineWidth = if (lineWidth == 0) cw else lineWidth + hGap + cw
                    lineHeight = maxOf(lineHeight, ch)
                }
            }
            totalHeight += lineHeight
            maxLineWidth = maxOf(maxLineWidth, lineWidth)

            setMeasuredDimension(
                resolveSize(maxLineWidth + paddingLeft + paddingRight, widthMeasureSpec),
                resolveSize(totalHeight + paddingTop + paddingBottom, heightMeasureSpec)
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val limit = width - paddingLeft - paddingRight
            var x = paddingLeft
            var y = paddingTop
            var lineHeight = 0

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                if (x > paddingLeft && x + child.measuredWidth > paddingLeft + limit) {
                    x = paddingLeft
                    y += lineHeight + vGap
                    lineHeight = 0
                }
                child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
                x += child.measuredWidth + hGap
                lineHeight = maxOf(lineHeight, child.measuredHeight)
            }
        }
    }
}
