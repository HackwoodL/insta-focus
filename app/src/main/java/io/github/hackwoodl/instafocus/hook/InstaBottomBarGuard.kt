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
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Instagram v457 底部导航栏（@id/tab_bar）精简与焦点追踪守卫：
 * - 基于实装 APK 逆向核验的真实资源 ID（@id/feed_tab / @id/search_tab / @id/clips_tab / @id/creation_tab / @id/share_tab / @id/direct_tab / @id/profile_tab / @id/news_tab）；
 * - 按需隐藏底部 Reels 与「+」发帖按钮，永远保留首页、搜索、私信、个人主页与通知，关闭开关后热恢复；
 * - 动态识别 MainTabController（通过唯一签名组合 (IgTab, IgTab, Integer)->void、()->IgTab、public (IgTab, String, boolean)->void，零硬编码 X.0xxx）：
 *   1. 精准挂接 MainTabController#onTabChanged(oldTab, newTab, reason)，不误挂 popBackStack 方法；
 *   2. 实时读取当前真实激活 Tab；
 *   3. 隐藏当前所在 Tab 时先点击 @id/feed_tab（含内部可点子视图），若未切回则回退调用 MainTabController#setTab(FEED, null, false) 保证 100% 切回首页；
 * - 不单独挂 Activity#onResume 或调用 refreshConfigIfNeeded()，由 InstaFeedGuard 单一入口统一驱动热同步。
 */
class InstaBottomBarGuard {

    var onTabSelectionChanged: ((BottomTabKind) -> Unit)? = null
    var isCurrentlyOnReelsSurface: (() -> Boolean)? = null

    @Volatile private var cachedActivityRef: WeakReference<Activity>? = null
    @Volatile private var cachedTabBarRef: WeakReference<ViewGroup>? = null
    @Volatile private var igTabEnumClass: Class<*>? = null
    @Volatile private var igTabFeedConst: Any? = null

    @Volatile private var controllerFieldOnActivity: Field? = null
    @Volatile private var controllerGetterOnActivity: Method? = null
    @Volatile private var controllerGetCurrentTabMethod: Method? = null
    @Volatile private var controllerSetTabMethod: Method? = null
    @Volatile private var lastObservedTabKind: BottomTabKind? = null

