package io.github.hackwoodl.instafocus.hook

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.hackwoodl.instafocus.XLog
import io.github.hackwoodl.instafocus.core.logic.BottomTabKind
import io.github.hackwoodl.instafocus.core.logic.DisciplineEngine
import io.github.hackwoodl.instafocus.core.logic.InstaBottomBarMatcher
import io.github.hackwoodl.instafocus.core.logic.InstaFeedMatcher
import io.github.hackwoodl.instafocus.core.logic.TimeFormatter
import io.github.hackwoodl.instafocus.core.model.BlockReason
import io.github.hackwoodl.instafocus.core.model.FloatingPillMode
import io.github.hackwoodl.instafocus.core.model.GateDecision
import io.github.hackwoodl.instafocus.core.model.ModuleConfig
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Instagram 核心信息流与统一热同步协调守卫：
 * - 单一配置热同步入口：全进程仅此处挂 Activity#onStart / onResume 并调用 HostBridgeClient.refreshConfigIfNeeded()，
 *   同步驱动遮罩、静音、底栏精简、发现页搜索词清理与首页 Stories 屏蔽，杜绝多 Hook 互吞 configVersion；
 * - 精准屏蔽三大被动刷流入口：首页 Feed（MainFeedFragment）、Reels 短视频流（ClipsTabFragment）、发现页瀑布流（ExploreFragment）；
 * - 硬件级保留 Explore 顶部搜索框（ExploreActionBar / SearchEditText）、首页顶部通知与私信栏（MainFeedActionBar）、以及底部导航栏；
 * - 结合 SwipeNavigationContainer（左滑 DM / 右滑相机）、MainTabController 与存活 Fragment 状态实时解析前台页面，
 *   保证从 DM/搜索/ModalActivity 往返切换时静音与恢复 100% 精准无漏音。
 */
