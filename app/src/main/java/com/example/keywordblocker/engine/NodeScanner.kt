package com.example.keywordblocker.engine

import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 遍历当前窗口的节点树：
 *  - 文字命中规则
 *  - 交给 CardResolver 找到整张卡片的真实 bounds
 *
 * 性能注意：每次 getBoundsInScreen / text / isVisibleToUser 都是跨进程调用，
 * 所以尽量少调、并且整棵离屏子树直接剪掉。
 */
object NodeScanner {

    private const val TAG = "KB-PERF"
    private const val MAX_HITS = 40

    /** 一张卡内的节点数上限，做整卡聚合匹配时用。
     *  淘宝的「视频卡」结构是 卡片根 → 视频 → 标题 → 商品小卡 → 价格，
     *  命中词往往在很深的子节点里，40 个节点远远不够。 */
    private const val MAX_CARD_NODES = 180

    /** 整卡聚合匹配要求卡片至少占屏高 10%，避免把搜索框/标题栏也当成卡 */
    private const val CARD_MIN_HEIGHT_RATIO = 0.10f
    private const val CARD_MAX_HEIGHT_RATIO = 0.62f
    private const val CARD_MIN_WIDTH_RATIO = 0.30f

    data class Hit(val word: String, val bounds: Rect)

    fun scan(
        root: AccessibilityNodeInfo?,
        pkg: String,
        engine: RuleEngine,
        screenW: Int,
        screenH: Int,
        maxNodes: Int = 5000,
        shouldStop: () -> Boolean = { false }
    ): List<Hit> {
        if (root == null) return emptyList()
        val t0 = SystemClock.uptimeMillis()

        val hits = ArrayList<Hit>(16)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)

        val r = Rect()
        var visited = 0
        var matched = 0
        var noCard = 0

        while (stack.isNotEmpty() && visited < maxNodes) {
            // 用户开始拖动时让扫描尽快退出，避免几千次跨进程调用拖慢目标 App
            if (shouldStop()) break
            val node = stack.removeLast()
            visited++

            node.getBoundsInScreen(r)
            val w = r.width()
            val h = r.height()

            // ColorOS 会把滚出屏幕的子节点裁成「上下颠倒」的矩形（top > bottom）。
            // 这种节点本身不可见，但它的子节点可能仍然可见，所以只跳过自己、继续下钻。
            if (w <= 0 || h <= 0) {
                pushChildren(node, stack)
                continue
            }
            // 完全在屏幕外（纵向）→ 整棵子树跳过
            if (r.top >= screenH || r.bottom <= 0) continue

            // 1) 节点自己的文字命中 → 定位整卡
            val word = matchOwnText(node, engine, pkg)
            if (word != null) {
                matched++
                val card = CardResolver.resolve(node, screenW, screenH) { cardNode, rect ->
                    isProductCard(cardNode, rect)
                }
                if (card != null && !card.isEmpty) {
                    if (!node.isVisibleToUser) Log.d(TAG, "hit-but-invisible: \"$word\" $r")
                    hits.add(Hit(word, card))
                    if (hits.size >= MAX_HITS) break
                } else {
                    noCard++
                    Log.d(TAG, "matched-no-card: \"$word\" bounds=$r vis=${node.isVisibleToUser}")
                }
            } else if (
                isCardCandidate(node, r, screenW, screenH) && isProductCard(node, r)
            ) {
                // 2) 整卡聚合匹配：卡片内任何文字命中都算。
                //    拼多多的标题只暴露前几个字（被截断），
                //    但店铺名/优惠标签可能是独立节点，聚合后仍能命中。
                val cardWord = matchCardSubtree(node, engine, pkg)
                if (cardWord != null) {
                    hits.add(Hit(cardWord, Rect(r)))
                    if (hits.size >= MAX_HITS) break
                }
            }

            pushChildren(node, stack)
        }

