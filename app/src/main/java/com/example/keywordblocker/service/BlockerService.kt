package com.example.keywordblocker.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.example.keywordblocker.data.RuleStore
import com.example.keywordblocker.engine.NodeScanner
import com.example.keywordblocker.engine.RuleEngine
import com.example.keywordblocker.model.Rule
import java.io.File

class BlockerService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var store: RuleStore
    private lateinit var engine: RuleEngine
    private lateinit var overlay: OverlayLayer

    /**
     * 节点树扫描放到后台线程。
     *
     * 淘宝新版一页 1000+ 节点，一次 scan 会做几千次跨进程调用，慢的时候要 1–2 秒。
     * 以前它在主线程跑，直接把主线程占满 → 滚动卡顿、整页事件积压。
     * 现在主线程只负责「滚动时隐藏 / 扫描完重绘」，扫描结果异步回投主线程。
     */
    private val scanExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "kb-scan").apply { isDaemon = true }
    }
    private val scanRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val scanPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastScanAt = 0L

    /** 基础扫描间隔；按上一次扫描耗时自适应（见 [pumpScan]） */
    @Volatile
    private var baseIntervalMs = 400L

    /** 连续多少次扫描结果完全没变。结果稳定时指数退避，避免空闲时还一直扫。 */
    @Volatile
    private var stableScans = 0

    /** 滚动停下 / 切换页面时要求「立刻扫一次」，不受退避间隔限制 */
    private val forceScan = java.util.concurrent.atomic.AtomicBoolean(false)

    private var refreshScheduled = false
    private var lastBoxes: List<OverlayLayer.Box> = emptyList()
    private var scrollLogCount = 0

    /** true 表示用户正在滚动：期间遮罩完全隐藏，扫描结果也不许画出来 */
    @Volatile
    private var scrolling = false

    /** 让正在跑的扫描尽快退出，避免它一边滑一边继续读节点、拖慢目标 App */
    @Volatile
    private var cancelScan = false

    private val refreshTask = Runnable {
        refreshScheduled = false
        refresh()
    }

    /** iOS 风格：滚动停下后才重新扫描、重新盖上 */
    private val scrollStopTask = object : Runnable {
        override fun run() {
            scrolling = false
            stableScans = 0
            forceScan.set(true)
            refresh()
        }
    }

    /** 兜底轮询：有些 App 不老老实实发 CONTENT_CHANGED / SCROLLED。间隔别太短，
     *  否则 2.5s 一次、一次扫 2.5s，会变成扫描常驻，跟目标 App 抢主线程。
     *  淘宝这类列表主要靠事件驱动，轮询只是兜底，拉长到 10s 减少空闲时的无用扫描。 */
    private val pollTask = object : Runnable {
        override fun run() {
            handleDumpIfRequested()
            refresh()
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = RuleStore(this)
        engine = RuleEngine { store.rules() }
        overlay = OverlayLayer(this)

        // 调试/自动化通道：adb 可以直接改词、抓节点树
        val filter = IntentFilter().apply {
            addAction(ACTION_SET_WORDS)
            addAction(ACTION_DUMP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(cmdReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(cmdReceiver, filter)
        }
    }

    private val cmdReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                ACTION_SET_WORDS -> {
                    val raw = intent.getStringExtra("words").orEmpty()
                    val words = raw.split(',', '，')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    store.saveRules(listOf(Rule(apps = listOf("*"), words = words)))
                    Log.i(TAG, "words set via adb: $words")
                    schedule(0)
                }
                ACTION_DUMP -> dumpToFile()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        handler.post(pollTask)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> onScrolled(event)
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> schedule(150)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                scrolling = false
                cancelScan = true
                stableScans = 0
                forceScan.set(true)
                handler.removeCallbacks(scrollStopTask)
                scrollLogCount = 0
                // 输入法弹出（点击搜索框、评论输入框）时立即撤掉遮罩：
                // 遮罩是覆盖窗口，不能压在键盘 / 输入框上面。
                if (imeVisible()) {
                    hideOverlay()
                    return
                }
                schedule(0)
            }
            else -> return
        }
    }

    /** 调试：打印 事件类型 / 包名 / 增量 / 滚动源节点，定位「拖动时没收到 SCROLLED」 */
    private fun logScrollEvent(event: AccessibilityEvent) {
        val src = event.source
        val cls = src?.className?.toString()?.substringAfterLast('.')
        val r = Rect()
        src?.getBoundsInScreen(r)
        Log.d(
            "KB-SCROLL",
            "type=${event.eventType} pkg=${event.packageName} dx=${event.scrollDeltaX} dy=${event.scrollDeltaY} src=$cls ${r.toShortString()} scrollable=${src?.isScrollable}"
        )
    }

    /**
     * 不跟手：收到**纵向滚动**就把遮罩全部清掉，等滚动停下再重新扫描、重新盖。
     *
     * 为什么不做平移跟随：淘宝页面滚动时每帧都在变，靠 scrollDeltaY 平移既容易累积误差，
     * 又会在快速滑动/回弹时出现残影；而全树扫描一次要 1–2 秒，强跟反而更乱。
     * 直接隐藏 + 停下重扫，视觉上最干净。
     *
     * 怎么判断是不是「纵向滚动」：
     *  - 大多数设备会带 scrollDeltaY，dy != 0 就是纵向。
     *  - 但也有设备（ColorOS）主列表滚动时 dy 恒为 0 —— 这时改用滚动源判断：
     *    主列表的 RecyclerView 几乎占满整屏（高度 ≥ 屏高 35%），
     *    而横向轮播的 RecyclerView 只有一条，高度很矮，可以排掉。
     *  - 纯横向（dx != 0 && dy == 0）直接忽略：首页有自动轮播的横向列表，
     *    如果也当成滚动，遮罩会被反复清掉又盖上，就是闪烁。
     */
    private fun onScrolled(event: AccessibilityEvent) {
        if (scrollLogCount < 300) {
            logScrollEvent(event)
            scrollLogCount++
        }
        val dx: Int
        val dy: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dx = event.scrollDeltaX
            dy = event.scrollDeltaY
        } else {
            dx = 0
            dy = 0
        }

        // 纯横向滚动 → 自动轮播，忽略
        if (dy == 0 && dx != 0) return

        // dx/dy 都是 0：只有「滚动源是占满屏幕的主列表」才当成纵向滚动
        if (dy == 0 && !isTallScrollSource(event)) return

        scrolling = true
        cancelScan = true
        hideOverlay()

        // 每个滚动事件都重置计时器：只有真正停下来才重扫，不会在滑动中途反复盖。
        handler.removeCallbacks(scrollStopTask)
        handler.postDelayed(scrollStopTask, SCROLL_STOP_DELAY_MS)
    }

    /** 滚动源是不是「主列表」：可滚动且高度 ≥ 屏高 35%（横向轮播只有一条，很矮） */
    private fun isTallScrollSource(event: AccessibilityEvent): Boolean {
        val src = event.source ?: return false
        if (!src.isScrollable) return false
        val r = Rect()
        src.getBoundsInScreen(r)
        return r.height() >= resources.displayMetrics.heightPixels * 0.35f
    }

    private fun hideOverlay() {
        if (lastBoxes.isEmpty()) return
        lastBoxes = emptyList()
        overlay.clear()
        Log.d("KB-SCROLL", "hide overlay")
    }

    /**
     * 防抖但**不会饿死**：如果已经有一次刷新在排队，就直接复用。
     * 之前每次事件都 removeCallbacks + 重排，淘宝持续发 CONTENT_CHANGED 时
     * 刷新会被无限推迟，表现就是「很久才跳出来」。
     */
    private fun schedule(delayMs: Long) {
        if (refreshScheduled) return
        refreshScheduled = true
        handler.postDelayed(refreshTask, delayMs)
    }

    private fun refresh() {
        // 滚动期间不做无用扫描；scrollStopTask 会把 scrolling 置回 false 再触发一次
        if (scrolling) return
        scanPending.set(true)
        pumpScan()
    }

    /**
     * 后台扫描泵：同一时刻只有一个扫描线程，事件只会把 [scanPending] 置位，
     * 不会堆出一串扫描任务。两次扫描之间强制留间隔，
     * 防止淘宝持续发 CONTENT_CHANGED 时把扫描打成死循环（那才是真正卡的原因）。
     *
     * 间隔有三层保护：
     *  1. 基础间隔按上次扫描耗时自适应：扫得越慢，等得越久；
     *  2. 结果连续不变时指数退避（淘宝空闲时计时器/轮播仍在不停发事件，
     *     不退避就会「扫 1s、等 3s、再扫 1s」永远转下去，目标 App 一直卡）；
     *  3. 滚动停下 / 切页时 [forceScan] 跳过一次等待，保证及时盖上。
     */
    private fun pumpScan() {
        if (!scanRunning.compareAndSet(false, true)) return
        scanExecutor.execute {
            try {
                while (scanPending.getAndSet(false)) {
                    if (!forceScan.getAndSet(false)) {
                        // 分片等待：期间如果来了「滚动停下 / 切页」的强制刷新，
                        // 最多 40ms 内就跳出等待，不会让新遮罩干等一个 10s 的退避。
                        var remaining = currentIntervalMs() -
                            (android.os.SystemClock.uptimeMillis() - lastScanAt)
                        while (remaining > 0 && !forceScan.get()) {
                            val step = minOf(remaining, 40L)
                            try {
                                Thread.sleep(step)
                            } catch (_: InterruptedException) {
                                break
                            }
                            remaining -= step
                        }
                        forceScan.set(false)
                    }
                    lastScanAt = android.os.SystemClock.uptimeMillis()
                    val cost = performScan()
                    if (cost > 0) {
                        // 慢扫描 → 间隔拉大，最多 3 秒；快扫描保持 300ms
                        baseIntervalMs = (cost * 2).coerceIn(300L, 3000L)
                    }
                }
            } finally {
                scanRunning.set(false)
                if (scanPending.get()) pumpScan()
            }
        }
    }

    /** 结果稳定时指数退避，最多 8 秒；一旦内容变化就回到基础间隔。 */
    private fun currentIntervalMs(): Long {
        val stable = stableScans.coerceAtMost(6)
        return if (stable == 0) baseIntervalMs
        else minOf(baseIntervalMs * (stable + 1), 8_000L)
    }

    /** 在后台线程跑：读节点树 + 匹配 + 合并，最后把结果投回主线程画。返回本次扫描耗时。 */
    private fun performScan(): Long {
        // 用户正在滚动/触摸：这轮直接跳过，别跟目标 App 抢主线程
        if (scrolling) return 0
        cancelScan = false

        val t0 = android.os.SystemClock.uptimeMillis()
        val root = rootInActiveWindow ?: return 0
        val pkg = root.packageName?.toString() ?: return 0

        if (pkg !in store.targetPackages()) {
            handler.post {
                overlay.detach()
                lastBoxes = emptyList()
            }
            return 0
        }

        // 输入法可见时不遮：用户正在输入，遮罩不能盖住键盘或输入框
        if (imeVisible()) {
            handler.post {
                lastBoxes = emptyList()
                overlay.clear()
            }
            return 0
        }

        val dm = resources.displayMetrics
        val bars = systemWindowRects()
        val hits = NodeScanner.scan(
            root, pkg, engine, dm.widthPixels, dm.heightPixels, systemBars = bars
        ) { cancelScan }
        if (cancelScan) return 0
        val boxes = if (hits.isEmpty()) emptyList() else merge(hits)
        val cost = android.os.SystemClock.uptimeMillis() - t0

        handler.post {
            // 扫描期间用户又开始滚了：这一份结果作废，等停下后的重扫
            if (scrolling) return@post

            // 扫描期间弹出了输入法：不画，避免盖住键盘
            if (imeVisible()) {
                lastBoxes = emptyList()
                overlay.clear()
                return@post
            }

            val current = rootInActiveWindow?.packageName?.toString()
            if (current != pkg) return@post

            if (boxes.isEmpty()) {
                if (lastBoxes.isEmpty()) stableScans++ else stableScans = 0
                lastBoxes = emptyList()
                overlay.clear()
                Log.d("KB-PERF", "refresh pkg=$pkg hits=0 ${cost}ms stable=$stableScans")
                return@post
            }
            // 内容没变时不重绘，避免无谓闪烁；连续不变则退避，少扫几次
            if (boxes == lastBoxes) {
                stableScans++
                Log.d(
                    "KB-PERF",
                    "refresh pkg=$pkg hits=${hits.size} boxes=${boxes.size} (unchanged) ${cost}ms " +
                        "stable=$stableScans next=${currentIntervalMs()}ms"
                )
                return@post
            }
            stableScans = 0
            lastBoxes = boxes
            overlay.render(boxes)
            Log.d("KB-PERF", "refresh pkg=$pkg hits=${hits.size} boxes=${boxes.size} ${cost}ms")
        }
        return cost
    }

    /**
     * 输入法窗口是否可见。
     * 遮罩是覆盖在应用上的窗口，不能盖到键盘上；输入时直接不画。
     */
    private fun imeVisible(): Boolean = try {
        windows?.any { it != null && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
    } catch (_: Throwable) {
        false
    }

    /**
     * 系统窗口（状态栏 / 通知横幅 / 底部导航栏）的矩形。
     * 这些是系统画的东西，遮罩永远不该盖上去——拼多多那次整个状态栏被盖掉就是这个原因。
     */
    private fun systemWindowRects(): List<Rect> {
        val out = ArrayList<Rect>(4)
        val wins = try {
            windows
        } catch (_: Throwable) {
            null
        } ?: return out
        for (w in wins) {
            if (w == null) continue
            if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            val r = Rect()
            w.getBoundsInScreen(r)
            if (!r.isEmpty) out.add(r)
        }
        return out
    }

    /** 多张卡片的矩形可能相互包含（文字命中了整卡，图片也命中了整卡），合并去重 */
    private fun merge(hits: List<NodeScanner.Hit>): List<OverlayLayer.Box> {
        val sorted = hits.sortedByDescending { it.bounds.width().toLong() * it.bounds.height() }
        val kept = ArrayList<OverlayLayer.Box>(sorted.size)
        for (hit in sorted) {
            val covered = kept.any { it.rect.contains(hit.bounds) }
            if (covered) continue
            kept.add(OverlayLayer.Box(Rect(hit.bounds), hit.word))
            if (kept.size >= 60) break
        }
        return kept
    }

    private fun handleDumpIfRequested() {
        if (!store.consumeDumpRequest()) return
        dumpToFile()
    }

    /** 把完整节点树写到 app 私有目录，同时按 3KB 分段打到 logcat，方便 adb 直接取 */
    private fun dumpToFile() {
        val root = rootInActiveWindow ?: run {
            Log.w(TAG, "dump: no root window")
            return
        }
        val dm = resources.displayMetrics
        val body = buildString {
            append("pkg=").append(root.packageName).append('\n')
            append("screen=").append(dm.widthPixels).append('x').append(dm.heightPixels).append('\n')
            append("words=").append(store.rules().flatMap { it.words }).append('\n')
            append("targets=").append(store.targetPackages()).append('\n')
            append("----\n")
            append(NodeScanner.dump(root))
        }

        val dir = getExternalFilesDir("dumps") ?: filesDir
        runCatching {
            dir.mkdirs()
            File(dir, "dump.txt").writeText(body)
        }
        Log.i(TAG, "dump: pkg=${root.packageName} chars=${body.length}")
        body.chunked(3000).forEachIndexed { index, part ->
            Log.i(TAG, "[$index] $part")
        }

        // 同时输出「这次会盖哪些矩形」，方便和截图逐像素对照，不用再猜时序
        val boxes = merge(NodeScanner.scan(root, root.packageName?.toString() ?: "", engine,
            dm.widthPixels, dm.heightPixels, systemBars = systemWindowRects()))
        Log.i(TAG, "===== BOXES (${boxes.size}) =====")
        for (b in boxes) {
            Log.i(TAG, "BOX ${b.rect.toShortString()} \"${b.label}\"")
        }
        Log.i(TAG, "===== END BOXES =====")
        Log.i(TAG, "===== END DUMP =====")
    }

    override fun onInterrupt() {
        overlay.clear()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        overlay.detach()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(cmdReceiver) }
        runCatching { overlay.detach() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "KB-DUMP"
        private const val SCROLL_STOP_DELAY_MS = 100L
        const val ACTION_SET_WORDS = "com.example.keywordblocker.SET_WORDS"
        const val ACTION_DUMP = "com.example.keywordblocker.DUMP"
    }
}

