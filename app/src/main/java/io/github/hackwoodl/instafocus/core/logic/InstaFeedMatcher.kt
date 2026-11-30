package io.github.hackwoodl.instafocus.core.logic

/**
 * Instagram 被动信息流入口的纯逻辑分类器（无 Android 依赖，基于 v457.0.0.55.73 实装 APK 逆向验证）。
 *
 * 混淆兼容设计：
 * Instagram 使用 Redex 将绝大多数 Fragment 混淆为 X.0xxx，但保留了：
 * 1. 静态字段 __redex_internal_original_name（如 MainFeedFragment / ClipsTabFragment / ClipsViewerFragment / ExploreFragment / DirectInboxFragment / DirectThreadFragment）；
 * 2. AnalyticsModule.getModuleName()（如 feed_timeline / clips_viewer_clips_tab / explore_popular / direct_inbox / direct_thread / newsfeed_you / clips_viewer_direct / clips_viewer_serp_*）。
 * 本分类器仅依赖这些跨版本稳定的原名与 moduleName，不硬编码任何短命的 X.0xxx 混淆类名。
 */
object InstaFeedMatcher {

    enum class FeedSurface(val feedKey: String) {
        HOME_FEED("feed_home"),
        REELS_TAB("feed_reels"),
        EXPLORE_FEED("feed_explore")
    }

    sealed interface MatchResult {
        /** 需要施加遮罩并门控静音的三大被动刷流入口之一 */
        data class Feed(val surface: FeedSurface, val label: String) : MatchResult

        /** 已匹配被动流内部嵌套的子 Fragment（如 ClipsTabFragment 内的 ClipsViewerFragment），隐藏其视频 Surface 但不重复叠遮罩且不解除静音 */
        data class FeedDescendant(val parentSurface: FeedSurface) : MatchResult

        /** 明确保护的主动功能页面（搜索/SERP/私信 DM/个人主页/通知/从 DM 或搜索打开的单条帖子与 Reels 详情），绝不遮挡且立即解除静音 */
        data object Excluded : MatchResult

        /** 外层容器或未知辅助页面（fail-open，绝不误伤） */
        data object NonFeed : MatchResult
    }

    private val MAIN_HOST_ACTIVITIES = setOf(
        "com.instagram.mainactivity.InstagramMainActivity",
        "com.instagram.android.activity.MainTabActivity"
    )

    private val SHELL_CONTAINERS = setOf(
        "IgTabHostFragment",
        "MainFeedFeedSwitcherHostFragment",
        "MainFeedFeedSwitcherPageHostFragment",
        "TabHostFragment"
    )

    private val HOME_FEED_MODULES = setOf(
        "feed_timeline",
        "feed_timeline_following",
        "feed_timeline_favorites",
        "feed_timeline_friends",
        "feed_timeline_all"
    )

    private val EXPLORE_FEED_MODULES = setOf(
        "explore_popular",
        "explore_popular_major_unit",
        "explore_popular_default_unit",
        "explore_interest_filtered",
        "explore_all:0"
    )

    private val REELS_TAB_MODULES = setOf(
        "clips_viewer_clips_tab",
        "clips_viewer_clips_tab_homecoming",
        "clips_tab"
    )