        Log.d(TAG, "scan pkg=$pkg nodes=$visited matched=$matched noCard=$noCard hits=${hits.size} ${SystemClock.uptimeMillis() - t0}ms")
        return hits
    }

    private fun matchOwnText(node: AccessibilityNodeInfo, engine: RuleEngine, pkg: String): String? {
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() && engine.match(text, pkg) != null) {
            return extractWord(text, engine, pkg)
        }
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty() && engine.match(desc, pkg) != null) {
            return extractWord(desc, engine, pkg)
        }
        return null
    }

    /** 卡片尺寸校验：太小是按钮/搜索框，太大是列表/整页 */
    private fun isCardCandidate(
        node: AccessibilityNodeInfo,
        r: Rect,
        screenW: Int,
        screenH: Int
    ): Boolean {
        val w = r.width()
        val h = r.height()
        if (w < screenW * CARD_MIN_WIDTH_RATIO) return false
        if (h < screenH * CARD_MIN_HEIGHT_RATIO) return false
        if (h > screenH * CARD_MAX_HEIGHT_RATIO) return false
        if (node.isScrollable) return false
        return node.collectionItemInfo != null || node.isClickable
    }

    /**
     * 价格 / 成交信号：`¥199`、`￥199`、`199元`、`3099.00元` 都算。
     *
     * 淘宝新版搜索页每张卡是一个自绘 View，整段文字都在 contentDescription 里，
     * 价格写成「3099.00元」而不是「¥3099」；只认货币符号会把整页淘宝卡全判成非商品卡。
     *
     * 视频卡的 contentDescription 常见写法是「德芙巧克力礼盒 109.00 已售1万+件」——
     * 既没有货币符号也没有「元」，所以再补两条：
     *  - 两位小数的独立数字（电商价格几乎都是 x.xx 格式）
     *  - 「已售 / 月销 / 累计售 + 数字」这种成交文案
     */
    private val PRICE_RE = Regex(
        """[¥￥]|\d+(?:[.,]\d+)?\s*元|\d+\.\d{2}(?!\d)|(?:已售|月销|累计售|销量)\s*\d"""
    )

    /**
     * 这是一张「商品卡」吗？
     *
     * 两道判据，满足其一即可：
     *  1. 有价格文字（¥ / ￥ / 「数字+元」）—— 电商商品卡的共性，最可靠。
     *     京东、淘宝的主图都是自绘 View，不是 ImageView，只看图片会全军覆没。
     *  2. 有一张占卡片面积 ≥10% 的图片 —— 兜底一些不显示价格的卡。
     *
     * 而「大家都在搜」「筛选」「品牌」这类区域既没有价格、也没有商品图，会被排除。
     */
    private fun isProductCard(card: AccessibilityNodeInfo, cardRect: Rect): Boolean {
        if (hasPrice(card)) return true
        return hasProductImage(card, cardRect)
    }

    private fun hasPrice(card: AccessibilityNodeInfo): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(card)
        var visited = 0

        while (stack.isNotEmpty() && visited < 200) {
            val node = stack.removeLast()
            visited++

            val text = node.text?.toString().orEmpty()
            if (PRICE_RE.containsMatchIn(text)) return true
            val desc = node.contentDescription?.toString().orEmpty()
            if (PRICE_RE.containsMatchIn(desc)) return true

            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return false
    }

    /**
     * 真商品卡里通常有一张占大面积的主图。
     * 「大家都在搜」「筛选」这类文字区域尺寸也够大，但没有商品图。
     */
    private fun hasProductImage(card: AccessibilityNodeInfo, cardRect: Rect): Boolean {
        val cardW = cardRect.width()
        val cardH = cardRect.height()
        if (cardW <= 0 || cardH <= 0) return false
        val cardArea = cardW.toLong() * cardH

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(card)
        val r = Rect()
        var visited = 0

        while (stack.isNotEmpty() && visited < 140) {
            val node = stack.removeLast()
            visited++

            val cls = node.className?.toString().orEmpty()
            // 视频卡：主图区域可能是 SurfaceView / TextureView / VideoView，
            // 不认这些类名的话，带视频的商品卡会因为没有 ImageView 被判成非商品卡。
            val isImage = cls.endsWith("ImageView") || cls.endsWith("Image")
            val isVideo = cls.contains("Video", ignoreCase = true) ||
                cls.endsWith("SurfaceView") ||
                cls.endsWith("TextureView")
            if (isImage || isVideo) {
                node.getBoundsInScreen(r)
                val w = r.width()
                val h = r.height()
                if (w >= cardW * 0.30f && h >= cardH * 0.25f &&
                    w.toLong() * h >= cardArea * 0.10
                ) {
                    return true
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return false
    }

    /** 在卡片子树里找命中的词；找到就返回该词，用于遮罩文案 */
    private fun matchCardSubtree(
        card: AccessibilityNodeInfo,
        engine: RuleEngine,
        pkg: String
    ): String? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(card)
        var visited = 0

        while (stack.isNotEmpty() && visited < MAX_CARD_NODES) {
            val node = stack.removeLast()
            visited++

            val text = node.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty() && engine.match(text, pkg) != null) {
                return extractWord(text, engine, pkg)
            }
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (desc.isNotEmpty() && engine.match(desc, pkg) != null) {
                return extractWord(desc, engine, pkg)
            }

            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
        return null
    }

    private fun pushChildren(node: AccessibilityNodeInfo, stack: ArrayDeque<AccessibilityNodeInfo>) {
        val count = node.childCount
        for (i in 0 until count) {
            node.getChild(i)?.let { stack.addLast(it) }
        }
    }

    /** 找出到底是哪个词命中的，用来在遮罩上显示原因 */
    private fun extractWord(text: String, engine: RuleEngine, pkg: String): String {
        val rule = engine.match(text, pkg) ?: return ""
        val norm = TextNorm.norm(text)
        if (rule.mode == com.example.keywordblocker.model.MatchMode.REGEX) {
            return rule.words.firstOrNull { w ->
                runCatching { Regex(w, RegexOption.IGNORE_CASE).containsMatchIn(text) }.getOrDefault(false)
            } ?: ""
        }
        return rule.words.firstOrNull { TextNorm.norm(it).let { n -> n.isNotEmpty() && norm.contains(n) } } ?: ""
    }

    /**
     * 调试用：把当前页面的完整节点树打印出来。
     * 包含每个节点的 class / id / 真实坐标 / 是否可点击 / 是否可滚动 / 列表项序号，
     * 用于按 App 的真实结构校准卡片定位。
     */
    fun dump(root: AccessibilityNodeInfo, maxNodes: Int = 5000): String {
        val sb = StringBuilder(64 * 1024)
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        val r = Rect()
        var visited = 0

        while (stack.isNotEmpty() && visited < maxNodes) {
            val (node, depth) = stack.removeLast()
            visited++

            node.getBoundsInScreen(r)
            sb.append("  ".repeat(depth.coerceAtMost(24)))
                .append(node.className?.toString()?.substringAfterLast('.') ?: "?")
            node.viewIdResourceName?.let { sb.append(" #").append(it.substringAfterLast('/')) }
            sb.append(" [")
                .append(r.left).append(',').append(r.top).append(']')
                .append('[')
                .append(r.right).append(',').append(r.bottom).append(']')
            if (node.isClickable) sb.append(" CLICK")
            if (node.isScrollable) sb.append(" SCROLL")
            node.collectionItemInfo?.let {
                sb.append(" ITEM(").append(it.rowIndex).append(',').append(it.columnIndex).append(')')
            }
            val text = node.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                sb.append(" \"").append(text.replace('\n', ' ')).append('"')
            }
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (desc.isNotEmpty()) {
                sb.append(" DESC=\"").append(desc.replace('\n', ' ')).append('"')
            }
            sb.append('\n')

            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { stack.addLast(it to depth + 1) }
            }
        }
        return sb.toString()
    }
}
