package io.github.hackwoodl.instafocus.hook

/**
 * Instagram v457.0.0.55.73（及相邻版本）跨版本稳定锚点与 View Tag 常量。
 * 全部采用未混淆类、资源条目名与接口方法，不硬编码任何短命的 X.0xxx 混淆类名。
 */
object HookAnchors {

    val FRAGMENT_BASE_CLASSES = listOf(
        "androidx.fragment.app.Fragment"
    )

    val FRAGMENT_LIFECYCLE_METHODS = listOf(
        "onViewCreated",
        "onResume"
    )

    const val MAIN_ACTIVITY_CLASS = "com.instagram.mainactivity.InstagramMainActivity"
    const val SWIPE_NAV_CONTAINER_CLASS = "com.instagram.ui.swipenavigation.container.SwipeNavigationContainer"
    const val EXPLORE_ACTION_BAR_CLASS = "com.instagram.discovery.actionbar.ExploreActionBar"
    const val ANIMATED_HINTS_LAYOUT_CLASS = "com.instagram.ui.widget.edittext.AnimatedHintsTextLayout"
    const val SEARCH_EDIT_TEXT_CLASS = "com.instagram.ui.widget.searchedittext.SearchEditText"

    const val OVERLAY_TAG = "INSTA_FOCUS_SHIELD_OVERLAY"

    const val KEY_KEEPER = 0x5EED_0001
    const val KEY_OVERLAY_REF = 0x5EED_0002
    const val KEY_OVERLAY_VERSION = 0x5EED_0003
    const val KEY_FEED_SURFACE = 0x5EED_0004
    const val KEY_HIDDEN_BY_MODULE = 0x5EED_0005
    const val KEY_DISABLED_REFRESH = 0x5EED_0006
    const val KEY_BOTTOM_BAR_GUARDED = 0x5EED_0007
    const val KEY_TAB_KIND = 0x5EED_0008
    const val KEY_STORIES_HIDDEN = 0x5EED_0009
    const val KEY_STORIES_SAVED_HEIGHT = 0x5EED_000A
    const val KEY_STORIES_RV_WATCHED = 0x5EED_000B
    const val KEY_SEARCH_ORIGINAL_HINTS = 0x5EED_000C
    const val KEY_SEARCH_CLEANED = 0x5EED_000D
    const val KEY_STORIES_ACTIVE = 0x5EED_000E

    const val MAX_TREE_DEPTH = 14
}
