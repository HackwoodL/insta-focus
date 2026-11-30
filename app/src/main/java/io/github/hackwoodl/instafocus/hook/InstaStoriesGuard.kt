package io.github.hackwoodl.instafocus.hook

import android.view.View
import android.view.ViewGroup
import io.github.hackwoodl.instafocus.core.model.ModuleConfig

/**
 * Instagram 首页顶部 Stories 快拍栏可选屏蔽守卫（默认关闭）：
 * - 基于 v457 真实解包布局（layout_main_feed_rv）：
 *   IgFrameLayout -> StickyHeaderListView(@id/sticky_header_list) -> SwipeRefreshLayout -> RefreshableNestedScrollingParent -> MainFeedRecyclerView；
 * - 精准定位最内层 MainFeedRecyclerView（绝不误停在外层 StickyHeaderListView 上导致整页 Feed 被折叠），
 *   使用无侵入 addOnLayoutChangeListener（绝不覆盖宿主原有 OnHierarchyChangeListener），并做好 ViewHolder 复用还原；
 * - 同时处理 @id/action_bar_LinearLayout 内可能出现的悬浮快拍栏 @id/overlay_stories_tray_container；
 * - 当关闭开关且本页未曾隐藏过快拍栏时直接 O(1) 早退，避免滚动期间高频遍历视图树。
 */
class InstaStoriesGuard {

    fun syncForFeedRoot(root: ViewGroup, config: ModuleConfig) {
        val shouldHide = config.masterEnabled && config.hideStoriesTray
        val wasActive = root.getTag(HookAnchors.KEY_STORIES_ACTIVE) == true
        if (!shouldHide && !wasActive) return

        val rv = findFeedRecyclerView(root, 0)
        if (rv != null) {
            attachLayoutWatcherIfNeeded(rv)
            syncRecyclerViewChildren(rv, shouldHide)
        } else {
            syncDirectStoriesNode(root, shouldHide, 0)
        }
        syncOverlayStoriesTray(root, shouldHide, 0)

        try {
            root.setTag(HookAnchors.KEY_STORIES_ACTIVE, if (shouldHide) true else null)
        } catch (_: Throwable) {}
    }

    private fun attachLayoutWatcherIfNeeded(rv: ViewGroup) {
        if (rv.getTag(HookAnchors.KEY_STORIES_RV_WATCHED) == true) return
        try {
            rv.setTag(HookAnchors.KEY_STORIES_RV_WATCHED, true)
            rv.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val list = v as? ViewGroup ?: return@addOnLayoutChangeListener
                val cfg = HostBridgeClient.config
                val shouldHide = cfg.masterEnabled && cfg.hideStoriesTray
                syncRecyclerViewChildren(list, shouldHide)
            }
        } catch (_: Throwable) {}
    }

    private fun syncRecyclerViewChildren(rv: ViewGroup, shouldHide: Boolean) {
        for (i in 0 until rv.childCount) {
            val item = rv.getChildAt(i) ?: continue
            if (isStoriesTrayItem(item, 0)) {
                applyItemHiddenState(item, shouldHide)
            } else if (item.getTag(HookAnchors.KEY_STORIES_HIDDEN) == true) {
                // RecyclerView 复用 ViewHolder 给普通帖子条目时立即还原，防止普通帖子高度为 0
                applyItemHiddenState(item, false)
            }
        }
    }

    private fun applyItemHiddenState(item: View, hide: Boolean) {
        val wasHidden = item.getTag(HookAnchors.KEY_STORIES_HIDDEN) == true
        if (hide) {
            val lp = item.layoutParams
            if (!wasHidden && lp != null) {
                item.setTag(HookAnchors.KEY_STORIES_SAVED_HEIGHT, lp.height)
            }
            item.setTag(HookAnchors.KEY_STORIES_HIDDEN, true)
            if (lp != null && lp.height != 0) {
                lp.height = 0
                item.layoutParams = lp
            }
            if (item.visibility != View.GONE) {
                item.visibility = View.GONE
            }
        } else if (wasHidden) {
            item.setTag(HookAnchors.KEY_STORIES_HIDDEN, null)
            val savedHeight = item.getTag(HookAnchors.KEY_STORIES_SAVED_HEIGHT) as? Int
            item.setTag(HookAnchors.KEY_STORIES_SAVED_HEIGHT, null)
            val lp = item.layoutParams
            if (lp != null && savedHeight != null && lp.height != savedHeight) {
                lp.height = savedHeight
                item.layoutParams = lp
            }
            if (item.visibility != View.VISIBLE) {
                item.visibility = View.VISIBLE
            }
            try { item.requestLayout() } catch (_: Throwable) {}
        }
    }

    private fun syncOverlayStoriesTray(v: View, hide: Boolean, depth: Int) {
        if (depth > 6 || v.tag == HookAnchors.OVERLAY_TAG) return
        val id = entryNameOf(v)
        if (id == "overlay_stories_tray_container") {
            applyItemHiddenState(v, hide)
            return
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                syncOverlayStoriesTray(c, hide, depth + 1)
            }
        }
    }

    private fun syncDirectStoriesNode(v: View, hide: Boolean, depth: Int) {
        if (depth > 8 || v.tag == HookAnchors.OVERLAY_TAG) return
        val id = entryNameOf(v)
        if (id == "reels_tray_container" || id == "stories_tray_notch") {
            applyItemHiddenState(v, hide)
            return
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                syncDirectStoriesNode(c, hide, depth + 1)
            }
        }
    }

    /**
     * 精准查找首页内容列表 RecyclerView（MainFeedRecyclerView / RecyclerView）：
     * 必须穿透外层 StickyHeaderListView / SwipeRefreshLayout / RefreshableNestedScrollingParent，
     * 同时排除 Stories 自身内部的横向 @id/reels_tray_container。
     */
    private fun findFeedRecyclerView(v: View, depth: Int): ViewGroup? {
        if (depth > 8 || v.tag == HookAnchors.OVERLAY_TAG) return null
        val id = entryNameOf(v)
        if (id == "reels_tray_container") return null
        if (v is ViewGroup && isRecyclerViewClass(v.javaClass)) {
            return v
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                val hit = findFeedRecyclerView(c, depth + 1)
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun isRecyclerViewClass(cls: Class<*>): Boolean {
        var cur: Class<*>? = cls
        var guard = 0
        while (cur != null && guard < 8) {
            if (cur.name.contains("RecyclerView")) return true
            cur = cur.superclass
            guard++
        }
        return false
    }

    private fun isStoriesTrayItem(v: View, depth: Int): Boolean {
        if (depth > 5) return false
        val id = entryNameOf(v)
        if (id == "reels_tray_container" || id == "stories_tray_notch" || id == "stories_tray_separator") {
            return true
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                if (isStoriesTrayItem(c, depth + 1)) return true
            }
        }
        return false
    }

    private fun entryNameOf(view: View): String? {
        if (view.id == View.NO_ID) return null
        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Throwable) {
            null
        }
    }
}