class InstaFeedGuard(
    private val audioSilencer: InstaAudioSilencer,
    private val bottomBarGuard: InstaBottomBarGuard,
    private val searchBarGuard: InstaSearchBarGuard,
    private val storiesGuard: InstaStoriesGuard
) {

    private val feedRoots = Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())
    private val trackedFeedFragments = WeakHashMap<Any, InstaFeedMatcher.FeedSurface>()
    private val trackedExcludedFragments = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val reminderCallbacks = ArrayList<Runnable>()
    private val redexNameCache = ConcurrentHashMap<Class<*>, String>()

    @Volatile private var mainActivityRef: WeakReference<Activity>? = null
    @Volatile private var swipeContainerRef: WeakReference<View>? = null
    @Volatile private var isMainActivityForeground: Boolean = false
    @Volatile private var activeBlockedSurface: InstaFeedMatcher.FeedSurface? = null
    @Volatile private var scheduledForBrowseUntil = 0L
    @Volatile private var lastAppliedConfigVersion = -1L
    @Volatile private var swipeSettleCheckIndex = 0

    private val overlayRenderer: InstaOverlayRenderer by lazy {
        InstaOverlayRenderer(
            evaluateCurrentGate = { evaluateNow() },
            onStartBrowseRequested = { minutes, ctx -> startBrowseSession(minutes, ctx) },
            onEndBrowseEarlyRequested = { ctx -> endBrowseEarly(ctx) },
            getBottomNavTopOnScreen = { bottomBarGuard.getVisibleBottomNavTopOnScreen() },
            isTabBarOpaqueLight = { bottomBarGuard.isTabBarOpaqueLight() },
            findTopProtectedBar = { root, surface -> findTopProtectedBar(root, surface) }
        )
    }

    private val reblackRunnable = Runnable { settleAndRelock(endedEarly = false) }

    private val swipeSettleSyncRunnable: Runnable = object : Runnable {
        override fun run() {
            val act = mainActivityRef?.get()
            syncForegroundSurfaceAndAudio(act, forceAudio = true)
            val completedIndex = swipeSettleCheckIndex
            val pos = swipeContainerRef?.get()
                ?.takeIf { it.isAttachedToWindow }
                ?.let { readSwipePosition(it) }
            val nextDelay = nextSwipeSettleDelayMs(
                completedCheckIndex = completedIndex,
                position = pos,
                isForeground = isMainActivityForeground
            )
            if (nextDelay != null) {
                swipeSettleCheckIndex = completedIndex + 1
                mainHandler.postDelayed(this, nextDelay)
            } else {
                swipeSettleCheckIndex = 0
            }
        }
    }

    private val pillTickerRunnable = object : Runnable {
        override fun run() {
            val cfg = HostBridgeClient.config
            if (!cfg.masterEnabled || cfg.permanentBlockMode) {
                cancelScheduledTimers()
                overlayRenderer.removeFloatingPill()
                return
            }
            val nowWall = System.currentTimeMillis()
            val nowMono = SystemClock.elapsedRealtime()
            val left = DisciplineEngine.browseRemainingMs(HostBridgeClient.timerSnapshot, nowWall, nowMono)
            if (left <= 0L) {
                settleAndRelock(endedEarly = false)
                return
            }
            val inLastMinute = left <= ModuleConfig.LAST_MINUTE_PILL_SECONDS * 1000L
            val inFinalWarning = left <= ModuleConfig.FINAL_WARNING_SECONDS * 1000L
            val shouldShowPill = isMainActivityForeground && when (cfg.floatingPillMode) {
                FloatingPillMode.ALWAYS -> true
                FloatingPillMode.LAST_MINUTE -> inLastMinute
                FloatingPillMode.OFF -> false
            }
            if (shouldShowPill) {
                overlayRenderer.showOrUpdateFloatingPill(
                    activity = mainActivityRef?.get(),
                    remainingMs = left,
                    isFinalCountdown = inFinalWarning
                )
            } else {
                overlayRenderer.removeFloatingPill()
            }
            val nextDelay = if (shouldShowPill || left <= (ModuleConfig.LAST_MINUTE_PILL_SECONDS + 5) * 1000L) 1000L else 5000L
            mainHandler.postDelayed(this, nextDelay)
        }
    }

    fun install(classLoader: ClassLoader) {
        installActivityFocusHook()
        installSwipeNavigationHook(classLoader)
        installFragmentHooks(classLoader)
    }

    fun isReelsSurfaceForeground(): Boolean =
        isMainActivityForeground && activeBlockedSurface == InstaFeedMatcher.FeedSurface.REELS_TAB

    /** 由 InstaBottomBarGuard 在 MainTabController#onTabChanged 时触发 */
    fun onBottomTabChanged(kind: BottomTabKind) {
        if (InstaBottomBarMatcher.isAlwaysUnmutedTab(kind)) {
            activeBlockedSurface = null
            audioSilencer.setMuted(false, force = true)
            return
        }
        val changed = HostBridgeClient.refreshConfigIfNeeded()
        applyForceLockIfRequested()
        settleIfExpiredUnsettled()

        val act = mainActivityRef?.get()
        // 立刻基于当前存活 Fragment 与目标 Tab 解析前台页面（Search Tab 上若已打开 SERP/Typeahead 会准确返回 null 放行声音）
        activeBlockedSurface = resolveForegroundSurface(act, overrideTabKind = kind)
        val needsSync = changed || HostBridgeClient.config.configVersion != lastAppliedConfigVersion
        refreshAllTrackedRoots(forceMuteCheck = true)
        if (needsSync) {
            bottomBarGuard.syncTracked()
            searchBarGuard.syncTracked()
        }
        // FragmentTransaction 在 onTabChanged 之后完成 hide/show，下一帧再确认一次前台状态
        mainHandler.post {
            syncForegroundSurfaceAndAudio(mainActivityRef?.get(), forceAudio = true)
        }
    }

    private fun installActivityFocusHook() {
        try {
            XposedBridge.hookAllMethods(Activity::class.java, "onStart", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val act = param.thisObject as? Activity ?: return
                        if (!InstaFeedMatcher.isMainHostActivityName(act.javaClass.name)) {
                            activeBlockedSurface = null
                            audioSilencer.setMuted(false, force = true)
                            overlayRenderer.removeFloatingPill()
                        }
                    } catch (_: Throwable) {}
                }
            })
            XposedBridge.hookAllMethods(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val act = param.thisObject as? Activity ?: return
                        HostBridgeClient.attachContext(act)
                        val isMain = InstaFeedMatcher.isMainHostActivityName(act.javaClass.name)
                        isMainActivityForeground = isMain
                        if (!isMain) {
                            mainHandler.removeCallbacks(swipeSettleSyncRunnable)
                            swipeSettleCheckIndex = 0
                            activeBlockedSurface = null
                            audioSilencer.setMuted(false, force = true)
                            overlayRenderer.removeFloatingPill()
                            HostBridgeClient.refreshConfigIfNeeded()
                            return
                        }
                        mainActivityRef = WeakReference(act)
                        // 单一统一热同步入口：切回 InstagramMainActivity 立刻同步全部配置
                        HostBridgeClient.refreshConfigIfNeeded(bypassThrottle = true)
                        HostBridgeClient.reportHeartbeatIfNeeded()
                        applyForceLockIfRequested()
                        settleIfExpiredUnsettled()
                        bottomBarGuard.syncForActivity(act)
                        searchBarGuard.syncTracked()
                        // 必须在 refreshAllTrackedRoots 之前恢复 activeBlockedSurface，避免从 ModalActivity 返回 Reels/首页时瞬间漏音
                        activeBlockedSurface = resolveForegroundSurface(act)
                        refreshAllTrackedRoots(forceMuteCheck = true)
                        act.window?.decorView?.post {
                            bottomBarGuard.syncForActivity(act)
                            searchBarGuard.syncTracked()
                            syncForegroundSurfaceAndAudio(act, forceAudio = true)
                        }
                    } catch (t: Throwable) {
                        XLog.e("Activity#onResume 焦点同步异常（已忽略）", t)
                    }
                }
            })
            XLog.i("已挂 Activity 焦点门控 Hook: Activity#onStart / onResume")
        } catch (t: Throwable) {
            XLog.e("挂载 Activity 焦点 Hook 失败", t)
        }
    }

    /**
     * 监听 InstagramMainActivity 内 SwipeNavigationContainer（左滑 DM / 右滑相机 / 滑回首页）：
     * - 向 DM 或相机滑动超过阈值立即解除静音，确保 DM 视频与语音立刻正常出声；
     * - 滑回中心主 Tab 面板并停止弹簧动画后立即重新同步前台静音状态，防止首页回流漏音。
     */
    private fun installSwipeNavigationHook(classLoader: ClassLoader) {
        val swipeCls = XposedHelpers.findClassIfExists(HookAnchors.SWIPE_NAV_CONTAINER_CLASS, classLoader) ?: return
        try {
            XposedBridge.hookAllMethods(swipeCls, "onAttachedToWindow", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val v = param.thisObject as? View ?: return
                    swipeContainerRef = WeakReference(v)
                }
            })
            XposedBridge.hookAllMethods(swipeCls, "setPosition", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val v = param.thisObject as? View ?: return
                        swipeContainerRef = WeakReference(v)
                        onSwipeContainerActivity(v, scheduleSettle = true)
                    } catch (_: Throwable) {}
                }
            })
            XposedBridge.hookAllMethods(swipeCls, "onTouchEvent", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val v = param.thisObject as? View ?: return
                        swipeContainerRef = WeakReference(v)
                        val ev = param.args?.firstOrNull() as? MotionEvent ?: return
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_MOVE -> onSwipeContainerActivity(v, scheduleSettle = false)
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onSwipeContainerActivity(v, scheduleSettle = true)
                        }
                    } catch (_: Throwable) {}
                }
            })
            XposedBridge.hookAllMethods(swipeCls, "onStopNestedScroll", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        val v = param.thisObject as? View ?: return
                        swipeContainerRef = WeakReference(v)
                        onSwipeContainerActivity(v, scheduleSettle = true)
                    } catch (_: Throwable) {}
                }
            })
            XLog.i("已挂横向滑动容器 Hook: SwipeNavigationContainer（精准覆盖左滑 DM 与滑回首页）")
        } catch (t: Throwable) {
            XLog.d("挂载 SwipeNavigationContainer Hook 失败（已忽略）: ${t.message}")
        }
    }

    private fun onSwipeContainerActivity(swipeView: View, scheduleSettle: Boolean) {
        val pos = readSwipePosition(swipeView)
        if (pos != null && abs(pos) >= SWIPE_OFF_CENTER_THRESHOLD) {
            if (activeBlockedSurface != null || audioSilencer.muted) {
                activeBlockedSurface = null
                audioSilencer.setMuted(false, force = true)
            }
        }
        if (scheduleSettle) {
            mainHandler.removeCallbacks(swipeSettleSyncRunnable)
            swipeSettleCheckIndex = 0
            mainHandler.postDelayed(swipeSettleSyncRunnable, SWIPE_SETTLE_FIRST_DELAY_MS)
        }
    }

    private fun installFragmentHooks(classLoader: ClassLoader) {
        for (clazzName in HookAnchors.FRAGMENT_BASE_CLASSES) {
            val fragClass = XposedHelpers.findClassIfExists(clazzName, classLoader) ?: continue

            // 优先挂 performViewCreated / performResume（在子类整个 onViewCreated / onResume 执行完毕后触发，
            // 此时 ExploreActionBar、MainFeedActionBar 与 RecyclerView 已完成 ViewStub 填充）；若不存在则回退到 onViewCreated / onResume。
            val viewCreatedMethod = if (hasZeroArgMethod(fragClass, "performViewCreated")) "performViewCreated" else "onViewCreated"
            val resumeMethod = if (hasZeroArgMethod(fragClass, "performResume")) "performResume" else "onResume"
            val pauseMethod = if (hasZeroArgMethod(fragClass, "performPause")) "performPause" else "onPause"
            val destroyViewMethod = if (hasZeroArgMethod(fragClass, "performDestroyView")) "performDestroyView" else "onDestroyView"

            for ((methodName, eventTag) in listOf(
                viewCreatedMethod to "viewCreated",
                resumeMethod to "resume"
            )) {
                try {
                    XposedBridge.hookAllMethods(fragClass, methodName, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            try {
                                onFragmentLifecycle(param.thisObject, eventTag)
                            } catch (t: Throwable) {
                                XLog.e("Fragment 回调异常（已忽略）", t)
                            }
                        }
                    })
                    XLog.i("已挂 Fragment Hook: $clazzName#$methodName")
                } catch (t: Throwable) {
                    XLog.e("挂载 $clazzName#$methodName 失败", t)
                }
            }

            for (exitMethod in listOf(pauseMethod, destroyViewMethod)) {
                try {
                    XposedBridge.hookAllMethods(fragClass, exitMethod, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            try {
                                onFragmentPausedOrDestroyed(param.thisObject, exitMethod == destroyViewMethod)
                            } catch (_: Throwable) {}
                        }
                    })
                } catch (_: Throwable) {}
            }

            try {
                XposedBridge.hookAllMethods(fragClass, "onHiddenChanged", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val hidden = param.args?.firstOrNull() as? Boolean ?: return
                            onFragmentHiddenChanged(param.thisObject, hidden)
                        } catch (t: Throwable) {
                            XLog.e("Fragment#onHiddenChanged 异常（已忽略）", t)
                        }
                    }
                })
                XLog.i("已挂 Fragment Hook: $clazzName#onHiddenChanged")
            } catch (t: Throwable) {
                XLog.e("挂载 $clazzName#onHiddenChanged 失败", t)
            }
        }
    }

    private fun onFragmentPausedOrDestroyed(fragment: Any?, isDestroyView: Boolean) {
        if (fragment == null) return
        val wasExcluded = synchronized(trackedExcludedFragments) {
            if (isDestroyView) trackedExcludedFragments.remove(fragment) else fragment in trackedExcludedFragments
        }
        if (isDestroyView) {
            synchronized(trackedFeedFragments) { trackedFeedFragments.remove(fragment) }
        }
        // 当搜索/SERP/单条帖子或单条 Reels 详情页退栈离开时，下一帧立即重新评估主界面是否回到受屏蔽的 Explore/首页/Reels
        if (wasExcluded && isMainActivityForeground) {
            mainHandler.post {
                syncForegroundSurfaceAndAudio(mainActivityRef?.get(), forceAudio = true)
            }
        }
    }

    private fun onFragmentHiddenChanged(fragment: Any?, hidden: Boolean) {
        if (fragment == null) return
        val origName = resolveOriginalName(fragment)
        if (InstaFeedMatcher.isShellContainerName(fragment.javaClass.name, origName)) {
            // Instagram 底栏切换通过 hide/show 外层 IgTabHostFragment 实现，子 Fragment 不会收到 onHiddenChanged
            if (!hidden) {
                val changed = HostBridgeClient.refreshConfigIfNeeded()
                applyForceLockIfRequested()
                settleIfExpiredUnsettled()
                val needsSync = changed || HostBridgeClient.config.configVersion != lastAppliedConfigVersion
                if (needsSync) {
                    refreshAllTrackedRoots(forceMuteCheck = false)
                    bottomBarGuard.syncTracked()
                    searchBarGuard.syncTracked()
                }
            }
            syncForegroundSurfaceAndAudio(mainActivityRef?.get(), forceAudio = true)
            mainHandler.post {
                syncForegroundSurfaceAndAudio(mainActivityRef?.get(), forceAudio = true)
            }
            return
        }

        val match = classifyFragment(fragment)
        when (match) {
            is InstaFeedMatcher.MatchResult.Excluded -> {
                if (!hidden && isFragmentTrulyVisibleOnCenterPanel(fragment)) {
                    activeBlockedSurface = null
                    audioSilencer.setMuted(false, force = true)
                } else if (hidden && isMainActivityForeground) {
                    mainHandler.post {
                        syncForegroundSurfaceAndAudio(mainActivityRef?.get(), forceAudio = true)
                    }
                }
            }
            is InstaFeedMatcher.MatchResult.Feed -> {
                if (hidden) {
                    if (activeBlockedSurface == match.surface) {
                        activeBlockedSurface = null
                        audioSilencer.setMuted(false, force = true)
                    }
                } else if (isFragmentTrulyVisibleOnCenterPanel(fragment)) {
                    activeBlockedSurface = match.surface
                    val changed = HostBridgeClient.refreshConfigIfNeeded()
                    applyForceLockIfRequested()
                    settleIfExpiredUnsettled()
                    val needsSync = changed || HostBridgeClient.config.configVersion != lastAppliedConfigVersion
                    refreshAllTrackedRoots(forceMuteCheck = true)
                    if (needsSync) {
                        bottomBarGuard.syncTracked()
                        searchBarGuard.syncTracked()
                    }
                }
            }
            else -> {}
        }
    }

    private fun onFragmentLifecycle(fragment: Any?, eventTag: String) {
        if (fragment == null) return
        val root = (try {
            XposedHelpers.callMethod(fragment, "getView") as? View
        } catch (_: Throwable) {
            null
        }) as? ViewGroup ?: return

        HostBridgeClient.attachContext(root.context)
        val configChanged = HostBridgeClient.refreshConfigIfNeeded()
        applyForceLockIfRequested()
        settleIfExpiredUnsettled()

        val isResume = eventTag == "resume"
        val hostActivity = try {
            XposedHelpers.callMethod(fragment, "getActivity") as? Activity
        } catch (_: Throwable) {
            null
        }
        if (hostActivity != null && !InstaFeedMatcher.isMainHostActivityName(hostActivity.javaClass.name)) {
            if (isResume) {
                activeBlockedSurface = null
                audioSilencer.setMuted(false, force = true)
            }
            return
        }
        if (hostActivity != null) {
            mainActivityRef = WeakReference(hostActivity)
            if (isResume || configChanged) {
                bottomBarGuard.syncForActivity(hostActivity)
            }
        }

        if (configChanged || HostBridgeClient.config.configVersion != lastAppliedConfigVersion) {
            refreshAllTrackedRoots()
            bottomBarGuard.syncTracked()
            searchBarGuard.syncTracked()
        }

        val origName = resolveOriginalName(fragment)
        val modName = resolveModuleName(fragment)
        val parentFrag = parentFragmentOf(fragment)
        val parentOrigName = parentFrag?.let { resolveOriginalName(it) }
        val ancestorSurface = resolveAncestorFeedSurface(parentFrag)

        val match = InstaFeedMatcher.classify(
            fragmentClassName = fragment.javaClass.name,
            originalName = origName,
            moduleName = modName,
            ancestorFeedSurface = ancestorSurface
        )

        DiagnosticCollector.maybeDump(root, fragment.javaClass.name, origName, modName, parentOrigName, eventTag, match)

        when (match) {
            is InstaFeedMatcher.MatchResult.Excluded -> {
                synchronized(trackedExcludedFragments) { trackedExcludedFragments.add(fragment) }
                // 仅当该页面确实在前台可见（排除右侧 layout_container_right 后台预加载的 DirectInboxFragment 或已隐藏 Tab 内的页面）才解除静音
                if (isResume && isExcludedFragmentInForeground(fragment, root, hostActivity)) {
                    activeBlockedSurface = null
                    audioSilencer.setMuted(false, force = true)
                }
            }
            is InstaFeedMatcher.MatchResult.FeedDescendant -> {
                val cfg = HostBridgeClient.config
                if (cfg.masterEnabled && evaluateNow() is GateDecision.Block) {
                    hideSurfacesInTree(root, 0, match.parentSurface)
                    if (isResume && activeBlockedSurface == match.parentSurface) {
                        syncAudioFocusState(force = false)
                    }
                }
            }
            is InstaFeedMatcher.MatchResult.NonFeed -> return
            is InstaFeedMatcher.MatchResult.Feed -> {
                synchronized(trackedFeedFragments) { trackedFeedFragments[fragment] = match.surface }
                try {
                    root.setTag(HookAnchors.KEY_FEED_SURFACE, match.surface)
                } catch (_: Throwable) {}
                val visibleCenter = isResume && isFragmentTrulyVisibleOnCenterPanel(fragment) && isSwipeOnCenterPanel(hostActivity)
                if (visibleCenter) {
                    activeBlockedSurface = resolveForegroundSurface(hostActivity)
                }
                attachKeeper(root, match.surface)
                applyDecisionToRoot(
                    root = root,
                    surface = match.surface,
                    isForegroundEvent = visibleCenter,
                    feedLabel = match.label,
                    fragName = origName ?: fragment.javaClass.name
                )
            }
        }
    }

    private fun syncForegroundSurfaceAndAudio(activity: Activity?, forceAudio: Boolean) {
        if (!isMainActivityForeground) {
            activeBlockedSurface = null
            audioSilencer.setMuted(false, force = forceAudio)
            return
        }
        activeBlockedSurface = resolveForegroundSurface(activity)
        syncAudioFocusState(force = forceAudio)
    }

    /**
     * 基于实时状态解析当前前台是否处于受屏蔽的被动信息流：
     * 1. 若 SwipeNavigationContainer 已滑入 DM（+1f）或相机（-1f），直接返回 null（100% 放行出声）；
     * 2. 若底栏选中私信/个人主页/通知/创建，直接返回 null；
     * 3. 若中心面板存在任意可见且处于 RESUMED 的受保护页面（搜索 Typeahead / SERP / 单条帖子 / DM或搜索点开的 Reels 详情等），
     *    最高优先级返回 null；
     * 4. 否则返回与当前底栏 Tab 匹配的可见受屏蔽页面（HOME_FEED / REELS_TAB / EXPLORE_FEED）。
     */
    private fun resolveForegroundSurface(
        activity: Activity?,
        overrideTabKind: BottomTabKind? = null
    ): InstaFeedMatcher.FeedSurface? {
        if (!isMainActivityForeground) return null
        if (!isSwipeOnCenterPanel(activity)) return null

        val selectedTab = overrideTabKind ?: bottomBarGuard.getSelectedTabKind(activity)
        if (selectedTab != null && InstaBottomBarMatcher.isAlwaysUnmutedTab(selectedTab)) {
            return null
        }

        // 检查是否有任意受保护页面正在中心面板前台显示
        val excludedSnap = try {
            synchronized(trackedExcludedFragments) { trackedExcludedFragments.toList() }
        } catch (_: Throwable) {
            emptyList()
        }
        for (f in excludedSnap) {
            if (activity != null) {
                val fAct = try { XposedHelpers.callMethod(f, "getActivity") as? Activity } catch (_: Throwable) { null }
                if (fAct != null && fAct !== activity) continue
            }
            if (isFragmentTrulyVisibleOnCenterPanel(f)) {
                return null
            }
        }

        val preferredSurface = when (selectedTab) {
            BottomTabKind.HOME -> InstaFeedMatcher.FeedSurface.HOME_FEED
            BottomTabKind.REELS -> InstaFeedMatcher.FeedSurface.REELS_TAB
            BottomTabKind.SEARCH -> InstaFeedMatcher.FeedSurface.EXPLORE_FEED
            else -> null
        }

        val feedSnap = try {
            synchronized(trackedFeedFragments) { trackedFeedFragments.entries.map { it.key to it.value } }
        } catch (_: Throwable) {
            emptyList()
        }
        var firstVisibleSurface: InstaFeedMatcher.FeedSurface? = null
        for ((f, surf) in feedSnap) {
            if (activity != null) {
                val fAct = try { XposedHelpers.callMethod(f, "getActivity") as? Activity } catch (_: Throwable) { null }
                if (fAct != null && fAct !== activity) continue
            }
            if (isFragmentTrulyVisibleOnCenterPanel(f)) {
                if (preferredSurface == null || surf == preferredSurface) {
                    return surf
                }
                if (firstVisibleSurface == null) {
                    firstVisibleSurface = surf
                }
            }
        }

        if (preferredSurface != null && hasVisibleTrackedRootFor(preferredSurface)) {
            return preferredSurface
        }
        return firstVisibleSurface
    }

    private fun isExcludedFragmentInForeground(fragment: Any, root: View, activity: Activity?): Boolean {
        if (isAnyAncestorHidden(fragment)) return false
        if (isInsideSideSwipePanel(root)) {
            // 位于左/右侧滑面板（如 layout_container_right 的 DirectInboxFragment）：仅当侧滑面板处于激活态时算前台
            return !isSwipeOnCenterPanel(activity)
        }
        return isViewVisibleOrPreAttach(root)
    }

    private fun isFragmentTrulyVisibleOnCenterPanel(fragment: Any): Boolean {
        try {
            if ((XposedHelpers.callMethod(fragment, "isAdded") as? Boolean) != true) return false
            if ((XposedHelpers.callMethod(fragment, "isResumed") as? Boolean) != true) return false
            if (isAnyAncestorHidden(fragment)) return false
            val view = XposedHelpers.callMethod(fragment, "getView") as? View ?: return false
            if (!isViewVisibleOrPreAttach(view)) return false
            if (isInsideSideSwipePanel(view)) return false
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    private fun isViewVisibleOrPreAttach(view: View): Boolean {
        if (view.visibility != View.VISIBLE) return false
        val rootAttached = try { view.rootView?.isAttachedToWindow == true } catch (_: Throwable) { false }
        if (rootAttached) {
            return view.isAttachedToWindow && view.isShown
        }
        var cur: View? = view
        var guard = 0
        while (cur != null && guard < 16) {
            if (cur.visibility != View.VISIBLE) return false
            cur = cur.parent as? View
            guard++
        }
        return true
    }

    private fun isAnyAncestorHidden(fragment: Any): Boolean {
        var cur: Any? = fragment
        var guard = 0
        while (cur != null && guard < 12) {
            guard++
            val hidden = try {
                (XposedHelpers.callMethod(cur, "isHidden") as? Boolean) == true
            } catch (_: Throwable) {
                false
            }
            if (hidden) return true
            cur = parentFragmentOf(cur)
        }
        return false
    }

    private fun isSideSwipePanelSelf(view: View): Boolean = when (entryNameOf(view)) {
        "layout_container_right", "layout_container_left", "bottom_sheet_camera_container" -> true
        else -> false
    }

    private fun isInsideSideSwipePanel(view: View): Boolean {
        var cur: Any? = view
        var guard = 0
        while (cur is View && guard < 18) {
            guard++
            if (isSideSwipePanelSelf(cur)) return true
            when (entryNameOf(cur)) {
                "layout_container_main_panel", "layout_container_main" -> return false
            }
            cur = cur.parent
        }
        return false
    }

    private fun isSwipeOnCenterPanel(activity: Activity? = null): Boolean {
        val container = swipeContainerRef?.get()?.takeIf { it.isAttachedToWindow }
            ?: activity?.let { findSwipeContainerInActivity(it) }
            ?: return true
        val pos = readSwipePosition(container) ?: return true
        return abs(pos) < SWIPE_OFF_CENTER_THRESHOLD
    }

    private fun findSwipeContainerInActivity(activity: Activity): View? {
        val decor = try { activity.window?.decorView as? ViewGroup } catch (_: Throwable) { null } ?: return null
        val found = findViewByEntryName(decor, "swipe_navigation_container", 0)
        if (found != null) swipeContainerRef = WeakReference(found)
        return found
    }

    private fun findViewByEntryName(vg: ViewGroup, target: String, depth: Int): View? {
        if (depth > 8) return null
        for (i in 0 until vg.childCount) {
            val c = vg.getChildAt(i) ?: continue
            if (entryNameOf(c) == target) return c
            if (c is ViewGroup) {
                val hit = findViewByEntryName(c, target, depth + 1)
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun readSwipePosition(container: View): Float? = try {
        XposedHelpers.callMethod(container, "getPosition") as? Float
    } catch (_: Throwable) {
        null
    }

    private fun applyDecisionToRoot(
        root: ViewGroup,
        surface: InstaFeedMatcher.FeedSurface,
        isForegroundEvent: Boolean,
        feedLabel: String? = null,
        fragName: String? = null
    ) {
        val config = HostBridgeClient.config
        val host = overlayRenderer.resolveOverlayHost(root)
        if (!config.masterEnabled) {
            if (isForegroundEvent) audioSilencer.setMuted(false)
            overlayRenderer.removeOverlay(root)
            restoreHostContent(root, host)
            if (surface == InstaFeedMatcher.FeedSurface.HOME_FEED) {
                storiesGuard.syncForFeedRoot(root, config)
            }
            overlayRenderer.removeFloatingPill()
            return
        }

        val decision = evaluateNow()
        when (decision) {
            is GateDecision.Allow -> {
                if (isForegroundEvent) audioSilencer.setMuted(false)
                overlayRenderer.removeOverlay(root)
                restoreHostContent(root, host)
                if (surface == InstaFeedMatcher.FeedSurface.HOME_FEED) {
                    storiesGuard.syncForFeedRoot(root, config)
                }
                if (decision.isFromTimer) {
                    ensureBrowseTimersScheduled()
                } else {
                    overlayRenderer.removeFloatingPill()
                }
            }
            is GateDecision.Block -> {
                overlayRenderer.removeFloatingPill()
                hideHostContent(root, host, surface)
                overlayRenderer.ensureOverlay(root, surface, config, decision)
                if (isForegroundEvent && activeBlockedSurface == surface) {
                    syncAudioFocusState(force = false)
                    HostBridgeClient.reportInterceptIfDue()
                    if (config.diagnosticEnabled && feedLabel != null) {
                        XLog.i("已屏蔽 feed=$feedLabel reason=${decision.reason} frag=$fragName")
                    }
                }
            }
        }
    }

    private fun syncAudioFocusState(force: Boolean) {
        val cfg = HostBridgeClient.config
        if (!cfg.masterEnabled || !cfg.mutePlayer || !isMainActivityForeground) {
            audioSilencer.setMuted(false, force = force)
            return
        }
        val act = mainActivityRef?.get()
        if (!isSwipeOnCenterPanel(act)) {
            audioSilencer.setMuted(false, force = force)
            return
        }
        val surface = activeBlockedSurface
        if (surface == null) {
            audioSilencer.setMuted(false, force = force)
            return
        }
        val selectedTab = bottomBarGuard.getSelectedTabKind(act)
        if (selectedTab != null && InstaBottomBarMatcher.isAlwaysUnmutedTab(selectedTab)) {
            audioSilencer.setMuted(false, force = force)
            return
        }
        if (!hasVisibleTrackedRootFor(surface)) {
            audioSilencer.setMuted(false, force = force)
            return
        }
        val decision = evaluateNow()
        val shouldMute = decision is GateDecision.Block
        audioSilencer.setMuted(shouldMute, force = force)
    }

    private fun hasVisibleTrackedRootFor(surface: InstaFeedMatcher.FeedSurface): Boolean {
        for (r in snapshotRoots()) {
            if (r.getTag(HookAnchors.KEY_FEED_SURFACE) == surface && isViewVisibleOrPreAttach(r)) {
                return true
            }
        }
        return false
    }

    private fun evaluateNow(): GateDecision {
        val nowWall = System.currentTimeMillis()
        val nowMono = SystemClock.elapsedRealtime()
        val minuteOfDay = DisciplineEngine.currentMinuteOfDay(nowWall)
        return DisciplineEngine.evaluateGate(
            rawConfig = HostBridgeClient.config,
            snapshot = HostBridgeClient.timerSnapshot,
            todayUsage = HostBridgeClient.todayUsage,
            nowWallMs = nowWall,
            nowElapsedMs = nowMono,
            minuteOfDay = minuteOfDay
        )
    }

    private fun settleIfExpiredUnsettled() {
        val snap = HostBridgeClient.timerSnapshot
        if (snap.settled || snap.browseUntilWallMs <= 0L) return
        val nowWall = System.currentTimeMillis()
        val nowMono = SystemClock.elapsedRealtime()
        if (DisciplineEngine.browseRemainingMs(snap, nowWall, nowMono) <= 0L) {
            val result = DisciplineEngine.settleSession(
                rawConfig = HostBridgeClient.config,
                snapshot = snap,
                nowWallMs = nowWall,
                nowElapsedMs = nowMono,
                endedEarly = false
            )
            HostBridgeClient.saveTimerOnSessionSettle(
                snapshot = result.updatedSnapshot,
                startedAtMs = snap.sessionStartedWallMs,
                plannedMinutes = snap.plannedMinutes,
                actualMinutes = result.actualMinutes,
                endedEarly = false
            )
        }
    }

    private fun applyForceLockIfRequested() {
        val snap = HostBridgeClient.timerSnapshot
        val reqAt = HostBridgeClient.config.forceLockRequestedAtMs
        if (!snap.settled && snap.sessionStartedWallMs > 0L && reqAt > snap.sessionStartedWallMs) {
            val endedEarly = snap.browseUntilWallMs <= 0L || reqAt < snap.browseUntilWallMs
            settleAndRelock(endedEarly = endedEarly, anchorWallMs = reqAt)
            XLog.i("收到模块主页提前结束信号，已立即恢复遮罩")
        }
    }

    private fun startBrowseSession(requestedMinutes: Int, context: Context) {
        HostBridgeClient.refreshConfigIfNeeded(bypassThrottle = true)
        applyForceLockIfRequested()
        settleIfExpiredUnsettled()
        val cfg = HostBridgeClient.config
        val s = HostBridgeClient.resolveStrings(cfg.language)
        val latestDecision = evaluateNow()
        if (latestDecision is GateDecision.Block && latestDecision.reason != BlockReason.READY_TO_BROWSE) {
            refreshAllTrackedRoots(forceMuteCheck = true)
            when (latestDecision.reason) {
                BlockReason.COOLDOWN -> toast(context, s.toastCooldownWait(TimeFormatter.formatCountdown(latestDecision.cooldownRemainingMs)))
                BlockReason.CURFEW -> toast(context, s.toastCurfewActive(latestDecision.curfewWindowText ?: ""))
                BlockReason.DAILY_MINUTES_EXCEEDED -> toast(context, s.toastDailyMinFull)
                BlockReason.DAILY_SESSIONS_EXCEEDED -> toast(context, s.toastDailySessFull)
                else -> {}
            }
            return
        }
        val nowWall = System.currentTimeMillis()
        val nowMono = SystemClock.elapsedRealtime()
        val (snapshot, granted) = DisciplineEngine.startSession(
            rawConfig = cfg,
            requestedMinutes = requestedMinutes,
            todayUsage = HostBridgeClient.todayUsage,
            nowWallMs = nowWall,
            nowElapsedMs = nowMono
        )
        HostBridgeClient.saveTimerOnSessionStart(snapshot)
        audioSilencer.setMuted(false, force = true)

        for (r in snapshotRoots()) {
            val host = overlayRenderer.resolveOverlayHost(r)
            overlayRenderer.removeOverlay(r)
            restoreHostContent(r, host)
            if (r.getTag(HookAnchors.KEY_FEED_SURFACE) == InstaFeedMatcher.FeedSurface.HOME_FEED) {
                storiesGuard.syncForFeedRoot(r, cfg)
            }
        }

        scheduledForBrowseUntil = 0L
        ensureBrowseTimersScheduled()
        val cdText = s.formatDuration(cfg.cooldownMinutes)
        val msg = if (cfg.cooldownMinutes > 0) {
            s.toastBrowseStartWithCooldown(granted, cdText)
        } else {
            s.toastBrowseStartNoCooldown(granted)
        }
        toast(context, msg)
        XLog.i("放风开始: $granted 分钟，冷静期 ${cfg.cooldownMinutes} 分钟")
    }

    private fun endBrowseEarly(context: Context) {
        settleAndRelock(endedEarly = true)
        toast(context, HostBridgeClient.resolveStrings(HostBridgeClient.config.language).toastBrowseEndedEarly)
        XLog.i("用户提前结束放风")
    }

    private fun settleAndRelock(endedEarly: Boolean, anchorWallMs: Long? = null) {
        cancelScheduledTimers()
        overlayRenderer.removeFloatingPill()

        val snap = HostBridgeClient.timerSnapshot
        if (!snap.settled && snap.browseUntilWallMs > 0L) {
            val nowWall = System.currentTimeMillis()
            val nowMono = SystemClock.elapsedRealtime()
            val (settleWall, settleMono) = if (endedEarly && anchorWallMs != null && anchorWallMs > 0L) {
                DisciplineEngine.anchorEarlyEndTime(snap, anchorWallMs, nowWall, nowMono)
            } else {
                nowWall to nowMono
            }
            val settlement = DisciplineEngine.settleSession(
                rawConfig = HostBridgeClient.config,
                snapshot = snap,
                nowWallMs = settleWall,
                nowElapsedMs = settleMono,
                endedEarly = endedEarly
            )
            HostBridgeClient.saveTimerOnSessionSettle(
                snapshot = settlement.updatedSnapshot,
                startedAtMs = snap.sessionStartedWallMs,
                plannedMinutes = snap.plannedMinutes,
                actualMinutes = settlement.actualMinutes,
                endedEarly = endedEarly
            )
        }

        refreshAllTrackedRoots(forceMuteCheck = true)
    }

    private fun refreshAllTrackedRoots(forceMuteCheck: Boolean = false) {
        val cfg = HostBridgeClient.config
        lastAppliedConfigVersion = cfg.configVersion
        if (cfg.permanentBlockMode) {
            val snap = HostBridgeClient.timerSnapshot
            if (!snap.settled && snap.browseUntilWallMs > 0L) {
                val reqAt = cfg.forceLockRequestedAtMs.takeIf { it > snap.sessionStartedWallMs }
                settleAndRelock(endedEarly = true, anchorWallMs = reqAt)
                return
            }
            cancelScheduledTimers()
            overlayRenderer.removeFloatingPill()
        }
        val decision = evaluateNow()
        for (r in snapshotRoots()) {
            try {
                val surface = (r.getTag(HookAnchors.KEY_FEED_SURFACE) as? InstaFeedMatcher.FeedSurface)
                    ?: InstaFeedMatcher.FeedSurface.HOME_FEED
                val host = overlayRenderer.resolveOverlayHost(r)
                val allowThisRoot = !cfg.masterEnabled || decision is GateDecision.Allow
                if (allowThisRoot) {
                    overlayRenderer.removeOverlay(r)
                    restoreHostContent(r, host)
                    if (surface == InstaFeedMatcher.FeedSurface.HOME_FEED) {
                        storiesGuard.syncForFeedRoot(r, cfg)
                    }
                } else if (decision is GateDecision.Block) {
                    hideHostContent(r, host, surface)
                    overlayRenderer.ensureOverlay(r, surface, cfg, decision)
                }
            } catch (_: Throwable) {}
        }
        if (cfg.masterEnabled && !cfg.permanentBlockMode && decision is GateDecision.Allow && decision.isFromTimer) {
            ensureBrowseTimersScheduled()
            mainHandler.removeCallbacks(pillTickerRunnable)
            mainHandler.post(pillTickerRunnable)
        } else {
            overlayRenderer.removeFloatingPill()
        }
        searchBarGuard.syncTracked()
        syncAudioFocusState(force = forceMuteCheck)
    }

    private fun ensureBrowseTimersScheduled() {
        val snap = HostBridgeClient.timerSnapshot
        val bu = snap.browseUntilWallMs
        if (bu <= 0L || scheduledForBrowseUntil == bu) return
        scheduledForBrowseUntil = bu

        val nowWall = System.currentTimeMillis()
        val nowMono = SystemClock.elapsedRealtime()
        val leftMs = DisciplineEngine.browseRemainingMs(snap, nowWall, nowMono)
        if (leftMs <= 0L) {
            settleAndRelock(endedEarly = false)
            return
        }

        cancelScheduledTimers()
        scheduledForBrowseUntil = bu
        try {
            mainHandler.postDelayed(reblackRunnable, leftMs)
            val cfg = HostBridgeClient.config
            if (cfg.remindEnabled) {
                for (m in ModuleConfig.REMINDER_MINUTES) {
                    val delay = leftMs - m * 60_000L
                    if (delay > 10_000L) {
                        val cb = Runnable {
                            val s = HostBridgeClient.resolveStrings(HostBridgeClient.config.language)
                            toastCurrent(s.toastBrowseRemainingMin(m))
                        }
                        reminderCallbacks.add(cb)
                        mainHandler.postDelayed(cb, delay)
                    }
                }
            }
            mainHandler.post(pillTickerRunnable)
        } catch (_: Throwable) {}
    }

    private fun cancelScheduledTimers() {
        scheduledForBrowseUntil = 0L
        try {
            mainHandler.removeCallbacks(reblackRunnable)
            mainHandler.removeCallbacks(pillTickerRunnable)
            for (cb in reminderCallbacks) mainHandler.removeCallbacks(cb)
            reminderCallbacks.clear()
        } catch (_: Throwable) {}
    }

    private fun attachKeeper(root: ViewGroup, surface: InstaFeedMatcher.FeedSurface) {
        try { synchronized(feedRoots) { feedRoots.add(root) } } catch (_: Throwable) {}
        try {
            if (root.getTag(HookAnchors.KEY_KEEPER) != null) return
            val vto = root.viewTreeObserver ?: return
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                try {
                    val cfg = HostBridgeClient.config
                    val host = overlayRenderer.resolveOverlayHost(root)
                    if (!cfg.masterEnabled) {
                        overlayRenderer.removeOverlay(root)
                        restoreHostContent(root, host)
                        if (surface == InstaFeedMatcher.FeedSurface.HOME_FEED) {
                            storiesGuard.syncForFeedRoot(root, cfg)
                        }
                        return@OnGlobalLayoutListener
                    }
                    val decision = evaluateNow()
                    when (decision) {
                        is GateDecision.Block -> {
                            hideHostContent(root, host, surface)
                            overlayRenderer.ensureOverlay(root, surface, cfg, decision)
                            if (activeBlockedSurface == surface && isMainActivityForeground && root.hasWindowFocus()) {
                                syncAudioFocusState(force = false)
                            }
                        }
                        is GateDecision.Allow -> {
                            overlayRenderer.removeOverlay(root)
                            restoreHostContent(root, host)
                            if (surface == InstaFeedMatcher.FeedSurface.HOME_FEED) {
                                storiesGuard.syncForFeedRoot(root, cfg)
                            }
                            if (decision.isFromTimer) ensureBrowseTimersScheduled()
                        }
                    }
                } catch (_: Throwable) {}
            }
            vto.addOnGlobalLayoutListener(listener)
            root.setTag(HookAnchors.KEY_KEEPER, listener)
        } catch (t: Throwable) {
            XLog.e("挂载 O(1) keeper 失败", t)
        }
    }

    /**
     * 安全隐藏目标推荐流内容：
     * - 绝对不隐藏 ExploreActionBar / SearchEditText（发现页顶部搜索框）、MainFeedActionBar（首页顶栏通知与私信入口）与底栏；
     * - 若首页受保护顶栏容器（@id/action_bar_LinearLayout）内嵌悬浮快拍栏 @id/overlay_stories_tray_container，仅屏蔽该悬浮快拍栏防止穿透遮罩；
     * - 仅隐藏当前为 VISIBLE 的信息流子视图与 SurfaceView/TextureView 并标记 KEY_HIDDEN_BY_MODULE；
     * - 递归两层临时关闭 SwipeRefreshLayout / RefreshableContainer 下拉刷新，防止在遮罩上下拉出刷新圈。
     */
    private fun hideHostContent(root: ViewGroup, host: ViewGroup, surface: InstaFeedMatcher.FeedSurface) {
        val hideMode = if (host is LinearLayout) View.GONE else View.INVISIBLE
        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i) ?: continue
            if (child.tag == HookAnchors.OVERLAY_TAG) continue
            if (isProtectedChrome(child, surface)) {
                restoreMarkedViewsInTree(child, 0)
                if (surface == InstaFeedMatcher.FeedSurface.HOME_FEED) {
                    hideHomeActionBarOverlays(child, 0)
                }
                continue
            }
            if (child.visibility == View.VISIBLE) {
                child.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, true)
                child.visibility = hideMode
            }
            maybeDisableRefreshLayout(child, 0)
        }
        if (host !== root) {
            maybeDisableRefreshLayout(root, 0)
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) ?: continue
                if (child === host || child.tag == HookAnchors.OVERLAY_TAG) continue
                if (isProtectedChrome(child, surface)) {
                    restoreMarkedViewsInTree(child, 0)
                    if (surface == InstaFeedMatcher.FeedSurface.HOME_FEED) {
                        hideHomeActionBarOverlays(child, 0)
                    }
                    continue
                }
                if (child.visibility == View.VISIBLE) {
                    child.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, true)
                    child.visibility = View.INVISIBLE
                }
            }
        }
        hideSurfacesInTree(root, 0, surface)
    }

    /** 隐藏 @id/action_bar_LinearLayout 中可能附带的悬浮快拍条 @id/overlay_stories_tray_container，保留 MainFeedActionBar。 */
    private fun hideHomeActionBarOverlays(v: View, depth: Int) {
        if (depth > 4) return
        if (entryNameOf(v) == "overlay_stories_tray_container") {
            if (v.visibility == View.VISIBLE) {
                try {
                    v.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, true)
                    v.visibility = View.GONE
                } catch (_: Throwable) {}
            }
            return
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                hideHomeActionBarOverlays(c, depth + 1)
            }
        }
    }

    private fun restoreHostContent(root: ViewGroup, host: ViewGroup) {
        restoreMarkedViewsInTree(root, 0)
        if (host !== root) {
            restoreMarkedViewsInTree(host, 0)
        }
    }

    private fun isProtectedChrome(view: View, surface: InstaFeedMatcher.FeedSurface): Boolean {
        if (isProtectedChromeSelf(view, surface)) return true
        if (surface == InstaFeedMatcher.FeedSurface.EXPLORE_FEED || surface == InstaFeedMatcher.FeedSurface.HOME_FEED) {
            return containsProtectedChrome(view, surface, 0)
        }
        return false
    }

    private fun isProtectedChromeSelf(view: View, surface: InstaFeedMatcher.FeedSurface): Boolean {
        val idName = entryNameOf(view)?.lowercase().orEmpty()
        val clsName = view.javaClass.name
        if (idName == "tab_bar" || idName == "bottom_navigation_bar" || idName == "ls_nav_bar") {
            return true
        }
        return when (surface) {
            InstaFeedMatcher.FeedSurface.EXPLORE_FEED -> {
                clsName == HookAnchors.EXPLORE_ACTION_BAR_CLASS ||
                    clsName == HookAnchors.SEARCH_EDIT_TEXT_CLASS ||
                    clsName == HookAnchors.ANIMATED_HINTS_LAYOUT_CLASS ||
                    idName == "explore_action_bar" ||
                    idName == "explore_action_bar_container" ||
                    idName == "explore_action_bar_stub" ||
                    idName == "action_bar_container" ||
                    idName == "action_bar_search_edit_text" ||
                    idName == "action_bar_search_hints_text_layout"
            }
            InstaFeedMatcher.FeedSurface.HOME_FEED -> {
                idName == "main_feed_action_bar" ||
                    idName == "main_feed_action_bar_container" ||
                    idName == "action_bar_container" ||
                    idName == "action_bar" ||
                    idName == "main_feed_feed_switcher_tabs_content" ||
                    clsName.endsWith(".MainFeedActionBar") ||
                    clsName.endsWith(".MergedFeedsActionBar")
            }
            InstaFeedMatcher.FeedSurface.REELS_TAB -> false
        }
    }

    private fun containsProtectedChrome(view: View, surface: InstaFeedMatcher.FeedSurface, depth: Int): Boolean {
        if (depth > 5 || view.tag == HookAnchors.OVERLAY_TAG) return false
        if (isProtectedChromeSelf(view, surface)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val c = view.getChildAt(i) ?: continue
                if (containsProtectedChrome(c, surface, depth + 1)) return true
            }
        }
        return false
    }

    private fun findTopProtectedBar(root: ViewGroup, surface: InstaFeedMatcher.FeedSurface): View? {
        if (surface == InstaFeedMatcher.FeedSurface.REELS_TAB) return null
        val rootHit = findTopBarInSubtree(
            v = root,
            surface = surface,
            depth = 0,
            maxDepth = TOP_BAR_ROOT_MAX_DEPTH,
            requireShown = false,
            maxBottomScreenY = null
        )
        if (rootHit != null && rootHit.height > 0) {
            return rootHit
        }
        val decor = try { mainActivityRef?.get()?.window?.decorView as? ViewGroup } catch (_: Throwable) { null }
        if (decor != null) {
            val screenH = decor.resources.displayMetrics.heightPixels
            val decorHit = findTopBarInSubtree(
                v = decor,
                surface = surface,
                depth = 0,
                maxDepth = TOP_BAR_DECOR_MAX_DEPTH,
                requireShown = true,
                maxBottomScreenY = screenH / 3
            )
            if (decorHit != null) return decorHit
        }
        return rootHit
    }

    private fun findTopBarInSubtree(
        v: View,
        surface: InstaFeedMatcher.FeedSurface,
        depth: Int,
        maxDepth: Int,
        requireShown: Boolean,
        maxBottomScreenY: Int?
    ): View? {
        if (depth > maxDepth || v.tag == HookAnchors.OVERLAY_TAG) return null
        if ((requireShown || depth > 0) && v.visibility != View.VISIBLE) return null
        if (requireShown && isSideSwipePanelSelf(v)) return null
        val idName = entryNameOf(v)?.lowercase().orEmpty()
        val clsName = v.javaClass.name
        val directMatch = when (surface) {
            InstaFeedMatcher.FeedSurface.EXPLORE_FEED -> {
                clsName == HookAnchors.EXPLORE_ACTION_BAR_CLASS ||
                    idName == "explore_action_bar" ||
                    idName == "explore_action_bar_container"
            }
            InstaFeedMatcher.FeedSurface.HOME_FEED -> {
                clsName.endsWith(".MainFeedActionBar") ||
                    clsName.endsWith(".MergedFeedsActionBar") ||
                    idName == "main_feed_action_bar" ||
                    idName == "main_feed_action_bar_container" ||
                    idName == "action_bar_container"
            }
            InstaFeedMatcher.FeedSurface.REELS_TAB -> false
        }
        if (directMatch && isValidTopBarCandidate(v, requireShown, maxBottomScreenY)) {
            return v
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                val hit = findTopBarInSubtree(c, surface, depth + 1, maxDepth, requireShown, maxBottomScreenY)
                if (hit != null) return hit
            }
        }
        if (surface == InstaFeedMatcher.FeedSurface.EXPLORE_FEED &&
            idName == "action_bar_container" &&
            isValidTopBarCandidate(v, requireShown, maxBottomScreenY) &&
            containsExploreSearchInput(v, 0)
        ) {
            return v
        }
        return null
    }

    private fun isValidTopBarCandidate(v: View, requireShown: Boolean, maxBottomScreenY: Int?): Boolean {
        if (v.visibility != View.VISIBLE) return false
        if (requireShown && (!v.isShown || v.height <= 0)) return false
        if (maxBottomScreenY != null) {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            if (loc[1] + v.height > maxBottomScreenY) return false
        }
        return true
    }

    private fun containsExploreSearchInput(v: View, depth: Int): Boolean {
        if (depth > 6 || v.tag == HookAnchors.OVERLAY_TAG) return false
        if (v.visibility != View.VISIBLE) return false
        val idName = entryNameOf(v)?.lowercase().orEmpty()
        val clsName = v.javaClass.name
        if (clsName == HookAnchors.SEARCH_EDIT_TEXT_CLASS ||
            clsName == HookAnchors.ANIMATED_HINTS_LAYOUT_CLASS ||
            idName == "action_bar_search_edit_text" ||
            idName == "action_bar_search_hints_text_layout" ||
            v is EditText
        ) {
            return true
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                if (containsExploreSearchInput(c, depth + 1)) return true
            }
        }
        return false
    }

    private fun maybeDisableRefreshLayout(v: View, depth: Int) {
        if (depth > 2 || v.tag == HookAnchors.OVERLAY_TAG) return
        val cn = v.javaClass.name.lowercase()
        val id = entryNameOf(v)?.lowercase().orEmpty()
        if ((cn.contains("swiperefresh") || cn.contains("refreshlayout") || id.contains("refreshable_container")) && v.isEnabled) {
            try {
                v.setTag(HookAnchors.KEY_DISABLED_REFRESH, true)
                v.isEnabled = false
            } catch (_: Throwable) {}
        }
        if (v is ViewGroup && depth < 2) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                maybeDisableRefreshLayout(c, depth + 1)
            }
        }
    }

    private fun hideSurfacesInTree(v: View, depth: Int, surface: InstaFeedMatcher.FeedSurface) {
        if (depth > HookAnchors.MAX_TREE_DEPTH) return
        if (v.tag == HookAnchors.OVERLAY_TAG) return
        if (isProtectedChromeSelf(v, surface)) return
        if (v is SurfaceView || v is TextureView) {
            if (v.visibility == View.VISIBLE) {
                try {
                    v.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, true)
                    v.visibility = View.INVISIBLE
                } catch (_: Throwable) {}
            }
            return
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = try { v.getChildAt(i) } catch (_: Throwable) { null } ?: continue
                hideSurfacesInTree(c, depth + 1, surface)
            }
        }
    }

    private fun restoreMarkedViewsInTree(v: View, depth: Int) {
        if (depth > HookAnchors.MAX_TREE_DEPTH) return
        if (v.tag == HookAnchors.OVERLAY_TAG) return
        try {
            if (v.getTag(HookAnchors.KEY_HIDDEN_BY_MODULE) == true) {
                v.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, null)
                if (v.visibility != View.VISIBLE) {
                    v.visibility = View.VISIBLE
                }
            }
            if (v.getTag(HookAnchors.KEY_DISABLED_REFRESH) == true) {
                v.setTag(HookAnchors.KEY_DISABLED_REFRESH, null)
                if (!v.isEnabled) {
                    v.isEnabled = true
                }
            }
        } catch (_: Throwable) {}
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = try { v.getChildAt(i) } catch (_: Throwable) { null } ?: continue
                restoreMarkedViewsInTree(c, depth + 1)
            }
        }
    }

    private fun classifyFragment(fragment: Any): InstaFeedMatcher.MatchResult {
        val origName = resolveOriginalName(fragment)
        val modName = resolveModuleName(fragment)
        val ancestorSurface = resolveAncestorFeedSurface(parentFragmentOf(fragment))
        return InstaFeedMatcher.classify(
            fragmentClassName = fragment.javaClass.name,
            originalName = origName,
            moduleName = modName,
            ancestorFeedSurface = ancestorSurface
        )
    }

    private fun resolveOriginalName(obj: Any): String? {
        val cls = obj.javaClass
        val cached = redexNameCache[cls]
        if (cached != null) return cached.ifEmpty { null }
        val resolved = try {
            val f = cls.getDeclaredField("__redex_internal_original_name")
            f.isAccessible = true
            (f.get(null) as? String)?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        redexNameCache[cls] = resolved
        return resolved.ifEmpty { null }
    }

    private fun resolveModuleName(fragment: Any): String? = try {
        (XposedHelpers.callMethod(fragment, "getModuleName") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
        null
    }

    private fun parentFragmentOf(fragment: Any?): Any? {
        if (fragment == null) return null
        return try {
            XposedHelpers.callMethod(fragment, "getParentFragment")
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveAncestorFeedSurface(startParent: Any?): InstaFeedMatcher.FeedSurface? {
        var f = startParent
        var guard = 0
        while (f != null && guard < 10) {
            guard++
            val orig = resolveOriginalName(f)
            val mod = resolveModuleName(f)
            val res = InstaFeedMatcher.classify(f.javaClass.name, orig, mod, null)
            if (res is InstaFeedMatcher.MatchResult.Feed) {
                return res.surface
            }
            f = parentFragmentOf(f)
        }
        return null
    }

    private fun hasZeroArgMethod(cls: Class<*>, name: String): Boolean = try {
        cls.declaredMethods.any { it.name == name && it.parameterTypes.isEmpty() }
    } catch (_: Throwable) {
        false
    }

    private fun entryNameOf(view: View): String? {
        if (view.id == View.NO_ID) return null
        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Throwable) {
            null
        }
    }

    private fun snapshotRoots(): List<ViewGroup> = try {
        synchronized(feedRoots) { feedRoots.toList() }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun toastCurrent(msg: String) {
        val ctx = mainActivityRef?.get() ?: HostBridgeClient.appContext ?: return
        toast(ctx, msg)
    }

    private fun toast(context: Context, msg: String) {
        try { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
    }

    companion object {
        private const val SWIPE_OFF_CENTER_THRESHOLD = 0.22f
        private const val SWIPE_TRANSITION_MIN = 0.02f
        private const val SWIPE_TRANSITION_MAX = 0.98f
        private const val SWIPE_SETTLE_FIRST_DELAY_MS = 180L
        private const val SWIPE_SETTLE_SECOND_DELAY_MS = 280L
        private const val SWIPE_SETTLE_EXTRA_DELAY_MS = 250L
        // 180ms + 460ms 两次保底检查 + 最多 2 次 250ms 慢速回弹补检（710ms / 960ms），静止后零轮询
        private const val MAX_SWIPE_SETTLE_EXTRA_RETRIES = 2
        private const val TOP_BAR_ROOT_MAX_DEPTH = 8
        private const val TOP_BAR_DECOR_MAX_DEPTH = 12

        internal fun isSwipeInTransition(position: Float): Boolean {
            if (position.isNaN()) return false
            val mag = abs(position)
            return mag in SWIPE_TRANSITION_MIN..SWIPE_TRANSITION_MAX
        }

        internal fun nextSwipeSettleDelayMs(
            completedCheckIndex: Int,
            position: Float?,
            isForeground: Boolean
        ): Long? {
            if (!isForeground) return null
            if (completedCheckIndex <= 0) return SWIPE_SETTLE_SECOND_DELAY_MS
            if (completedCheckIndex <= MAX_SWIPE_SETTLE_EXTRA_RETRIES &&
                position != null &&
                isSwipeInTransition(position)
            ) {
                return SWIPE_SETTLE_EXTRA_DELAY_MS
            }
            return null
        }
    }
}
