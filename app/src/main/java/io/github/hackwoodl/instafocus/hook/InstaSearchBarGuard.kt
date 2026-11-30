package io.github.hackwoodl.instafocus.hook

import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.hackwoodl.instafocus.XLog
import io.github.hackwoodl.instafocus.core.logic.InstaSearchHintPolicy
import java.util.Collections
import java.util.WeakHashMap

/**
 * Instagram Explore 搜索框轮播联想词（AnimatedHintsTextLayout）轻量清理守卫：
 * - 精准 Hook com.instagram.ui.widget.edittext.AnimatedHintsTextLayout#setHints(List)；
 * - 仅针对 ExploreActionBar / @id/action_bar_search_hints_text_layout 中的轮播热搜或引导提示生效；
 * - 若原本已是干净的 "Search" / "搜索" 占位符则原样放行不做多余处理；
 * - 保存原始提示词列表，关闭开关时可即时热恢复。
 */
class InstaSearchBarGuard {

    private val trackedLayouts = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val applyingSelf = ThreadLocal<Boolean>()

    fun install(classLoader: ClassLoader) {
        val hintsCls = XposedHelpers.findClassIfExists(HookAnchors.ANIMATED_HINTS_LAYOUT_CLASS, classLoader)
            ?: return
        try {
            XposedBridge.hookAllMethods(hintsCls, "setHints", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (applyingSelf.get() == true) return
                    val layout = param.thisObject as? View ?: return
                    if (!isExploreSearchHintLayout(layout)) return

                    @Suppress("UNCHECKED_CAST")
                    val rawHints = param.args?.firstOrNull() as? List<CharSequence?> ?: return
                    synchronized(trackedLayouts) { trackedLayouts.add(layout) }

                    val cfg = HostBridgeClient.config
                    if (InstaSearchHintPolicy.shouldReplaceHintList(rawHints)) {
                        try {
                            layout.setTag(HookAnchors.KEY_SEARCH_ORIGINAL_HINTS, ArrayList(rawHints))
                        } catch (_: Throwable) {}
                    }

                    if (!InstaSearchHintPolicy.shouldCleanExploreHints(cfg)) {
                        try { layout.setTag(HookAnchors.KEY_SEARCH_CLEANED, null) } catch (_: Throwable) {}
                        return
                    }

                    if (InstaSearchHintPolicy.shouldReplaceHintList(rawHints)) {
                        val placeholder = HostBridgeClient.resolveStrings(cfg.language).searchBarPlaceholder
                        param.args[0] = listOf<CharSequence>(placeholder)
                        try { layout.setTag(HookAnchors.KEY_SEARCH_CLEANED, true) } catch (_: Throwable) {}
                    }
                }
            })
            XLog.i("已挂发现页搜索联想词 Hook: AnimatedHintsTextLayout#setHints")
        } catch (t: Throwable) {
            XLog.d("挂载 AnimatedHintsTextLayout Hook 失败（已忽略）: ${t.message}")
        }
    }

    fun syncTracked() {
        val cfg = HostBridgeClient.config
        val shouldClean = InstaSearchHintPolicy.shouldCleanExploreHints(cfg)
        val placeholder = HostBridgeClient.resolveStrings(cfg.language).searchBarPlaceholder
        val list = try {
            synchronized(trackedLayouts) { trackedLayouts.toList() }
        } catch (_: Throwable) {
            emptyList()
        }
        for (layout in list) {
            try {
                if (!layout.isAttachedToWindow) continue
                @Suppress("UNCHECKED_CAST")
                val orig = layout.getTag(HookAnchors.KEY_SEARCH_ORIGINAL_HINTS) as? List<CharSequence?>
                if (shouldClean) {
                    if (orig != null && InstaSearchHintPolicy.shouldReplaceHintList(orig)) {
                        applyHintsSafely(layout, listOf<CharSequence>(placeholder))
                        layout.setTag(HookAnchors.KEY_SEARCH_CLEANED, true)
                    }
                } else if (layout.getTag(HookAnchors.KEY_SEARCH_CLEANED) == true && orig != null) {
                    layout.setTag(HookAnchors.KEY_SEARCH_CLEANED, null)
                    applyHintsSafely(layout, orig)
                }
            } catch (_: Throwable) {}
        }
    }

    private fun applyHintsSafely(layout: View, hints: List<CharSequence?>) {
        applyingSelf.set(true)
        try {
            XposedHelpers.callMethod(layout, "setHints", hints)
        } catch (_: Throwable) {
        } finally {
            applyingSelf.set(false)
        }
    }

    private fun isExploreSearchHintLayout(view: View): Boolean {
        if (InstaSearchHintPolicy.isExploreSearchHintViewId(entryNameOf(view))) {
            return true
        }
        var cur: Any? = view.parent
        var guard = 0
        while (cur is View && guard < 8) {
            guard++
            if (cur.javaClass.name == HookAnchors.EXPLORE_ACTION_BAR_CLASS) return true
            val idName = entryNameOf(cur)
            if (idName == "explore_action_bar" || idName == "explore_action_bar_container") return true
            cur = cur.parent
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
