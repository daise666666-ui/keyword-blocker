package com.example.keywordblocker.engine

import com.example.keywordblocker.model.MatchMode
import com.example.keywordblocker.model.Rule
import java.text.Normalizer

/**
 * 归一化：去掉空白 + 零宽字符 + 转小写，避免「华 为」「华为」这类差异漏判。
 *
 * 京东会在标题里插入零宽空格（U+200B），显示出来是 OPPO，
 * 实际字符串是 "O\u200BP\u200BP\u200BO"，直接 contains 永远匹配不上。
 * 淘宝/拼多多也会用全角字符做变形，所以一并做 NFKC 归一。
 */
object TextNorm {

    fun norm(src: String): String {
        val nfkc = Normalizer.normalize(src, Normalizer.Form.NFKC)
        val sb = StringBuilder(nfkc.length)
        for (ch in nfkc) {
            if (ch.isWhitespace() || isInvisible(ch)) continue
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    private fun isInvisible(ch: Char): Boolean = when (ch.code) {
        0x00AD, // soft hyphen
        0x034F, // combining grapheme joiner
        0x061C, // arabic letter mark
        0x115F, 0x1160, // hangul fillers
        0x17B4, 0x17B5, // khmer inherent vowels
        0x180B, 0x180C, 0x180D, 0x180E,
        0x200B, 0x200C, 0x200D, 0x200E, 0x200F, // zero-width + bidi marks
        0x202A, 0x202B, 0x202C, 0x202D, 0x202E,
        0x2060, 0x2061, 0x2062, 0x2063, 0x2064,
        0xFE00, 0xFE0F, // variation selectors
        0xFEFF, // BOM
        0x3164, // hangul filler
        0xFFA0 -> true // halfwidth hangul filler
        else -> false
    }
}

/**
 * 规则匹配。词表只有几十条，线性扫描足够；
 * 只在规则集合变化时重编译正则，避免每次遍历都编译。
 */
class RuleEngine(private val provider: () -> List<Rule>) {

    private data class Compiled(
        val rule: Rule,
        val apps: Set<String>,
        val words: List<String>,
        val regexes: List<Regex>
    )

    private var cachedHash = Int.MIN_VALUE
    private var compiled: List<Compiled> = emptyList()

    @Synchronized
    fun match(text: String, pkg: String): Rule? {
        if (text.isBlank()) return null
        val rules = provider()
        val hash = rules.hashCode()
        if (hash != cachedHash) {
            cachedHash = hash
            compiled = rules.map { rule ->
                Compiled(
                    rule = rule,
                    apps = rule.apps.map { it.lowercase() }.toSet(),
                    words = rule.words.map { TextNorm.norm(it) }.filter { it.isNotEmpty() },
                    regexes = if (rule.mode == MatchMode.REGEX) {
                        rule.words.mapNotNull { runCatching { Regex(it, RegexOption.IGNORE_CASE) }.getOrNull() }
                    } else {
                        emptyList()
                    }
                )
            }
        }

        val norm = TextNorm.norm(text)
        if (norm.isEmpty()) return null
        val lowerPkg = pkg.lowercase()

        for (c in compiled) {
            if ("*" !in c.apps && lowerPkg !in c.apps) continue
            val hit = when (c.rule.mode) {
                MatchMode.SUBSTRING -> c.words.any { norm.contains(it) }
                MatchMode.REGEX -> c.regexes.any { it.containsMatchIn(text) }
            }
            if (hit) return c.rule
        }
        return null
    }
}
