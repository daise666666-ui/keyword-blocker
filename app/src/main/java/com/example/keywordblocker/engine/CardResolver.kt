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
     * 定位结果。
     *
     * @param strict true  = 内容校验通过（有价格 / 大图），是可信的商品卡
     *               false = 只靠列表结构兜底（自绘卡片 / 只露出半张），
     *                       调用方还要再确认这是不是商品卡，避免把评论、视频卡也盖掉
     */
    data class Resolution(
        val rect: Rect,
        val strict: Boolean,
        /** 做兜底的列表项节点，调用方复查用 */
        val item: AccessibilityNodeInfo?,
        val itemRect: Rect?
    )

    /**
     * @param accept 候选矩形校验器：返回 true 才算一张真正的卡片。
     *               默认接受一切，保留旧行为给单测/调试用。
     * @param trustStructural 结构可信（collectionItemInfo / 信息流容器的直接子项）时，
     *                       即使 accept 不认（自绘卡片、被屏幕裁掉一半的卡），也返回该矩形。
     *                       抖音商城的卡片全是自绘 ViewGroup，价格/图片节点不一定暴露，
     *                       只靠 accept 会把整张卡判成「不是商品卡」。
     */
    fun resolve(
        node: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        accept: (AccessibilityNodeInfo, Rect) -> Boolean = { _, _ -> true },
        trustStructural: Boolean = true
    ): Resolution? {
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

            // 已经爬到滚动容器本身：它是列表 / 筛选条，不是一张卡，停止。
            // 拼多多搜索页顶部的品牌横条（iQOO / 朵唯 / 巧克力豆…）就是横向 RecyclerView，
            // 整条加起来能撑到 62% 屏高，继续往上会把整个搜索栏当成卡片盖掉。
            if (current.isScrollable) break

            // 结构上确信是卡片：列表项 / 信息流子项可能只露出半张（被屏幕边缘裁掉），
            // 高度不满足 minH 也算，只要宽度够、没超过整页高度。
            val structural = w >= minW && h > 0 && h <= maxH

            // 1) 框架语义：列表项
            if (item == null && current.collectionItemInfo != null && structural) {
                // 列表项根节点已经是最准的答案，先试一次，省掉继续向上爬的调用
                if (accept(current, rect)) return Resolution(Rect(rect), true, current, Rect(rect))
                item = Candidate(current, Rect(rect))
            }

            // 2) 列表容器的直接子项
            val parent = current.parent
            if (listChild == null && parent != null && structural &&
                parent.isScrollable && isFeedContainer(parent, screenW, screenH)
            ) {
                if (accept(current, rect)) return Resolution(Rect(rect), true, current, Rect(rect))
                listChild = Candidate(current, Rect(rect))
            }

            // 3) 兄弟比对（最不可靠，放到最后；item/listChild 已经找到就不用再算了）
            if (sibling == null && item == null && listChild == null && parent != null &&
                plausible && parentLooksLikeList(parent, current, minW)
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
            if (accept(c.node, c.rect)) return Resolution(Rect(c.rect), true, c.node, Rect(c.rect))
        }

        // 结构可信、但内容不像商品卡（自绘卡片 / 视频卡 / 只露出半张的卡）：
        // 命中的词就在这个列表项里，这一项就是卡片，直接盖。
        // 没有这条兜底，抖音商城里「标题能命中、价格节点没暴露」的卡会整张漏掉。
        if (trustStructural) {
            (item ?: listChild)?.let { return Resolution(Rect(it.rect), false, it.node, Rect(it.rect)) }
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
        // 有些列表不在全宽容器里，靠子节点数量 + 高度兜底
        // （高度门槛用来排除「品牌 / 筛选」那种几十像素高的横向 chip 条）
        return container.childCount >= 4 && r.height() >= screenH * 0.20f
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
        // 只比对前 10 个兄弟就够判断「是不是列表」了，避免大列表里一次爬几十个节点
        val limit = minOf(parent.childCount, 10)
        for (i in 0 until limit) {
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

