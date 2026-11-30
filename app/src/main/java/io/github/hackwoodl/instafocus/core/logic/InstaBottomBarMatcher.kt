package io.github.hackwoodl.instafocus.core.logic

import io.github.hackwoodl.instafocus.core.model.ModuleConfig

enum class BottomTabKind {
    HOME,
    SEARCH,
    REELS,
    CREATE,
    DIRECT,
    PROFILE,
    NEWS,
    OTHER
}

/**
 * Instagram v457 底部导航栏（@id/tab_bar）条目纯逻辑分类与开关判定。
 * 基于 IgTab（LX/03ec）实装 APK 逆向核验的全部真实资源 ID：
 * - @id/feed_tab / @id/feed_switcher -> HOME（永久保护）
 * - @id/search_tab -> SEARCH（永久保护，保证随时可进入搜索）
 * - @id/direct_tab -> DIRECT（永久保护，保证随时可进入私信）
 * - @id/profile_tab -> PROFILE（永久保护）
 * - @id/news_tab -> NEWS（永久保护）
 * - @id/clips_tab -> REELS（按 hideReelsTab 开关可选隐藏）
 * - @id/creation_tab / @id/share_tab -> CREATE（按 hideCreateTab 开关可选隐藏）
 */
object InstaBottomBarMatcher {

    private val BOTTOM_BAR_CONTAINER_IDS = setOf(
        "tab_bar",
        "bottom_navigation_bar",
        "ls_nav_bar"
    )

    fun isBottomBarContainerId(entryName: String?): Boolean {
        if (entryName.isNullOrBlank()) return false
        return entryName.trim().lowercase() in BOTTOM_BAR_CONTAINER_IDS
    }

    fun classifyTab(
        entryName: String?,
        contentDesc: String? = null,
        tabEnumName: String? = null
    ): BottomTabKind {
        val id = entryName?.trim()?.lowercase().orEmpty()
        when (id) {
            "feed_tab", "feed_switcher" -> return BottomTabKind.HOME
            "search_tab" -> return BottomTabKind.SEARCH
            "clips_tab" -> return BottomTabKind.REELS
            "creation_tab", "share_tab" -> return BottomTabKind.CREATE
            "direct_tab" -> return BottomTabKind.DIRECT
            "profile_tab", "producer_profile_tab" -> return BottomTabKind.PROFILE
            "news_tab" -> return BottomTabKind.NEWS
        }

        val enumUpper = tabEnumName?.trim()?.uppercase().orEmpty()
        when (enumUpper) {
            "FEED", "FEED_SWITCHER" -> return BottomTabKind.HOME
            "SEARCH" -> return BottomTabKind.SEARCH
            "CLIPS" -> return BottomTabKind.REELS
            "CREATION", "SHARE" -> return BottomTabKind.CREATE
            "DIRECT" -> return BottomTabKind.DIRECT
            "PROFILE", "PRODUCER_PROFILE_PANEL" -> return BottomTabKind.PROFILE
            "NEWS" -> return BottomTabKind.NEWS
        }

        val desc = contentDesc?.trim()?.lowercase().orEmpty()
        if (desc.isNotEmpty()) {
            when {
                desc == "home" || desc == "首页" || desc == "主页" -> return BottomTabKind.HOME
                desc.contains("reels") || desc.contains("clips") || desc.contains("短视频") -> return BottomTabKind.REELS
                desc == "create" || desc == "new post" || desc == "post" || desc == "创建" || desc == "发布" || desc == "新帖子" -> return BottomTabKind.CREATE
                desc.contains("search") || desc.contains("explore") || desc.contains("搜索") || desc.contains("发现") || desc.contains("探索") -> return BottomTabKind.SEARCH
                desc.contains("direct") || desc.contains("message") || desc.contains("messaging") || desc.contains("消息") || desc.contains("私信") -> return BottomTabKind.DIRECT
                desc.contains("profile") || desc.contains("个人主页") -> return BottomTabKind.PROFILE
                desc.contains("notification") || desc.contains("activity") || desc.contains("通知") -> return BottomTabKind.NEWS
            }
        }

        return BottomTabKind.OTHER
    }

    /** 永远只允许隐藏用户明确勾选的 REELS 与 CREATE，绝不隐藏首页、搜索、私信、个人主页与通知。 */
    fun shouldHideTab(kind: BottomTabKind, config: ModuleConfig): Boolean {
        if (!config.masterEnabled) return false
        return when (kind) {
            BottomTabKind.REELS -> config.hideReelsTab
            BottomTabKind.CREATE -> config.hideCreateTab
            BottomTabKind.HOME,
            BottomTabKind.SEARCH,
            BottomTabKind.DIRECT,
            BottomTabKind.PROFILE,
            BottomTabKind.NEWS,
            BottomTabKind.OTHER -> false
        }
    }

    /** 该底栏 Tab 是否天然属于非屏蔽的安全主动入口（切换过去应立刻解除静音）。 */
    fun isAlwaysUnmutedTab(kind: BottomTabKind): Boolean = when (kind) {
        BottomTabKind.DIRECT,
        BottomTabKind.PROFILE,
        BottomTabKind.NEWS,
        BottomTabKind.CREATE -> true
        BottomTabKind.HOME,
        BottomTabKind.REELS,
        BottomTabKind.SEARCH,
        BottomTabKind.OTHER -> false
    }
}
