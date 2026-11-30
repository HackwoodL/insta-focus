package io.github.hackwoodl.instafocus.hook

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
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

/**
 * Instagram 核心信息流与统一热同步协调守卫：
 * - 单一配置热同步入口：全进程仅此处挂 Activity#onStart / onResume 并调用 HostBridgeClient.refreshConfigIfNeeded()，
 *   同步驱动遮罩、静音、底栏精简、发现页搜索词清理与首页 Stories 屏蔽，杜绝多 Hook 互吞 configVersion；
 * - 精准屏蔽三大被动刷流入口：首页 Feed（MainFeedFragment）、Reels 短视频流（ClipsTabFragment）、发现页瀑布流（ExploreFragment）；
 * - 硬件级保留 Explore 顶部搜索框（ExploreActionBar / SearchEditText）、首页顶部通知与私信栏、以及底部导航栏；
 * - 100% 放行并立即解除静音：主动搜索与搜索结果（Typeahead / SERP）、私信 DM、个人主页、通知、从 DM/搜索/主页打开的单条帖子或 Reels 详情页。
 */
class InstaFeedGuard(
    private val audioSilencer: InstaAudioSilencer,
    private val bottomBarGuard: InstaBottomBarGuard,
    private val searchBarGuard: InstaSearchBarGuard,
    private val storiesGuard: InstaStoriesGuard
) {

    private val feedRoots = Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val reminderCallbacks = ArrayList<Runnable>()
    private val redexNameCache = ConcurrentHashMap<Class<*>, String>()

    @Volatile private var mainActivityRef: WeakReference<Activity>? = null
    @Volatile private var isMainActivityForeground: Boolean = false
    @Volatile private var activeBlockedSurface: InstaFeedMatcher.FeedSurface? = null
    @Volatile private var scheduledForBrowseUntil = 0L
    @Volatile private var lastAppliedConfigVersion = -1L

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
        installFragmentHooks(classLoader)
    }

    fun isReelsSurfaceForeground(): Boolean =
        isMainActivityForeground && activeBlockedSurface == InstaFeedMatcher.FeedSurface.REELS_TAB

    /** 由 InstaBottomBarGuard 在底栏 Tab 切换时触发 */
    fun onBottomTabChanged(kind: BottomTabKind) {
        if (InstaBottomBarMatcher.isAlwaysUnmutedTab(kind)) {
            activeBlockedSurface = null
            audioSilencer.setMuted(false, force = true)
            return
        }
        val changed = HostBridgeClient.refreshConfigIfNeeded()
        applyForceLockIfRequested()
        settleIfExpiredUnsettled()
        when (kind) {
            BottomTabKind.HOME -> activeBlockedSurface = InstaFeedMatcher.FeedSurface.HOME_FEED
            BottomTabKind.REELS -> activeBlockedSurface = InstaFeedMatcher.FeedSurface.REELS_TAB
            // SEARCH Tab 上可能已经压入了 Typeahead / SERP 搜索结果页，不强制覆盖 activeBlockedSurface，交由顶层 Fragment 决定
            BottomTabKind.SEARCH -> {}
            else -> {}
        }
        val needsSync = changed || HostBridgeClient.config.configVersion != lastAppliedConfigVersion
        refreshAllTrackedRoots(forceMuteCheck = true)
        if (needsSync) {
            bottomBarGuard.syncTracked()
            searchBarGuard.syncTracked()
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
                            activeBlockedSurface = null
                            audioSilencer.setMuted(false, force = true)
                            overlayRenderer.removeFloatingPill()
                            HostBridgeClient.refreshConfigIfNeeded()
                            return
                        }
                        mainActivityRef = WeakReference(act)
                        // 单一统一热同步入口：切回 InstagramMainActivity 立刻同步全部配置
                        HostBridgeClient.refreshConfigIfNeeded(bypassThrottle = true)
                        applyForceLockIfRequested()
                        settleIfExpiredUnsettled()
                        bottomBarGuard.syncForActivity(act)
                        searchBarGuard.syncTracked()
                        act.window?.decorView?.post {
                            bottomBarGuard.syncForActivity(act)
                            searchBarGuard.syncTracked()
                        }
                        refreshAllTrackedRoots(forceMuteCheck = true)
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

    private fun installFragmentHooks(classLoader: ClassLoader) {
        for (clazzName in HookAnchors.FRAGMENT_BASE_CLASSES) {
            val fragClass = XposedHelpers.findClassIfExists(clazzName, classLoader) ?: continue
            for (method in HookAnchors.FRAGMENT_LIFECYCLE_METHODS) {
                val mName = method
                try {
                    XposedBridge.hookAllMethods(fragClass, method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            try {
                                onFragmentLifecycle(param.thisObject, mName)
                            } catch (t: Throwable) {
                                XLog.e("Fragment 回调异常（已忽略）", t)
                            }
                        }
                    })
                    XLog.i("已挂 Fragment Hook: $clazzName#$method")
                } catch (t: Throwable) {
                    XLog.e("挂载 $clazzName#$method 失败", t)
                }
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

    private fun onFragmentHiddenChanged(fragment: Any?, hidden: Boolean) {
        if (fragment == null) return
        val match = classifyFragment(fragment)
        when (match) {
            is InstaFeedMatcher.MatchResult.Excluded -> {
                if (!hidden) {
                    activeBlockedSurface = null
                    audioSilencer.setMuted(false, force = true)
                }
            }
            is InstaFeedMatcher.MatchResult.Feed -> {
                if (hidden) {
                    if (activeBlockedSurface == match.surface) {
                        activeBlockedSurface = null
                        audioSilencer.setMuted(false, force = true)
                    }
                } else {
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

    private fun onFragmentLifecycle(fragment: Any?, method: String) {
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

        val isResume = method == "onResume"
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

        DiagnosticCollector.maybeDump(root, fragment.javaClass.name, origName, modName, parentOrigName, method, match)

        when (match) {
            is InstaFeedMatcher.MatchResult.Excluded -> {
                if (isResume) {
                    activeBlockedSurface = null
                    audioSilencer.setMuted(false, force = true)
                }
            }
            is InstaFeedMatcher.MatchResult.FeedDescendant -> {
                // 如 ClipsTabFragment 内嵌的 ClipsViewerFragment：不叠双层遮罩也不得解除静音；拦截态下隐藏其 SurfaceView 防视频穿透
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
                try {
                    root.setTag(HookAnchors.KEY_FEED_SURFACE, match.surface)
                } catch (_: Throwable) {}
                if (isResume && isFragmentVisibleToUser(fragment)) {
                    activeBlockedSurface = match.surface
                }
                attachKeeper(root, match.surface)
                applyDecisionToRoot(
                    root = root,
                    surface = match.surface,
                    isForegroundEvent = isResume && isFragmentVisibleToUser(fragment),
                    feedLabel = match.label,
                    fragName = origName ?: fragment.javaClass.name
                )
            }
        }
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
        val surface = activeBlockedSurface
        if (surface == null) {
            audioSilencer.setMuted(false, force = force)
            return
        }
        val act = mainActivityRef?.get()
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
            if (r.getTag(HookAnchors.KEY_FEED_SURFACE) == surface && r.isAttachedToWindow && r.isShown) {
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
                            // 仅当前台焦点确实是该被屏蔽页面时才同步静音，绝不让 ViewPager2 后台预加载页面误静音 DM / 搜索视频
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
     * - 仅隐藏当前为 VISIBLE 的信息流子视图与 SurfaceView/TextureView 并标记 KEY_HIDDEN_BY_MODULE；
     * - 临时关闭 SwipeRefreshLayout / RefreshableContainer 下拉刷新，防止在遮罩上下拉出刷新圈。
     */
    private fun hideHostContent(root: ViewGroup, host: ViewGroup, surface: InstaFeedMatcher.FeedSurface) {
        val hideMode = if (host is LinearLayout) View.GONE else View.INVISIBLE
        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i) ?: continue
            if (child.tag == HookAnchors.OVERLAY_TAG) continue
            if (isProtectedChrome(child, surface)) {
                restoreMarkedViewsInTree(child, 0)
                continue
            }
            if (child.visibility == View.VISIBLE) {
                child.setTag(HookAnchors.KEY_HIDDEN_BY_MODULE, true)
                child.visibility = hideMode
            }
            maybeDisableRefreshLayout(child)
        }
        if (host !== root) {
            maybeDisableRefreshLayout(root)
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) ?: continue
                if (child === host || child.tag == HookAnchors.OVERLAY_TAG) continue
                if (isProtectedChrome(child, surface)) {
                    restoreMarkedViewsInTree(child, 0)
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
        findTopBarInSubtree(root, surface, 0)?.let { return it }
        // 若顶栏挂载在 Activity 外层容器（如 @id/action_bar_container 或 @id/main_feed_action_bar_container）
        val decor = try { mainActivityRef?.get()?.window?.decorView as? ViewGroup } catch (_: Throwable) { null }
            ?: return null
        val screenH = decor.resources.displayMetrics.heightPixels
        val found = findTopBarInSubtree(decor, surface, 0) ?: return null
        if (found.visibility != View.VISIBLE || found.height <= 0) return null
        val loc = IntArray(2)
        found.getLocationOnScreen(loc)
        // 只采信真正位于屏幕上部的可见顶栏
        return if (loc[1] + found.height <= screenH / 3) found else null
    }

    private fun findTopBarInSubtree(v: View, surface: InstaFeedMatcher.FeedSurface, depth: Int): View? {
        if (depth > 8 || v.tag == HookAnchors.OVERLAY_TAG) return null
        val idName = entryNameOf(v)?.lowercase().orEmpty()
        val clsName = v.javaClass.name
        val matched = when (surface) {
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
        if (matched && v.visibility == View.VISIBLE) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                val hit = findTopBarInSubtree(c, surface, depth + 1)
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun maybeDisableRefreshLayout(v: View) {
        val cn = v.javaClass.name.lowercase()
        val id = entryNameOf(v)?.lowercase().orEmpty()
        if ((cn.contains("swiperefresh") || cn.contains("refreshlayout") || id.contains("refreshable_container")) && v.isEnabled) {
            try {
                v.setTag(HookAnchors.KEY_DISABLED_REFRESH, true)
                v.isEnabled = false
            } catch (_: Throwable) {}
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

    private fun isFragmentVisibleToUser(fragment: Any): Boolean = try {
        val hidden = (XposedHelpers.callMethod(fragment, "isHidden") as? Boolean) == true
        !hidden
    } catch (_: Throwable) {
        true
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
}
