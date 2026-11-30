package io.github.hackwoodl.instafocus.hook

import android.view.View
import android.view.ViewGroup
import io.github.hackwoodl.instafocus.core.model.ModuleConfig

/**
 * Instagram 首页顶部 Stories 快拍栏可选屏蔽守卫（默认关闭）：
 * - 基于 v457 实装 APK 逆向验证的 @id/reels_tray_container / @id/stories_tray_notch / @id/stories_tray_separator 节点；
 * - 当开启「屏蔽首页顶部 Stories 快拍栏」时，在首页 Feed RecyclerView 内将包含 Stories 快拍栏的条目高度折叠为 0 并设为 GONE，
 *   避免 RecyclerView 顶部留下空白缝隙；关闭开关或暂停模块后立即按原高度热恢复。
 */
class InstaStoriesGuard {

    fun syncForFeedRoot(root: ViewGroup, config: ModuleConfig) {
        val shouldHide = config.masterEnabled && config.hideStoriesTray
        val rv = findFeedRecyclerView(root, 0)
        if (rv != null) {
            attachHierarchyWatcherIfNeeded(rv)
            for (i in 0 until rv.childCount) {
                val item = rv.getChildAt(i) ?: continue
                if (isStoriesTrayItem(item, 0)) {
                    applyItemHiddenState(item, shouldHide)
                }
            }
            return
        }
        // 兜底：若 Stories 容器不在 RecyclerView 内而是直接挂载在 root 下
        syncDirectStoriesNode(root, shouldHide, 0)
    }

    private fun attachHierarchyWatcherIfNeeded(rv: ViewGroup) {
        if (rv.getTag(HookAnchors.KEY_STORIES_RV_WATCHED) == true) return
        try {
            rv.setTag(HookAnchors.KEY_STORIES_RV_WATCHED, true)
            rv.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View?, child: View?) {
                    if (child == null) return
                    val cfg = HostBridgeClient.config
                    if (isStoriesTrayItem(child, 0)) {
                        applyItemHiddenState(child, cfg.masterEnabled && cfg.hideStoriesTray)
                    }
                }

                override fun onChildViewRemoved(parent: View?, child: View?) {}
            })
        } catch (_: Throwable) {}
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

    private fun findFeedRecyclerView(v: View, depth: Int): ViewGroup? {
        if (depth > 8 || v.tag == HookAnchors.OVERLAY_TAG) return null
        val cn = v.javaClass.name
        if (v is ViewGroup && (cn.contains("RecyclerView") || entryNameOf(v) == "sticky_header_list")) {
            // 排除 Stories 自身内部的横向 RecyclerView
            if (entryNameOf(v) != "reels_tray_container") {
                return v
            }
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
