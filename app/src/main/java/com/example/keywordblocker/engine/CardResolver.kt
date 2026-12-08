package com.example.keywordblocker.engine

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 从「命中的文字节点」定位「整张卡片」的真实屏幕矩形。
 *
 * 关键原则：**矩形完全来自节点真实的 getBoundsInScreen()，不做任何尺寸估算。**
 * 之前用「可点击祖先 / 兄弟相似」去猜，在淘宝这种
 *   TextView → LinearLayout → LinearLayout(clickable) → FrameLayout → RecyclerView
 * 的结构里会挑错层级。现在改成按系统语义逐级定位：
 *
 *  1. collectionItemInfo —— 框架直接告诉我们「这是列表里的第几行第几列」，
 *     带有这个属性的节点就是列表项根节点，最准。
 *  2. 列表容器的直接子项 —— 找到 isScrollable 的父节点（RecyclerView/ListView），
 *     它的那个子节点就是一张卡。
 *  3. 兄弟比对 —— 父节点下有多个尺寸相仿的兄弟时，自己就是列表项。
 *  4. 可点击祖先 —— 整卡通常可点击。
 *
 * 每一级都要通过尺寸校验：宽度 ≥ 屏宽 30%，高度在 [3.5%, 62%] 屏高之间。
 * 超过 62% 说明已经爬到列表或整页，立即停止。
 *
 * 另外还要求候选矩形**真的包含一张商品大图**（由调用方传入 accept 校验）。
 * 否则「大家都在搜」「筛选」这种文字区域也会被整块盖掉——它们尺寸够大，
 * 但里面没有商品图。
 */
object CardResolver {

    private const val MAX_CLIMB = 14
    private const val MIN_WIDTH_RATIO = 0.30f
    private const val MIN_HEIGHT_RATIO = 0.035f
    private const val MAX_HEIGHT_RATIO = 0.62f

    private class Candidate(val node: AccessibilityNodeInfo, val rect: Rect)

    /**
     * @param accept 候选矩形校验器：返回 true 才算一张真正的卡片。
     *               默认接受一切，保留旧行为给单测/调试用。
     */
    fun resolve(
        node: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        accept: (AccessibilityNodeInfo, Rect) -> Boolean = { _, _ -> true }
    ): Rect? {
        val own = Rect()
        node.getBoundsInScreen(own)
        if (own.isEmpty) return null

        val minW = screenW * MIN_WIDTH_RATIO
        val minH = screenH * MIN_HEIGHT_RATIO
        val maxH = screenH * MAX_HEIGHT_RATIO

        var item: Candidate? = null
        var listChild: Candidate? = null
        var sibling: Candidate? = null
        var clickable: Candidate? = null
        var fallback: Candidate? = null

        var current: AccessibilityNodeInfo? = node
        var depth = 0

        while (current != null && depth < MAX_CLIMB) {
            val rect = Rect()
            current.getBoundsInScreen(rect)
            if (rect.isEmpty) {
                current = current.parent
                depth++
                continue
            }

            val w = rect.width().toFloat()
            val h = rect.height().toFloat()
            val plausible = w >= minW && h >= minH && h <= maxH

            // 1) 框架语义：列表项
            if (item == null && current.collectionItemInfo != null && plausible) {
                item = Candidate(current, Rect(rect))
            }

            // 2) 列表容器的直接子项
            val parent = current.parent
            if (listChild == null && parent != null && plausible &&
                parent.isScrollable && isFeedContainer(parent, screenW, screenH)
            ) {
                listChild = Candidate(current, Rect(rect))
            }

            // 3) 兄弟比对
            if (sibling == null && parent != null && plausible &&
                parentLooksLikeList(parent, current, minW)
            ) {
                sibling = Candidate(current, Rect(rect))
            }

            // 4) 可点击祖先
            if (clickable == null && plausible && (current.isClickable || current.isLongClickable)) {
                clickable = Candidate(current, Rect(rect))
            }

            if (plausible) fallback = Candidate(current, Rect(rect))

            // 已经超过一张卡的高度，再往上就是列表/整页
            if (h > maxH) break

            current = parent
            depth++
        }

        val ordered = listOfNotNull(item, listChild, sibling, clickable, fallback)
        for (c in ordered) {
            if (accept(c.node, c.rect)) return Rect(c.rect)
        }
        return null
    }

    /** 真正的信息流容器：几乎占满屏宽，且高度足够放下至少一行卡片 */
    private fun isFeedContainer(
        container: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int
    ): Boolean {
        val r = Rect()
        container.getBoundsInScreen(r)
        if (r.width() >= screenW * 0.70f && r.height() >= screenH * 0.28f) return true
        // 有些列表不在全宽容器里，靠子节点数量兜底
        return container.childCount >= 4
    }

    private fun parentLooksLikeList(
        parent: AccessibilityNodeInfo,
        self: AccessibilityNodeInfo,
        minW: Float
    ): Boolean {
        if (parent.childCount < 2) return false
        val selfRect = Rect()
        self.getBoundsInScreen(selfRect)
        if (selfRect.height() <= 0 || selfRect.width() <= 0) return false

        var similar = 0
        for (i in 0 until parent.childCount) {
            val child = parent.getChild(i) ?: continue
            val r = Rect()
            child.getBoundsInScreen(r)
            if (r.width() < minW) continue
            if (r.height() < selfRect.height() * 0.6f) continue
            val heightRatio = r.height().toFloat() / selfRect.height()
            val widthOk = r.width() >= selfRect.width() * 0.8f
            if (widthOk && heightRatio in 0.7f..1.4f) similar++
        }
        return similar >= 2
    }
}
