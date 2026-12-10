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
        /** 系统窗口（状态栏 / 通知横幅 / 导航栏）的矩形：这些区域永远不盖 */
        systemBars: List<Rect> = emptyList(),
        shouldStop: () -> Boolean = { false }
    ): List<Hit> {
        if (root == null) return emptyList()
        val t0 = SystemClock.uptimeMillis()

        val hits = ArrayList<Hit>(16)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)

        /** 本次扫描已经定位过的卡片矩形：同一张卡里的多个命中词直接复用，避免重复爬树 */
        val resolvedCards = ArrayList<Rect>()

        /** 已经做过「整卡聚合」的卡片矩形：同一张卡内部的嵌套容器不再重复 BFS */
        val analyzedCards = ArrayList<Rect>()

        val r = Rect()
        var visited = 0
        var matched = 0
        var noCard = 0
        var noListing = 0
        var inView = 0

        /** 当前页是不是商品详情页（底部有「加入购物车 / 立即购买 / 发起拼单」）。 */
        var detailPage = false

        // 只避开系统窗口：状态栏、通知横幅、底部导航栏。
        // 搜索框 / 筛选栏故意不裁：拼多多的固定栏和列表层层叠叠，裁了反而会漏掉整张卡。
        var chromeTop = -1
        var chromeBottom = -1

        fun computeContentClip() {
            var top = 0
            var bottom = screenH
            for (bar in systemBars) {
                if (bar.isEmpty) continue
                if (bar.bottom <= screenH * 0.55f) {
                    if (bar.bottom > top) top = bar.bottom
                } else if (bar.top >= screenH * 0.45f) {
                    if (bar.top < bottom) bottom = bar.top
                }
            }
            if (bottom - top < screenH * 0.25f) {
                // 保护区域算歪了就别全裁掉，退回只剩状态栏高度
                top = minOf(top, (screenH * 0.06f).toInt())
                bottom = screenH
            }
            chromeTop = top
            chromeBottom = bottom
        }

        fun clipToContent(rect: Rect): Rect {
            val out = Rect(rect)
            if (chromeTop < 0) computeContentClip()
            if (out.top < chromeTop) out.top = chromeTop
            if (out.bottom > chromeBottom) out.bottom = chromeBottom
            return out
        }

        // 性能拆解：找出「越滚越卡」到底花在哪一段
        var tBounds = 0L
        var tText = 0L
        var tResolve = 0L
        var tAgg = 0L

        while (stack.isNotEmpty() && visited < maxNodes) {
            // 用户开始拖动时让扫描尽快退出，避免几千次跨进程调用拖慢目标 App
            if (shouldStop()) break
            val node = stack.removeLast()
            visited++

            val b0 = SystemClock.uptimeMillis()
            node.getBoundsInScreen(r)
            val w = r.width()
            val h = r.height()
            tBounds += SystemClock.uptimeMillis() - b0

            // ColorOS 会把滚出屏幕的子节点裁成「上下颠倒」的矩形（top > bottom）。
            // 这种节点本身不可见，但它的子节点可能仍然可见，所以只跳过自己、继续下钻。
            if (w <= 0 || h <= 0) {
                pushChildren(node, stack)
                continue
            }
            // 完全在屏幕外（纵向）→ 整棵子树跳过
            if (r.top >= screenH || r.bottom <= 0) continue
            inView++

            // 1) 节点自己的文字命中 → 定位整卡
            val t1 = SystemClock.uptimeMillis()
            val own = readTexts(node, engine, pkg)
            if (own.detail && isBuyBar(node, screenW, screenH)) detailPage = true
            val word = own.word
            tText += SystemClock.uptimeMillis() - t1
            if (word != null) {
                matched++
                // 这张卡已经定位过（同一张卡里有多个命中词）：直接复用矩形，不再爬树
                val cached = resolvedCards.firstOrNull { it.contains(r) }
                if (cached != null) {
                    hits.add(Hit(word, Rect(cached)))
                    continue
                }
                val c0 = SystemClock.uptimeMillis()
                // 先确认这个词是在「商品列表的某一行」里：详情页 / 评论区 / 视频列表一律不算。
                // 没有这道门槛，点进商品详情、刷抖音评论也会被当成商品卡盖掉。
                val listing = productListingItem(node, screenW, screenH)
                // 性能关键：productListingItem 已经确认这个列表项是「带价格/成交信号的整卡」，
                // 所以 CardResolver 一旦爬到同一个列表项就直接认，不再对它重新做一次
                // 300 节点的 isProductCard 子树扫描。以前每张卡都要多扫 300+ 次跨进程调用。
                val card = if (listing != null) {
                    CardResolver.resolve(
                        node, screenW, screenH,
                        accept = { cardNode, rect -> cardNode == listing.node || isProductCard(cardNode, rect) }
                    )
                } else {
                    null
                }
                tResolve += SystemClock.uptimeMillis() - c0
                if (card != null && !card.rect.isEmpty && listing != null) {
                    resolvedCards.add(Rect(card.rect))
                    hits.add(Hit(word, card.rect))
                    if (hits.size >= MAX_HITS) break
                } else {
                    noCard++
                    if (listing == null) noListing++
                    Log.d(TAG, "matched-no-card: \"$word\" listing=${listing != null} bounds=$r")
                }
            } else {
                val a0 = SystemClock.uptimeMillis()
                // 候选卡片整体落在已定位的卡里 → 同一个容器，跳过
                val insideResolved = resolvedCards.any { it.contains(r) }
                // 这张卡（或它的外层容器）刚刚已经聚合过了 → 不必再来一遍
                val insideAnalyzed = analyzedCards.any { it.contains(r) }
                // 只在「真正的列表行」上做整卡聚合。先用纯结构爬树找到那一行
                // （不做价格子树扫描），再在那一行的子树上用一遍 BFS 同时判
                // 「命中词 + 价格/成交信号」。DFS 保证列表行比它的子节点先访问，
                // analyzedCards 再挡掉同一张卡里的嵌套容器，一张卡只 BFS 一次。
                val listing = if (!insideResolved && !insideAnalyzed &&
                    isCardCandidate(node, r, screenW, screenH)
                ) {
                    productListingItem(node, screenW, screenH, requireCommerce = false)
                } else {
                    null
                }
                if (listing != null) {
                    analyzedCards.add(Rect(listing.bounds))
                    // 2) 整卡聚合匹配：卡片内任何文字命中都算。
                    //    拼多多的标题只暴露前几个字（被截断），
                    //    但店铺名/优惠标签可能是独立节点，聚合后仍能命中。
                    val cardWord = matchProductCardSubtree(listing.node, engine, pkg)
                    if (cardWord != null) {
                        resolvedCards.add(Rect(listing.bounds))
                        hits.add(Hit(cardWord, Rect(listing.bounds)))
                        if (hits.size >= MAX_HITS) break
                    }
                }
                tAgg += SystemClock.uptimeMillis() - a0
            }

            pushChildren(node, stack)
        }

        // 商品详情页不遮：底部有「加入购物车 / 立即购买 / 发起拼单」的页面是详情页，
        // 不是商品浏览列表。用户点进去看商品时不该再盖。
        if (detailPage) {
            Log.d(TAG, "detail page (buy bar found): drop ${hits.size} hits")
            return emptyList()
        }

        // 扫完统一裁剪：只削掉落在系统窗口（状态栏 / 通知横幅 / 导航栏）里的部分，
        // 其余一律按卡片真实矩形画，保证整卡盖住。
        val clipped = if (hits.isEmpty()) hits else {
            computeContentClip()
            hits.mapNotNull { h ->
                val box = clipToContent(h.bounds)
                if (box.height() > 0) Hit(h.word, box) else null
            }
        }

        val t1 = SystemClock.uptimeMillis()
        Log.d(
            TAG,
            "scan pkg=$pkg nodes=$visited inView=$inView matched=$matched noCard=$noCard noListing=$noListing hits=${clipped.size} " +
                "bounds=${tBounds}ms text=${tText}ms resolve=${tResolve}ms agg=${tAgg}ms total=${t1 - t0}ms"
        )
        return clipped
    }

    /** 商品详情页的底部按钮：出现这些文案说明当前是详情页，不是商品列表 */
    private val DETAIL_RE = Regex(
        """加入购物车|立即购买|发起拼单|单独购买|去拼单|立即拼单|领券购买|立即抢购"""
    )

    /** 一次读取节点的 text / contentDescription：同时判断命中词和是否详情页按钮 */
    private class NodeText(val word: String?, val detail: Boolean)

    private fun readTexts(node: AccessibilityNodeInfo, engine: RuleEngine, pkg: String): NodeText {
        var word: String? = null
        var detail = false

        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            if (DETAIL_RE.containsMatchIn(text)) detail = true
            // match 只算一次：以前这里先 engine.match 判空、再 extractWord 里又 match 一遍，
            // 每个节点白白多做一次「归一化 + 全词表扫描」，淘宝上千节点时纯属浪费。
            if (word == null) word = matchWord(text, engine, pkg)
        }
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty()) {
            if (DETAIL_RE.containsMatchIn(desc)) detail = true
            if (word == null) word = matchWord(desc, engine, pkg)
        }
        return NodeText(word, detail)
    }

    /** 命中了就返回命中的词（可能是空串），没命中返回 null。只调用一次 engine.match。 */
    private fun matchWord(text: String, engine: RuleEngine, pkg: String): String? {
        if (text.isEmpty()) return null
        val rule = engine.match(text, pkg) ?: return null
        return wordFromRule(text, rule)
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
        val cardW = cardRect.width()
        val cardH = cardRect.height()
        if (cardW <= 0 || cardH <= 0) return false
        val cardArea = cardW.toLong() * cardH

        // 价格和商品图合成**一次** BFS：命中价格立刻返回，省掉第二遍遍历。
        // 预算给到 300 个节点：抖音商城的卡片里塞了大量角标/优惠节点，
        // 只走 120 个就到不了价格那一层，整张卡会被误判成「不是商品卡」。
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(card)
        val r = Rect()
        var visited = 0

        while (queue.isNotEmpty() && visited < CARD_SIGNAL_NODES) {
            val node = queue.removeFirst()
            visited++

            val text = node.text?.toString().orEmpty()
            if (text.isNotEmpty() && PRICE_RE.containsMatchIn(text)) return true
            val desc = node.contentDescription?.toString().orEmpty()
            if (desc.isNotEmpty() && PRICE_RE.containsMatchIn(desc)) return true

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
                node.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return false
    }

    /** 卡片里找价格/商品图的节点预算；抖音商城卡片节点多，给小了会漏卡 */
    private const val CARD_SIGNAL_NODES = 300

    /**
     * 电商信号：价格、成交、优惠。只有商品列表里的卡片会同时具备这些。
     * 评论区、视频标题、商品详情页的正文都不会有（详情页的标题块里没有价格）。
     */
    private val COMMERCE_RE = Regex(
        """[¥￥]|\d+(?:[.,]\d+)?\s*元|\d+\.\d{2}(?!\d)|(?:已售|月销|累计售|销量)\s*\d|""" +
            """补贴价|券后|到手价|包邮|\d+\s*人(?:付款|拼过|购买)|加购|免息|分期"""
    )

    /**
     * 这个词是不是落在「商品列表的一行」里？是就返回那一行（节点 + 屏幕矩形）。
     *
     * 判据：
     *  1. 从命中节点往上爬，最近的列表项（挂在可滚动信息流下面 / 带 collectionItemInfo）
     *     就是候选卡；爬到整页高度（> 62% 屏高）说明已经离开列表，直接放弃。
     *  2. 这一行里必须有价格 / 成交 / 优惠信号，否则不是商品卡。
     *
     * 商品详情页（一整块详情内容）、抖音评论区、视频列表都过不了这两条，
     * 所以点进详情、刷评论时不会再乱盖。
     *
     * [requireCommerce] = false 时只做结构定位，不做价格/成交子树扫描；
     * 调用方会用自己的「词 + 电商信号」单遍 BFS 一起判，避免同一棵子树扫两遍。
     */
    private class Listing(val node: AccessibilityNodeInfo, val bounds: Rect)

    private fun productListingItem(
        node: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        requireCommerce: Boolean = true
    ): Listing? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        val r = Rect()
        while (current != null && depth < 12) {
            current.getBoundsInScreen(r)
            val h = r.height()
            // 已经爬到整页 / 详情页大容器：再往上都是页面而不是卡片
            if (h > screenH * CARD_MAX_HEIGHT_RATIO) return null

            val parent = current.parent
            val isItem = current.collectionItemInfo != null ||
                (parent != null && parent.isScrollable && isFeedContainer(parent, screenW, screenH))

            if (isItem) {
                if (r.width() < screenW * CARD_MIN_WIDTH_RATIO || h <= 0) return null
                // 商品卡不会是一条细横条：优惠券 / 品牌横条 / tab 条的高宽比很小，
                // 它们里面有「¥」也会被当成卡，必须排掉。
                if (h < r.width() * 0.22f) return null
                if (requireCommerce && !hasCommerceSignal(current)) return null
                return Listing(current, Rect(r))
            }

            current = parent
            depth++
        }
        return null
    }

    /**
     * 底部购买栏：几乎占满屏宽、只有窄窄一条、贴着屏幕底部。
     * 搜索结果里的「立即抢购」促销卡是整张大卡的一部分，形状完全不同，不会命中。
     */
    private fun isBuyBar(node: AccessibilityNodeInfo, screenW: Int, screenH: Int): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        val r = Rect()
        while (current != null && depth < 5) {
            current.getBoundsInScreen(r)
            val w = r.width()
            val h = r.height()
            if (w >= screenW * 0.70f &&
                h >= screenH * 0.03f && h <= screenH * 0.18f &&
                r.top >= screenH * 0.82f
            ) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    /** 整棵子树找电商信号（价格 / 成交 / 优惠），预算与卡片定位一致 */
    private fun hasCommerceSignal(card: AccessibilityNodeInfo): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(card)
        var visited = 0

        while (queue.isNotEmpty() && visited < CARD_SIGNAL_NODES) {
            val node = queue.removeFirst()
            visited++

            val text = node.text?.toString().orEmpty()
            if (text.isNotEmpty() && COMMERCE_RE.containsMatchIn(text)) return true
            val desc = node.contentDescription?.toString().orEmpty()
            if (desc.isNotEmpty() && COMMERCE_RE.containsMatchIn(desc)) return true

            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return false
    }

    /** 真正的信息流容器：几乎占满屏宽，且高度足够放下至少一行卡片 */
    private fun isFeedContainer(
        container: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int
    ): Boolean {
        val r = Rect()
        container.getBoundsInScreen(r)
        return r.width() >= screenW * 0.70f && r.height() >= screenH * 0.28f
    }

    /**
     * 在「整张卡」的子树里**一遍**同时做两件事：
     *  1. 找命中的屏蔽词；
     *  2. 确认这张卡有价格 / 成交 / 优惠信号。
     *
     * 必须两件事都成立才算商品卡：抖音评论区、视频列表、商品详情正文都没有
     * 价格/成交信号，所以不会在这里被误判。以前是 hasCommerceSignal 扫一遍、
     * matchCardSubtree 再扫一遍，同一棵子树要被跨进程读两轮，淘宝上非常致命。
     */
    private fun matchProductCardSubtree(
        card: AccessibilityNodeInfo,
        engine: RuleEngine,
        pkg: String
    ): String? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(card)
        var visited = 0
        var word: String? = null
        var signal = false

        while (queue.isNotEmpty() && visited < CARD_SIGNAL_NODES) {
            val node = queue.removeFirst()
            visited++

            val text = node.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                if (!signal && COMMERCE_RE.containsMatchIn(text)) signal = true
                if (word == null) word = matchWord(text, engine, pkg)
                if (signal && word != null) return word
            }
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (desc.isNotEmpty()) {
                if (!signal && COMMERCE_RE.containsMatchIn(desc)) signal = true
                if (word == null) word = matchWord(desc, engine, pkg)
                if (signal && word != null) return word
            }

            val count = node.childCount
            for (i in 0 until count) {
                node.getChild(i)?.let { queue.addLast(it) }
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
    private fun wordFromRule(text: String, rule: com.example.keywordblocker.model.Rule): String {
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

