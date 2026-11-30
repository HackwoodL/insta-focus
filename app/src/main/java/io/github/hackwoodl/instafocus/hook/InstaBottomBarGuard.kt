package io.github.hackwoodl.instafocus.hook

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.hackwoodl.instafocus.XLog
import io.github.hackwoodl.instafocus.core.logic.BottomTabKind
import io.github.hackwoodl.instafocus.core.logic.InstaBottomBarMatcher
import io.github.hackwoodl.instafocus.core.logic.InstaFeedMatcher
import io.github.hackwoodl.instafocus.core.model.ModuleConfig
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Instagram v457 底部导航栏（@id/tab_bar）精简与焦点追踪守卫：
 * - 基于实装 APK 逆向核验的真实资源 ID（@id/feed_tab / @id/search_tab / @id/clips_tab / @id/creation_tab / @id/share_tab / @id/direct_tab / @id/profile_tab / @id/news_tab）；
 * - 按需隐藏底部 Reels 与「+」发帖按钮，永远保留首页、搜索、私信、个人主页与通知，关闭开关后热恢复；
 * - 若隐藏了当前正处于选中状态的 Tab，自动点击 @id/feed_tab 切回首页，避免停留在已隐藏的入口；
 * - 运行时动态识别 InstagramMainActivity 的 IgTab 枚举切换方法（不硬编码 X.0xxx），实时通知 InstaFeedGuard；
 * - 不单独挂 Activity#onResume 或调用 refreshConfigIfNeeded()，由 InstaFeedGuard 单一入口统一驱动热同步。
 */
class InstaBottomBarGuard {

    var onTabSelectionChanged: ((BottomTabKind) -> Unit)? = null
    var isCurrentlyOnReelsSurface: (() -> Boolean)? = null

    @Volatile private var cachedActivityRef: WeakReference<Activity>? = null
    @Volatile private var cachedTabBarRef: WeakReference<ViewGroup>? = null
    @Volatile private var igTabEnumClass: Class<*>? = null
    @Volatile private var igTabFeedConst: Any? = null
    @Volatile private var switchTabMethod: Method? = null

