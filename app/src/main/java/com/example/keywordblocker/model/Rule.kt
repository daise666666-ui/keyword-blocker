package com.example.keywordblocker.model

enum class MatchMode {
    SUBSTRING,
    REGEX
}

enum class Action {
    /** 盖住整张卡片（图片 + 文字），默认行为 */
    MASK_CARD,

    /** 只盖住命中的文字节点（调试用） */
    MASK_TEXT
}

data class Rule(
    val apps: List<String> = listOf("*"),
    val words: List<String> = emptyList(),
    val mode: MatchMode = MatchMode.SUBSTRING,
    val action: Action = Action.MASK_CARD
)
