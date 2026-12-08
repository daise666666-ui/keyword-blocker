package com.example.keywordblocker.data

import android.content.Context
import com.example.keywordblocker.model.Action
import com.example.keywordblocker.model.MatchMode
import com.example.keywordblocker.model.Rule
import org.json.JSONArray
import org.json.JSONObject

/**
 * 极简配置存储。Demo 阶段用 SharedPreferences + JSON，避免引入任何第三方依赖。
 * 后面要换成 DataStore / Room 也只是替换这一层。
 */
class RuleStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("keyword_blocker", Context.MODE_PRIVATE)

    fun rules(): List<Rule> {
        if (!loaded) {
            cached = readRules()
            loaded = true
        }
        return cached
    }

    fun saveRules(rules: List<Rule>) {
        // 进程内共享缓存：配置页和运行中的无障碍服务是两个实例，
        // 不走共享缓存的话，保存后服务读到的还是旧词。
        cached = rules
        loaded = true
        prefs.edit().putString(KEY_RULES, encode(rules)).apply()
    }

    fun targetPackages(): Set<String> {
        // 注意：空集合表示「一个都不勾」，不是「用默认值」。
        // 只有从未保存过（null）才回落到默认三个 App。
        val stored = prefs.getStringSet(KEY_PKGS, null)
        return stored?.toSet() ?: DEFAULT_PKGS
    }

    fun saveTargetPackages(pkgs: Set<String>) {
        prefs.edit().putStringSet(KEY_PKGS, pkgs).apply()
    }

    var debugEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEBUG, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DEBUG, value).apply()
        }

    /** 滚动时让遮罩跟随内容一起移动（App 上报滚动增量时才有效） */
    var scrollFollow: Boolean
        get() = prefs.getBoolean(KEY_SCROLL_FOLLOW, true)
        set(value) {
            prefs.edit().putBoolean(KEY_SCROLL_FOLLOW, value).apply()
        }

    fun requestDump() {
        prefs.edit().putBoolean(KEY_DUMP_REQUEST, true).apply()
    }

    /** 一次性消费，避免日志刷屏 */
    fun consumeDumpRequest(): Boolean {
        if (!prefs.getBoolean(KEY_DUMP_REQUEST, false)) return false
        prefs.edit().putBoolean(KEY_DUMP_REQUEST, false).apply()
        return true
    }

    private fun readRules(): List<Rule> {
        val raw = prefs.getString(KEY_RULES, null) ?: return emptyList()
        return runCatching { decode(raw) }.getOrDefault(emptyList())
    }

    companion object {
        private const val KEY_RULES = "rules"
        private const val KEY_PKGS = "packages"
        private const val KEY_DEBUG = "debug"
        private const val KEY_SCROLL_FOLLOW = "scroll_follow"
        private const val KEY_DUMP_REQUEST = "dump_request"

        /** 全进程共享的规则缓存（绕过 UI 与无障碍服务实例分离的问题） */
        @Volatile
        private var cached: List<Rule> = emptyList()

        @Volatile
        private var loaded = false

        /** 首版只支持这三个，其它 App 可在配置页手动加包名 */
        val DEFAULT_PKGS = setOf(
            "com.taobao.taobao",      // 淘宝
            "com.jingdong.app.mall",  // 京东
            "com.xunmeng.pinduoduo"   // 拼多多
        )

        fun encode(rules: List<Rule>): String {
            val arr = JSONArray()
            for (rule in rules) {
                arr.put(JSONObject().apply {
                    put("apps", JSONArray(rule.apps))
                    put("words", JSONArray(rule.words))
                    put("mode", rule.mode.name)
                    put("action", rule.action.name)
                })
            }
            return arr.toString()
        }

        fun decode(raw: String): List<Rule> {
            val arr = JSONArray(raw)
            val out = ArrayList<Rule>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Rule(
                        apps = o.optJSONArray("apps").toStringList(),
                        words = o.optJSONArray("words").toStringList(),
                        mode = runCatching { MatchMode.valueOf(o.optString("mode", "SUBSTRING")) }
                            .getOrDefault(MatchMode.SUBSTRING),
                        action = runCatching { Action.valueOf(o.optString("action", "MASK_CARD")) }
                            .getOrDefault(Action.MASK_CARD)
                    )
                )
            }
            return out
        }

        private fun JSONArray?.toStringList(): List<String> = this?.let { arr ->
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "")
                if (s.isNotBlank()) out.add(s)
            }
            out
        } ?: emptyList()
    }
}
