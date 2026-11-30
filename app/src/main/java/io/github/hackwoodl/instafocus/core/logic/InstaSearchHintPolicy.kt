package io.github.hackwoodl.instafocus.core.logic

import io.github.hackwoodl.instafocus.core.model.ModuleConfig

/**
 * Instagram Explore 搜索框轮播联想词（AnimatedHintsTextLayout）清理策略。
 * - 若原本就是干净的中性占位符（"Search" / "搜索"），保持原样不做多余改写；
 * - 若包含多条轮播热搜词、Meta AI 引导文案或推荐联想词，在开启清理时替换为干净的单一占位符。
 */
object InstaSearchHintPolicy {

    private val NEUTRAL_PLACEHOLDERS = setOf(
        "",
        "search",
        "搜索",
        "搜尋",
        "search...",
        "搜索..."
    )

    fun shouldCleanExploreHints(config: ModuleConfig): Boolean =
        config.masterEnabled && config.hideSearchHint

    fun isNeutralPlaceholder(text: CharSequence?): Boolean {
        val trimmed = text?.toString()?.trim()?.lowercase().orEmpty()
        return trimmed in NEUTRAL_PLACEHOLDERS
    }

    /**
     * 判断传入 AnimatedHintsTextLayout.setHints(List) 的提示词列表是否需要清理：
     * - 空列表或仅含单条干净的 "Search"/"搜索" -> 无需修改；
     * - 多条轮播提示或包含 Meta AI / 热搜 / 推荐引导语 -> 需要替换为单一中性占位符。
     */
    fun shouldReplaceHintList(hints: List<CharSequence?>?): Boolean {
        if (hints.isNullOrEmpty()) return false
        if (hints.size == 1 && isNeutralPlaceholder(hints[0])) return false
        return true
    }

    fun isExploreSearchHintViewId(entryName: String?): Boolean {
        if (entryName.isNullOrBlank()) return false
        val id = entryName.trim().lowercase()
        return id == "action_bar_search_hints_text_layout" || id == "action_bar_search_edit_text"
    }
}