    fun install(classLoader: ClassLoader) {
        val mainActCls = XposedHelpers.findClassIfExists(HookAnchors.MAIN_ACTIVITY_CLASS, classLoader) ?: return
        try {
            val discoveredEnum = discoverIgTabEnum(mainActCls) ?: return
            igTabEnumClass = discoveredEnum
            igTabFeedConst = discoveredEnum.enumConstants?.firstOrNull {
                (it as? Enum<*>)?.name.equals("FEED", ignoreCase = true)
            }

            val discovered = discoverMainTabController(mainActCls, discoveredEnum)
            if (discovered != null) {
                controllerFieldOnActivity = discovered.fieldOnActivity
                controllerGetterOnActivity = discovered.getterOnActivity
                controllerGetCurrentTabMethod = discovered.getCurrentTabMethod
                controllerSetTabMethod = discovered.setTabMethod

                XposedBridge.hookMethod(discovered.onTabChangedMethod, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val newTab = param.args?.getOrNull(1) as? Enum<*> ?: return
                            val kind = InstaBottomBarMatcher.classifyTab(
                                entryName = null,
                                contentDesc = null,
                                tabEnumName = newTab.name
                            )
                            if (kind != BottomTabKind.OTHER) {
                                lastObservedTabKind = kind
                                onTabSelectionChanged?.invoke(kind)
                            }
                        } catch (_: Throwable) {}
                    }
                })
                XLog.i("已动态识别 MainTabController=${discovered.controllerClass.name} (IgTab=${discoveredEnum.name}) 并挂接 onTabChanged")
            } else {
                XLog.d("未匹配到 MainTabController 签名，将使用底栏选中态与 Fragment 生命周期兜底")
            }
        } catch (t: Throwable) {
            XLog.d("动态挂接 MainTabController 监听失败（将由底栏与 Fragment 兜底）: ${t.message}")
        }
    }

    fun syncForActivity(activity: Activity?) {
        val act = activity ?: return
        if (act.isDestroyed || act.isFinishing) return
        if (!InstaFeedMatcher.isMainHostActivityName(act.javaClass.name)) return

        cachedActivityRef = WeakReference(act)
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
        val act = activity ?: cachedActivityRef?.get()
        if (act != null) {
            readCurrentTabFromController(act)?.let { return it }
        }
        val bar = cachedTabBarRef?.get()?.takeIf { it.isAttachedToWindow }
            ?: act?.let { resolveTabBar(it) }
        if (bar != null) {
            for (i in 0 until bar.childCount) {
                val child = bar.getChildAt(i) ?: continue
                if (child.isSelected) {
                    val kind = classifyTabView(child)
                    if (kind != BottomTabKind.OTHER) return kind
                }
            }
        }
        return lastObservedTabKind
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
        val currentTabKind = getSelectedTabKind(activity)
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
                    currentTabKind == kind ||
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
                    if (getSelectedTabKind(activity) == BottomTabKind.HOME) return@Runnable
                    var switched = false
                    val targetHome = homeTabView
                    if (targetHome != null && !targetHome.isSelected) {
                        switched = triggerTabClick(targetHome)
                    }
                    if (!switched || getSelectedTabKind(activity) != BottomTabKind.HOME) {
                        invokeControllerSwitchToHome(activity)
                    }
                    lastObservedTabKind = BottomTabKind.HOME
                    onTabSelectionChanged?.invoke(BottomTabKind.HOME)
                    XLog.i("当前选中的底栏入口已被隐藏，已自动切回首页")
                } catch (t: Throwable) {
                    XLog.d("切回首页 Tab 失败，尝试控制器回退: ${t.message}")
                    invokeControllerSwitchToHome(activity)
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

    private fun triggerTabClick(tabView: View): Boolean {
        if (tabView.hasOnClickListeners() && tabView.performClick()) return true
        if (tabView is ViewGroup) {
            for (i in 0 until tabView.childCount) {
                val c = tabView.getChildAt(i) ?: continue
                if (c.visibility == View.VISIBLE && c.hasOnClickListeners() && c.performClick()) {
                    return true
                }
            }
        }
        return tabView.performClick()
    }

    private fun resolveControllerInstance(activity: Activity): Any? {
        try {
            controllerFieldOnActivity?.let { f ->
                f.isAccessible = true
                val v = f.get(activity)
                if (v != null) return v
            }
        } catch (_: Throwable) {}
        try {
            controllerGetterOnActivity?.let { g ->
                g.isAccessible = true
                return g.invoke(activity)
            }
        } catch (_: Throwable) {}
        return null
    }

    private fun readCurrentTabFromController(activity: Activity): BottomTabKind? {
        val getCur = controllerGetCurrentTabMethod ?: return null
        val ctrl = resolveControllerInstance(activity) ?: return null
        return try {
            getCur.isAccessible = true
            val tabEnum = getCur.invoke(ctrl) as? Enum<*> ?: return null
            val kind = InstaBottomBarMatcher.classifyTab(null, null, tabEnum.name)
            kind.takeIf { it != BottomTabKind.OTHER }
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeControllerSwitchToHome(activity: Activity): Boolean {
        val setTab = controllerSetTabMethod ?: return false
        val feedConst = igTabFeedConst ?: return false
        val ctrl = resolveControllerInstance(activity) ?: return false
        return try {
            setTab.isAccessible = true
            setTab.invoke(ctrl, feedConst, null, false)
            true
        } catch (_: Throwable) {
            false
        }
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

    private data class DiscoveredTabController(
        val controllerClass: Class<*>,
        val fieldOnActivity: Field?,
        val getterOnActivity: Method?,
        val onTabChangedMethod: Method,
        val getCurrentTabMethod: Method?,
        val setTabMethod: Method?
    )

    private fun discoverMainTabController(mainActCls: Class<*>, igTabEnum: Class<*>): DiscoveredTabController? {
        val candidateTypes = LinkedHashMap<Class<*>, Pair<Field?, Method?>>()
        for (f in mainActCls.declaredFields) {
            val t = f.type
            if (t.isPrimitive || t.isEnum || t.name.startsWith("java.") || t.name.startsWith("android.")) continue
            candidateTypes.putIfAbsent(t, f to null)
        }
        for (m in mainActCls.declaredMethods) {
            if (m.parameterTypes.isNotEmpty() || Modifier.isStatic(m.modifiers)) continue
            val t = m.returnType
            if (t.isPrimitive || t.isEnum || t.name.startsWith("java.") || t.name.startsWith("android.")) continue
            val existing = candidateTypes[t]
            candidateTypes[t] = (existing?.first) to m
        }

        for ((cls, accessor) in candidateTypes) {
            var onTabChanged: Method? = null
            var getCurrentTab: Method? = null
            var setTab: Method? = null
            for (m in cls.declaredMethods) {
                val mods = m.modifiers
                if (Modifier.isStatic(mods) || Modifier.isAbstract(mods) || m.isSynthetic || m.isBridge) continue
                val p = m.parameterTypes
                if (p.size == 3 &&
                    p[0] == igTabEnum &&
                    p[1] == igTabEnum &&
                    (p[2] == Integer::class.java || p[2] == Int::class.javaPrimitiveType) &&
                    m.returnType == Void.TYPE
                ) {
                    onTabChanged = m
                } else if (p.isEmpty() && m.returnType == igTabEnum && Modifier.isPublic(mods)) {
                    if (getCurrentTab == null) getCurrentTab = m
                } else if (p.size == 3 &&
                    p[0] == igTabEnum &&
                    p[1] == String::class.java &&
                    p[2] == Boolean::class.javaPrimitiveType &&
                    m.returnType == Void.TYPE &&
                    Modifier.isPublic(mods)
                ) {
                    if (setTab == null) setTab = m
                }
            }
            if (onTabChanged != null) {
                return DiscoveredTabController(
                    controllerClass = cls,
                    fieldOnActivity = accessor.first,
                    getterOnActivity = accessor.second,
                    onTabChangedMethod = onTabChanged,
                    getCurrentTabMethod = getCurrentTab,
                    setTabMethod = setTab
                )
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