    fun install(classLoader: ClassLoader) {
        val mainActCls = XposedHelpers.findClassIfExists(HookAnchors.MAIN_ACTIVITY_CLASS, classLoader) ?: return
        try {
            val discoveredEnum = discoverIgTabEnum(mainActCls) ?: return
            igTabEnumClass = discoveredEnum
            igTabFeedConst = discoveredEnum.enumConstants?.firstOrNull {
                (it as? Enum<*>)?.name.equals("FEED", ignoreCase = true)
            }

            var hookedCount = 0
            for (m in mainActCls.declaredMethods) {
                val mods = m.modifiers
                if (Modifier.isStatic(mods) || Modifier.isAbstract(mods) || m.isSynthetic || m.isBridge) continue
                val params = m.parameterTypes
                if (params.size == 1 && params[0] == discoveredEnum && m.returnType == Void.TYPE) {
                    // 优先记住一个公有切换方法作备用回退
                    if (Modifier.isPublic(mods) && switchTabMethod == null) {
                        switchTabMethod = m
                    }
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            try {
                                val tabEnum = param.args?.firstOrNull() as? Enum<*> ?: return
                                val kind = InstaBottomBarMatcher.classifyTab(
                                    entryName = null,
                                    contentDesc = null,
                                    tabEnumName = tabEnum.name
                                )
                                if (kind != BottomTabKind.OTHER) {
                                    onTabSelectionChanged?.invoke(kind)
                                }
                            } catch (_: Throwable) {}
                        }
                    })
                    hookedCount++
                }
            }
            XLog.i("已动态识别 IgTab=${discoveredEnum.name} 并挂接 $hookedCount 个底栏切换方法")
        } catch (t: Throwable) {
            XLog.d("动态挂接 IgTab 切换监听失败（将由 Fragment 生命周期兜底）: ${t.message}")
        }
    }

    fun syncForActivity(activity: Activity?) {
        val act = activity ?: return
        if (act.isDestroyed || act.isFinishing) return
        if (!InstaFeedMatcher.isMainHostActivityName(act.javaClass.name)) return

        val tabBar = resolveTabBar(act) ?: return
        attachGuardListenerIfNeeded(tabBar)
        applyToTabBar(act, tabBar, HostBridgeClient.config)
    }

    fun syncTracked() {
        val act = cachedActivityRef?.get()
        val bar = cachedTabBarRef?.get()
        if (act != null && !act.isDestroyed && !act.isFinishing && bar != null && bar.isAttachedToWindow) {
            applyToTabBar(act, bar, HostBridgeClient.config)
            return
        }
        syncForActivity(act)
    }

    fun getSelectedTabKind(activity: Activity? = null): BottomTabKind? {
        val bar = cachedTabBarRef?.get()?.takeIf { it.isAttachedToWindow }
            ?: activity?.let { resolveTabBar(it) }
            ?: return null
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i) ?: continue
            if (child.isSelected) {
                val kind = classifyTabView(child)
                if (kind != BottomTabKind.OTHER) return kind
            }
        }
        return null
    }

    /** 返回当前可见底栏 @id/tab_bar 在屏幕中的顶部 Y 坐标，供遮罩避让底栏并做光学居中。 */
    fun getVisibleBottomNavTopOnScreen(): Int? {
        val bar = cachedTabBarRef?.get()?.takeIf {
            it.isAttachedToWindow && it.visibility == View.VISIBLE && it.height > 0
        } ?: return null
        return try {
            val loc = IntArray(2)
            bar.getLocationOnScreen(loc)
            if (loc[1] > 0) loc[1] else null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 判断当前底栏背景是否为明确的不透明浅色（白底）。
     * Instagram Reels Tab 会把 @id/tab_bar 设为透明或纯黑并配白色图标；
     * 返回 true 仅当底栏有高透明度以上的浅色实底，false 表示深色实底，null 表示透明/未知。
     */
    fun isTabBarOpaqueLight(): Boolean? {
        val bar = cachedTabBarRef?.get()?.takeIf { it.isAttachedToWindow } ?: return null
        return try {
            val bg = bar.background as? ColorDrawable ?: return null
            if (Color.alpha(bg.color) < 160) return null
            val lum = (0.299 * Color.red(bg.color) + 0.587 * Color.green(bg.color) + 0.114 * Color.blue(bg.color)) / 255.0
            lum >= 0.45
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveTabBar(activity: Activity): ViewGroup? {
        val cachedAct = cachedActivityRef?.get()
        val cachedBar = cachedTabBarRef?.get()
        if (cachedAct === activity && cachedBar != null && cachedBar.isAttachedToWindow) {
            return cachedBar
        }
        val decor = try {
            activity.window?.decorView as? ViewGroup
        } catch (_: Throwable) {
            null
        } ?: return null

        val found = findTabBarInTree(decor, 0) ?: return null
        cachedActivityRef = WeakReference(activity)
        cachedTabBarRef = WeakReference(found)
        return found
    }

    private fun findTabBarInTree(vg: ViewGroup, depth: Int): ViewGroup? {
        if (depth > HookAnchors.MAX_TREE_DEPTH) return null
        val idName = entryNameOf(vg)
        if (InstaBottomBarMatcher.isBottomBarContainerId(idName) && vg.childCount >= 2) {
            return vg
        }
        for (i in 0 until vg.childCount) {
            val child = vg.getChildAt(i) as? ViewGroup ?: continue
            val hit = findTabBarInTree(child, depth + 1)
            if (hit != null) return hit
        }
        return null
    }

    private fun attachGuardListenerIfNeeded(tabBar: ViewGroup) {
        if (tabBar.getTag(HookAnchors.KEY_BOTTOM_BAR_GUARDED) == true) return
        try {
            tabBar.setTag(HookAnchors.KEY_BOTTOM_BAR_GUARDED, true)
            tabBar.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val bar = v as? ViewGroup ?: return@addOnLayoutChangeListener
                val act = cachedActivityRef?.get() ?: return@addOnLayoutChangeListener
                applyToTabBar(act, bar, HostBridgeClient.config)
            }
        } catch (_: Throwable) {}
    }

    private fun applyToTabBar(activity: Activity, tabBar: ViewGroup, config: ModuleConfig) {
        var homeTabView: View? = null
        var anyChanged = false
        var hidingCurrentTab = false
        val kinds = ArrayList<BottomTabKind>(tabBar.childCount)

        for (i in 0 until tabBar.childCount) {
            val child = tabBar.getChildAt(i) ?: continue
            val kind = classifyTabView(child)
            kinds.add(kind)
            if (kind == BottomTabKind.HOME) {
                homeTabView = child
            }
        }

        for (i in 0 until tabBar.childCount) {
            val child = tabBar.getChildAt(i) ?: continue
            val kind = kinds.getOrElse(i) { BottomTabKind.OTHER }
            val wasHiddenByModule = child.getTag(HookAnchors.KEY_HIDDEN_BY_MODULE) == true

            val shouldHide = InstaBottomBarMatcher.shouldHideTab(kind, config)
            if (shouldHide) {
                val selectedNow = child.isSelected ||
                    (kind == BottomTabKind.REELS && isCurrentlyOnReelsSurface?.invoke() == true)
                if (selectedNow) {
                    hidingCurrentTab = true
                }
                if (child.visibility != View.GONE) {
                    child.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, true)
                    child.visibility = View.GONE
                    anyChanged = true
                } else if (!wasHiddenByModule) {
                    child.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, true)
                }
                if (child.isClickable) child.isClickable = false
                if (child.isEnabled) child.isEnabled = false
            } else if (wasHiddenByModule) {
                child.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, null)
                if (child.visibility != View.VISIBLE) {
                    child.visibility = View.VISIBLE
                    anyChanged = true
                }
                if (!child.isClickable) child.isClickable = true
                if (!child.isEnabled) child.isEnabled = true
            }
        }

        if (hidingCurrentTab) {
            val switchAction = Runnable {
                try {
                    val targetHome = homeTabView
                    if (targetHome != null && !targetHome.isSelected) {
                        val clicked = targetHome.performClick()
                        if (!clicked) {
                            targetHome.callOnClick()
                        }
                        onTabSelectionChanged?.invoke(BottomTabKind.HOME)
                        XLog.i("当前选中的底栏入口已被隐藏，已自动切回首页")
                    } else if (targetHome == null) {
                        invokeFallbackSwitchToHome(activity)
                    }
                } catch (t: Throwable) {
                    XLog.d("切回首页 Tab 失败，尝试回退切换: ${t.message}")
                    invokeFallbackSwitchToHome(activity)
                }
            }
            if (tabBar.isInLayout) {
                tabBar.post(switchAction)
            } else {
                switchAction.run()
            }
        }

        if (anyChanged) {
            try {
                tabBar.requestLayout()
            } catch (_: Throwable) {}
            if (config.diagnosticEnabled) {
                XLog.i("底栏状态已更新 kinds=$kinds hideReels=${config.hideReelsTab} hideCreate=${config.hideCreateTab}")
            }
        }
    }

    private fun invokeFallbackSwitchToHome(activity: Activity) {
        val method = switchTabMethod ?: return
        val feedConst = igTabFeedConst ?: return
        try {
            method.isAccessible = true
            method.invoke(activity, feedConst)
            onTabSelectionChanged?.invoke(BottomTabKind.HOME)
        } catch (_: Throwable) {}
    }

    private fun classifyTabView(view: View): BottomTabKind {
        var kind = InstaBottomBarMatcher.classifyTab(
            entryName = entryNameOf(view),
            contentDesc = view.contentDescription?.toString()
        )
        if (kind == BottomTabKind.OTHER && view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val c = view.getChildAt(i) ?: continue
                val ck = InstaBottomBarMatcher.classifyTab(
                    entryName = entryNameOf(c),
                    contentDesc = c.contentDescription?.toString()
                )
                if (ck != BottomTabKind.OTHER) {
                    kind = ck
                    break
                }
            }
        }
        if (kind == BottomTabKind.OTHER) {
            kind = (view.getTag(HookAnchors.KEY_TAB_KIND) as? BottomTabKind) ?: BottomTabKind.OTHER
        } else {
            try { view.setTag(HookAnchors.KEY_TAB_KIND, kind) } catch (_: Throwable) {}
        }
        return kind
    }

    private fun discoverIgTabEnum(mainActCls: Class<*>): Class<*>? {
        val candidates = LinkedHashSet<Class<*>>()
        for (f in mainActCls.declaredFields) {
            if (f.type.isEnum) candidates.add(f.type)
        }
        for (m in mainActCls.declaredMethods) {
            if (m.parameterTypes.size == 1 && m.parameterTypes[0].isEnum) {
                candidates.add(m.parameterTypes[0])
            }
        }
        for (cls in candidates) {
            val constNames = cls.enumConstants?.mapNotNull { (it as? Enum<*>)?.name }?.toSet() ?: continue
            if ("FEED" in constNames && "CLIPS" in constNames && "SEARCH" in constNames) {
                return cls
            }
        }
        return null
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