    private val EXCLUDED_EXACT_NAMES = setOf(
        "DirectInboxFragment",
        "DirectThreadFragment",
        "DirectThreadToggleFragment",
        "DirectThreadSharedMediaFragment",
        "DirectThreadSharedPostsFragment",
        "DirectThreadSharedLinksFragment",
        "DirectVisualMessageViewerFragment",
        "DirectVisualReplyFragment",
        "DirectSearchInboxFragment",
        "DirectSearchInboxEditHistoryFragment",
        "DirectSearchInboxSeeAllFragment",
        "DirectClipsPreviewFragment",
        "DirectShareSheetFragment",
        "SearchFragment",
        "SingleSearchTypeaheadTabFragment",
        "CompositeSerpTabbedFragment",
        "BaseSerpGridFragment",
        "ForYouSerpGridFragment",
        "AudioSerpGridFragment",
        "HashtagSerpGridFragment",
        "UserSerpGridFragment",
        "NonProfiledSerpGridFragment",
        "ProductsSerpGridFragment",
        "LongformSerpFragment",
        "LiveSerpFragment",
        "AiSearchFragment",
        "EditSearchHistoryFragment",
        "DiscoverPeopleSearchFragment",
        "SingleMediaFeedFragment",
        "ContextualFeedFragment",
        "DiscoveryChainingFeedFragment",
        "CommentListBottomsheetFragment",
        "CommentListBottomsheetComposeFragment",
        "UserDetailFragment",
        "ProfileMediaTabFragment",
        "ClipsProfileTabFragment",
        "ProfileTabbedExplorerFragment",
        "SavedTabbedFeedFragment",
        "SavedClipsFragment",
        "ArchiveHomeFragment",
        "ArchiveFeedFragment",
        "NewsfeedFragment",
        "NewsfeedYouComposeFragment",
        "NewsfeedFollowRollupFragment",
        "ReelViewerFragment"
    )

    fun isMainHostActivityName(activityClassName: String?): Boolean {
        if (activityClassName.isNullOrBlank()) return false
        return activityClassName in MAIN_HOST_ACTIVITIES
    }

    fun isShellContainerName(fragmentClassName: String, originalName: String? = null): Boolean {
        val simpleName = extractSimpleName(originalName, fragmentClassName)
        return simpleName in SHELL_CONTAINERS
    }

    fun isReelsTabModuleName(moduleName: String?): Boolean {
        if (moduleName.isNullOrBlank()) return false
        val m = moduleName.trim().lowercase()
        return m in REELS_TAB_MODULES || m.startsWith("clips_viewer_clips_tab_")
    }

    fun classify(
        fragmentClassName: String,
        originalName: String? = null,
        moduleName: String? = null,
        ancestorFeedSurface: FeedSurface? = null
    ): MatchResult {
        val simpleName = extractSimpleName(originalName, fragmentClassName)
        val fullLower = fragmentClassName.lowercase()
        val simpleLower = simpleName.lowercase()
        val modLower = moduleName?.trim()?.lowercase().orEmpty()

        // 1. 外层容器壳（IgTabHostFragment / MainFeedFeedSwitcherHostFragment）绝不直接叠遮罩
        if (simpleName in SHELL_CONTAINERS) {
            return MatchResult.NonFeed
        }

        // 2. 主动搜索 / SERP / DM 私信 / 通知 / 个人主页 / 单个帖子详情最高优先级放行（即便被误挂载在某容器下也不得遮挡）
        if (isExplicitlyExcluded(simpleName, simpleLower, fullLower, modLower)) {
            return MatchResult.Excluded
        }

        // 3. 首页 Feed：MainFeedFragment
        if (simpleName == "MainFeedFragment") {
            return MatchResult.Feed(FeedSurface.HOME_FEED, "首页")
        }

        // 4. Reels 底部 Tab 容器：ClipsTabFragment
        if (simpleName == "ClipsTabFragment") {
            return MatchResult.Feed(FeedSurface.REELS_TAB, "Reels")
        }

        // 5. Explore 发现页：ExploreFragment（顶部 ExploreActionBar 搜索框将被精准保留）
        if (simpleName == "ExploreFragment") {
            return MatchResult.Feed(FeedSurface.EXPLORE_FEED, "发现")
        }

        // 6. ClipsViewerFragment 精准分流：
        //    - 若位于 ClipsTabFragment 内 -> 作为 FeedDescendant（隐藏 SurfaceView，不叠双层遮罩，不解除静音）
        //    - 若不在 ClipsTabFragment 内但 moduleName 明确为 clips_viewer_clips_tab -> 作为 REELS_TAB 屏蔽
        //    - 其余任意来源（DM / 搜索 SERP / 个人主页 / 通知 / 收藏 / 外部链接 / UNKNOWN）-> 100% 放行并立即解除静音
        if (simpleName == "ClipsViewerFragment") {
            return when {
                ancestorFeedSurface == FeedSurface.REELS_TAB -> MatchResult.FeedDescendant(FeedSurface.REELS_TAB)
                isReelsTabModuleName(modLower) -> MatchResult.Feed(FeedSurface.REELS_TAB, "Reels")
                else -> MatchResult.Excluded
            }
        }

        // 7. 已在三大被动流内部嵌套的其他子 Fragment（不重复叠遮罩，也不得误解除静音）
        if (ancestorFeedSurface != null) {
            return MatchResult.FeedDescendant(ancestorFeedSurface)
        }

        // 8. 兜底：若未来某版 Instagram 移除了 __redex_internal_original_name，仅用精确 moduleName 匹配三大被动流
        if (originalName.isNullOrBlank() && modLower.isNotEmpty()) {
            if (modLower in HOME_FEED_MODULES) {
                return MatchResult.Feed(FeedSurface.HOME_FEED, "首页")
            }
            if (isReelsTabModuleName(modLower)) {
                return MatchResult.Feed(FeedSurface.REELS_TAB, "Reels")
            }
            if (modLower in EXPLORE_FEED_MODULES) {
                return MatchResult.Feed(FeedSurface.EXPLORE_FEED, "发现")
            }
        }

        return MatchResult.NonFeed
    }

