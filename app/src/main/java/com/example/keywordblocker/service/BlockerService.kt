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
     * 以前它在主线程跑，直接把主线程占满 → 滚动事件积压成一批、遮罩不跟手、整个 App 卡。
     * 现在主线程只负责「按 dy 平移 + invalidate」，扫描结果异步回投主线程。
     */
    private val scanExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "kb-scan").apply { isDaemon = true }
    }
    private val scanRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val scanPending = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastScanAt = 0L

    /** 两次扫描的最小间隔，避免内容变化事件把扫描打成连续不断的循环 */
    private val minScanIntervalMs = 400L

    private var refreshScheduled = false
    private var lastBoxes: List<OverlayLayer.Box> = emptyList()
    private var scrollLogCount = 0

    private val refreshTask = Runnable {
        refreshScheduled = false
        refresh()
    }

    /** 兜底轮询：有些 App 不老老实实发 CONTENT_CHANGED / SCROLLED */
    private val pollTask = object : Runnable {
        override fun run() {
            handleDumpIfRequested()
            refresh()
            handler.postDelayed(this, 2500)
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
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> schedule(450)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                scrollLogCount = 0
                schedule(0)
            }
            else -> return
        }
    }

    /**
     * 滚动跟随：不重新扫描节点，而是把现有遮罩按本次滚动增量整体平移，
     * 这样每一帧都不需要调用无障碍接口，能真正做到「贴住内容一起滚」。
     *
     * 注意：只跟随**纵向**滚动（dy）。淘宝/京东页面里有自动轮播的横向列表，
     * 会持续上报 TYPE_VIEW_SCROLLED 且 scrollDeltaX != 0；如果连 dx 也叠加，
     * 遮罩会被一次次往左推，再被重扫拉回来，表现就是「盖一下、往左跳、再盖一下」。
     * 横向滚动不影响纵向卡片的位置，直接忽略。
     */
    private fun onScrolled(event: AccessibilityEvent) {
        val dx: Int
        val dy: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dx = event.scrollDeltaX
            dy = event.scrollDeltaY
        } else {
            dx = 0
            dy = 0
        }

        if (dx != 0 || dy != 0) {
            if (scrollLogCount < 300) {
                Log.d("KB-SCROLL", "dx=$dx dy=$dy boxes=${lastBoxes.size}")
                scrollLogCount++
            }
        }

        val screenH = resources.displayMetrics.heightPixels

        // 没有可用的纵向增量（纯横向滚动 / App 不上报增量）：
        // 不要平移、也不要把遮罩清掉，保持原位等重扫校正即可，避免闪烁。
        if (!store.scrollFollow || lastBoxes.isEmpty() || dy == 0) {
            schedule(300)
            return
        }

        val moved = ArrayList<OverlayLayer.Box>(lastBoxes.size)
        for (box in lastBoxes) {
            val r = Rect(box.rect)
            r.offset(0, -dy)
            if (r.bottom <= 0 || r.top >= screenH) continue
            moved.add(OverlayLayer.Box(r, box.label))
        }
        lastBoxes = moved
        if (moved.isEmpty()) overlay.clear() else overlay.render(moved)
        schedule(300)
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
        scanPending.set(true)
        pumpScan()
    }

    /**
     * 后台扫描泵：同一时刻只有一个扫描线程，事件只会把 [scanPending] 置位，
     * 不会堆出一串扫描任务。两次扫描之间强制留 [minScanIntervalMs] 间隔，
     * 防止淘宝持续发 CONTENT_CHANGED 时把扫描打成死循环（那才是真正卡的原因）。
     */
    private fun pumpScan() {
        if (!scanRunning.compareAndSet(false, true)) return
        scanExecutor.execute {
            try {
                while (scanPending.getAndSet(false)) {
                    val since = android.os.SystemClock.uptimeMillis() - lastScanAt
                    if (since < minScanIntervalMs) {
                        try {
                            Thread.sleep(minScanIntervalMs - since)
                        } catch (_: InterruptedException) {
                        }
                    }
                    lastScanAt = android.os.SystemClock.uptimeMillis()
                    performScan()
                }
            } finally {
                scanRunning.set(false)
                if (scanPending.get()) pumpScan()
            }
        }
    }

    /** 在后台线程跑：读节点树 + 匹配 + 合并，最后把结果投回主线程画。 */
    private fun performScan() {
        val t0 = android.os.SystemClock.uptimeMillis()
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return

        if (pkg !in store.targetPackages()) {
            handler.post {
                overlay.detach()
                lastBoxes = emptyList()
            }
            return
        }

        val dm = resources.displayMetrics
        val hits = NodeScanner.scan(root, pkg, engine, dm.widthPixels, dm.heightPixels)
        val boxes = if (hits.isEmpty()) emptyList() else merge(hits)
        val cost = android.os.SystemClock.uptimeMillis() - t0

        handler.post {
            val current = rootInActiveWindow?.packageName?.toString()
            if (current != pkg) return@post

            if (boxes.isEmpty()) {
                lastBoxes = emptyList()
                overlay.clear()
                Log.d("KB-PERF", "refresh pkg=$pkg hits=0 ${cost}ms")
                return@post
            }
            // 内容没变时不重绘，避免无谓闪烁
            if (boxes == lastBoxes) {
                Log.d("KB-PERF", "refresh pkg=$pkg hits=${hits.size} boxes=${boxes.size} (unchanged) ${cost}ms")
                return@post
            }
            lastBoxes = boxes
            overlay.render(boxes)
            Log.d("KB-PERF", "refresh pkg=$pkg hits=${hits.size} boxes=${boxes.size} ${cost}ms")
        }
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
            dm.widthPixels, dm.heightPixels))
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
        const val ACTION_SET_WORDS = "com.example.keywordblocker.SET_WORDS"
        const val ACTION_DUMP = "com.example.keywordblocker.DUMP"
    }
}