    private fun isExplicitlyExcluded(
        simpleName: String,
        simpleLower: String,
        fullLower: String,
        modLower: String
    ): Boolean {
        if (simpleName in EXCLUDED_EXACT_NAMES) return true

        // 类名 / Redex 原名关键词保护（注意排除 MainFeedFragment / ExploreFragment / ClipsTabFragment / ClipsViewerFragment 自身）
        if (simpleLower.contains("directinbox") ||
            simpleLower.contains("directthread") ||
            simpleLower.contains("directvisual") ||
            simpleLower.contains("directsearch") ||
            simpleLower.contains("typeahead") ||
            simpleLower.contains("serp") ||
            simpleLower.contains("searchresult") ||
            simpleLower.contains("newsfeed") ||
            simpleLower.contains("userdetail") ||
            simpleLower.contains("singlemediafeed") ||
            simpleLower.contains("contextualfeed") ||
            simpleLower.contains("commentlist") ||
            simpleLower.contains("reelviewer") ||
            simpleLower.contains("storyviewer") ||
            simpleLower.contains("cameracreation") ||
            simpleLower.contains("followersshare") ||
            fullLower.contains(".direct.") && !simpleLower.contains("mainfeed")
        ) {
            return true
        }

        // moduleName 保护：DM、搜索、SERP、个人主页、通知、Story 播放、单条帖子/评论
        if (modLower.isNotEmpty()) {
            if (modLower.startsWith("direct_") ||
                modLower == "direct" ||
                modLower == "shared_reels_inbox" ||
                modLower.startsWith("newsfeed") ||
                modLower == "profile" ||
                modLower == "self_profile" ||
                modLower == "clips_profile" ||
                modLower == "self_clips_profile" ||
                modLower.contains("serp") ||
                modLower.contains("typeahead") ||
                modLower.contains("search_result") ||
                modLower.contains("blended_search") ||
                modLower.contains("universal_search") ||
                modLower.startsWith("stories_viewer") ||
                modLower.startsWith("reel_viewer") ||
                modLower.startsWith("comments_") ||
                modLower.startsWith("feed_contextual_") ||
                modLower.startsWith("tabbed_gallery_camera")
            ) {
                return true
            }
        }

        return false
    }

    private fun extractSimpleName(originalName: String?, fragmentClassName: String): String {
        val raw = originalName?.trim()?.takeIf { it.isNotEmpty() } ?: fragmentClassName
        val noDollar = raw.substringBefore('$')
        return noDollar.substringAfterLast('.')
    }
}
