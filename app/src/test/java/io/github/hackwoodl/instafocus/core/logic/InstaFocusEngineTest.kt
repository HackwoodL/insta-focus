package io.github.hackwoodl.instafocus.core.logic

import io.github.hackwoodl.instafocus.core.i18n.AppStrings
import io.github.hackwoodl.instafocus.core.model.AppLanguage
import io.github.hackwoodl.instafocus.core.model.BlockReason
import io.github.hackwoodl.instafocus.core.model.DailyUsageRecord
import io.github.hackwoodl.instafocus.core.model.FloatingPillMode
import io.github.hackwoodl.instafocus.core.model.GateDecision
import io.github.hackwoodl.instafocus.core.model.ModuleConfig
import io.github.hackwoodl.instafocus.core.model.TimerSnapshot
import io.github.hackwoodl.instafocus.hook.InstaFeedGuard
import io.github.hackwoodl.instafocus.hook.TrackVolumeLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class InstaFocusEngineTest {

    private val defaultConfig = ModuleConfig()

    @Test
    fun defaultsMatchFinalizedDecisions() {
        assertEquals("com.instagram.android", ModuleConfig.TARGET_PACKAGE)
        assertEquals("io.github.hackwoodl.instafocus.config", ModuleConfig.PROVIDER_AUTHORITY)
        assertEquals(15, defaultConfig.defaultSessionMinutes)
        assertEquals(30, defaultConfig.maxSessionMinutes)
        assertEquals(120, defaultConfig.cooldownMinutes)
        assertTrue(defaultConfig.masterEnabled)
        assertTrue(defaultConfig.mutePlayer)
        assertTrue(defaultConfig.hideSearchHint)
        assertTrue(defaultConfig.adaptiveOverlayTheme)
        assertFalse(defaultConfig.showHint)
        assertFalse(defaultConfig.hideReelsTab)
        assertFalse(defaultConfig.hideCreateTab)
        assertFalse(defaultConfig.hideStoriesTray)
        assertFalse(defaultConfig.permanentBlockMode)
        assertEquals(FloatingPillMode.LAST_MINUTE, defaultConfig.floatingPillMode)
        assertEquals(AppLanguage.SYSTEM, defaultConfig.language)
        assertFalse(defaultConfig.dailyLimitEnabled)
        assertFalse(defaultConfig.curfewEnabled)
        assertEquals(listOf(5, 10, 15), ModuleConfig.QUICK_DURATIONS_MIN)
    }

    @Test
    fun startSessionGrants15MinAnd2HourCooldownByDefault() {
        val nowWall = 1_700_000_000_000L
        val nowMono = 500_000L
        val today = DailyUsageRecord("2026-11-30")

        val (snap, granted) = DisciplineEngine.startSession(defaultConfig, 15, today, nowWall, nowMono)
        assertEquals(15, granted)
        assertEquals(nowWall + 15 * 60_000L, snap.browseUntilWallMs)
        assertEquals(nowWall + 135 * 60_000L, snap.cooldownUntilWallMs)

        val during = DisciplineEngine.evaluateGate(
            defaultConfig, snap, today,
            nowWallMs = nowWall + 5 * 60_000L,
            nowElapsedMs = nowMono + 5 * 60_000L,
            minuteOfDay = 12 * 60
        )
        assertTrue(during is GateDecision.Allow)
        assertEquals(10 * 60_000L, (during as GateDecision.Allow).browseRemainingMs)

        val inCooldown = DisciplineEngine.evaluateGate(
            defaultConfig, snap, today,
            nowWallMs = nowWall + 15 * 60_000L + 1000L,
            nowElapsedMs = nowMono + 15 * 60_000L + 1000L,
            minuteOfDay = 12 * 60 + 15
        )
        assertTrue(inCooldown is GateDecision.Block)
        assertEquals(BlockReason.COOLDOWN, (inCooldown as GateDecision.Block).reason)
    }

    @Test
    fun dualClockDefendsAgainstWallClockTamperingAndSurvivesReboot() {
        val nowWall = 1_700_000_000_000L
        val nowMono = 1_000_000L
        val today = DailyUsageRecord("2026-11-30")
        val (snap, _) = DisciplineEngine.startSession(defaultConfig, 15, today, nowWall, nowMono)

        // Setting wall clock backwards 1 hour during break cannot extend break beyond monotonic clock
        val browseLeftTampered = DisciplineEngine.browseRemainingMs(
            snap,
            nowWallMs = nowWall - 3_600_000L,
            nowElapsedMs = nowMono + 14 * 60_000L
        )
        assertEquals(60_000L, browseLeftTampered)

        // Setting wall clock forward 3 hours during cooldown cannot skip cooldown on same boot
        val cdLeftTampered = DisciplineEngine.cooldownRemainingMs(
            snap,
            nowWallMs = nowWall + 3 * 3_600_000L,
            nowElapsedMs = nowMono + 20 * 60_000L
        )
        assertEquals(115 * 60_000L, cdLeftTampered)

        // After device reboot (nowElapsedMs < sessionStartedElapsedMs), falls back to wall clock
        val cdAfterReboot = DisciplineEngine.cooldownRemainingMs(
            snap,
            nowWallMs = nowWall + 35 * 60_000L,
            nowElapsedMs = 30_000L
        )
        assertEquals(100 * 60_000L, cdAfterReboot)
    }

    @Test
    fun earlyEndLocksImmediatelyAndStartsFullCooldown() {
        val nowWall = 1_700_000_000_000L
        val nowMono = 100_000L
        val today = DailyUsageRecord("2026-11-30")

        val (snap, _) = DisciplineEngine.startSession(defaultConfig, 15, today, nowWall, nowMono)
        val stopWall = nowWall + 4 * 60_000L
        val stopMono = nowMono + 4 * 60_000L

        val settlement = DisciplineEngine.settleSession(defaultConfig, snap, stopWall, stopMono, endedEarly = true)
        assertTrue(settlement.endedEarly)
        assertEquals(4, settlement.actualMinutes)
        assertEquals(stopWall + 120 * 60_000L, settlement.updatedSnapshot.cooldownUntilWallMs)

        // Ending within 10 seconds records 0 actual minutes
        val quickSettlement = DisciplineEngine.settleSession(
            defaultConfig, snap, nowWall + 10_000L, nowMono + 10_000L, endedEarly = true
        )
        assertEquals(0, quickSettlement.actualMinutes)
    }

    @Test
    fun overnightAndDaytimeCurfewAndDailyLimitsWorkWhenEnabled() {
        val overnightCfg = defaultConfig.copy(curfewEnabled = true, curfewStartMinute = 23 * 60, curfewEndMinute = 7 * 60)
        val overnightHit = DisciplineEngine.evaluateGate(
            overnightCfg, TimerSnapshot(), DailyUsageRecord("2026-11-30"),
            nowWallMs = 1_700_000_000_000L, nowElapsedMs = 1000L, minuteOfDay = 1 * 60
        ) as GateDecision.Block
        assertEquals(BlockReason.CURFEW, overnightHit.reason)

        assertTrue(DisciplineEngine.isInCurfew(10 * 60, 9 * 60, 12 * 60))
        assertFalse(DisciplineEngine.isInCurfew(12 * 60, 9 * 60, 12 * 60))
        assertFalse(DisciplineEngine.isInCurfew(10 * 60, 10 * 60, 10 * 60))

        val limitCfg = defaultConfig.copy(dailyLimitEnabled = true, dailyMaxMinutes = 25, dailyMaxSessions = 2)
        val usageSessionsFull = DailyUsageRecord("2026-11-30", sessionsCount = 2, browsedMinutes = 20)
        val sessDecision = DisciplineEngine.evaluateGate(
            limitCfg, TimerSnapshot(), usageSessionsFull, 1000L, 1000L, 12 * 60
        ) as GateDecision.Block
        assertEquals(BlockReason.DAILY_SESSIONS_EXCEEDED, sessDecision.reason)

        val usageMinFull = DailyUsageRecord("2026-11-30", sessionsCount = 1, browsedMinutes = 25)
        val minDecision = DisciplineEngine.evaluateGate(
            limitCfg, TimerSnapshot(), usageMinFull, 1000L, 1000L, 12 * 60
        ) as GateDecision.Block
        assertEquals(BlockReason.DAILY_MINUTES_EXCEEDED, minDecision.reason)

        val usagePartial = DailyUsageRecord("2026-11-30", sessionsCount = 1, browsedMinutes = 18)
        val readyPartial = DisciplineEngine.evaluateGate(
            limitCfg, TimerSnapshot(), usagePartial, 1000L, 1000L, 12 * 60
        ) as GateDecision.Block
        assertEquals(BlockReason.READY_TO_BROWSE, readyPartial.reason)
        assertEquals(7, readyPartial.allowedMaxMinutes)
    }

    @Test
    fun anchoredEarlyEndPreservesExactStopTimestampAcrossDelayedResumeAndReboot() {
        val t0Wall = 1_700_000_000_000L
        val t0Mono = 500_000L
        val today = DailyUsageRecord("2026-11-30")
        val (snap, _) = DisciplineEngine.startSession(defaultConfig, 15, today, t0Wall, t0Mono)

        val reqWall = t0Wall + 3 * 60_000L
        val lateResumeWall = t0Wall + 25 * 60_000L
        val lateResumeMono = t0Mono + 25 * 60_000L

        val (anchorWall, anchorMono) = DisciplineEngine.anchorEarlyEndTime(snap, reqWall, lateResumeWall, lateResumeMono)
        assertEquals(reqWall, anchorWall)
        assertEquals(t0Mono + 3 * 60_000L, anchorMono)

        val settlement = DisciplineEngine.settleSession(defaultConfig, snap, anchorWall, anchorMono, endedEarly = true)
        assertEquals(3, settlement.actualMinutes)
        assertEquals(reqWall + 120 * 60_000L, settlement.updatedSnapshot.cooldownUntilWallMs)
        assertEquals(t0Mono + 123 * 60_000L, settlement.updatedSnapshot.cooldownUntilElapsedMs)

        val cdLeft = DisciplineEngine.cooldownRemainingMs(settlement.updatedSnapshot, lateResumeWall, lateResumeMono)
        assertEquals(98 * 60_000L, cdLeft)

        val (rebootAnchorWall, rebootAnchorMono) = DisciplineEngine.anchorEarlyEndTime(snap, reqWall, lateResumeWall, 20_000L)
        assertEquals(reqWall, rebootAnchorWall)
        val rebootSettle = DisciplineEngine.settleSession(defaultConfig, snap, rebootAnchorWall, rebootAnchorMono, endedEarly = true)
        assertEquals(0L, rebootSettle.updatedSnapshot.cooldownUntilElapsedMs)
        assertEquals(98 * 60_000L, DisciplineEngine.cooldownRemainingMs(rebootSettle.updatedSnapshot, lateResumeWall, t0Mono + 999_000L))
    }

    @Test
    fun dayResetHourAndStreakCountActiveDaysOnly() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val cal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.NOVEMBER, 30, 2, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        assertEquals("2026-11-29", DisciplineEngine.computeDayKey(cal.timeInMillis, 4, tz))

        val records = listOf(
            DailyUsageRecord("2026-11-30", interceptedCount = 3),
            DailyUsageRecord("2026-11-29"),
            DailyUsageRecord("2026-11-28")
        )
        assertEquals(1, DisciplineEngine.computeStreakDays(records, defaultConfig))
    }

    @Test
    fun permanentBlockModeIsOffByDefaultAndOverridesActiveBreakImmediately() {
        assertFalse(defaultConfig.permanentBlockMode)

        val nowWall = 1_700_000_000_000L
        val nowMono = 500_000L
        val today = DailyUsageRecord("2026-11-30")
        val (activeSnap, _) = DisciplineEngine.startSession(defaultConfig, 15, today, nowWall, nowMono)

        val permCfg = defaultConfig.copy(timerEnabled = false)
        assertTrue(permCfg.permanentBlockMode)
        val decision = DisciplineEngine.evaluateGate(
            permCfg, activeSnap, today,
            nowWallMs = nowWall + 2 * 60_000L,
            nowElapsedMs = nowMono + 2 * 60_000L,
            minuteOfDay = 12 * 60
        ) as GateDecision.Block
        assertEquals(BlockReason.TIMER_DISABLED, decision.reason)
        assertFalse(decision.canStartBrowse)

        val settlement = DisciplineEngine.settleSession(
            permCfg, activeSnap,
            nowWallMs = nowWall + 2 * 60_000L,
            nowElapsedMs = nowMono + 2 * 60_000L,
            endedEarly = true
        )
        val afterTurningOffPerm = DisciplineEngine.evaluateGate(
            defaultConfig, settlement.updatedSnapshot, today,
            nowWallMs = nowWall + 3 * 60_000L,
            nowElapsedMs = nowMono + 3 * 60_000L,
            minuteOfDay = 12 * 60
        ) as GateDecision.Block
        assertEquals(BlockReason.COOLDOWN, afterTurningOffPerm.reason)
    }

    @Test
    fun instaFeedMatcherShieldsThreePassiveSurfacesAndProtectsActiveScreens() {
        // Main host activity matching (ModalActivity must NOT match!)
        assertTrue(InstaFeedMatcher.isMainHostActivityName("com.instagram.mainactivity.InstagramMainActivity"))
        assertTrue(InstaFeedMatcher.isMainHostActivityName("com.instagram.android.activity.MainTabActivity"))
        assertFalse(InstaFeedMatcher.isMainHostActivityName("com.instagram.modal.ModalActivity"))
        assertFalse(InstaFeedMatcher.isMainHostActivityName("com.instagram.modal.TransparentModalActivity"))
        assertFalse(InstaFeedMatcher.isMainHostActivityName("com.instagram.direct.share.handler.DirectShareHandlerActivity"))

        // Shell containers must never be overlaid directly
        assertTrue(InstaFeedMatcher.isShellContainerName("X.04Zy", originalName = "IgTabHostFragment"))
        assertTrue(InstaFeedMatcher.isShellContainerName("X.0c0v", originalName = "MainFeedFeedSwitcherHostFragment"))
        assertFalse(InstaFeedMatcher.isShellContainerName("X.06HA", originalName = "MainFeedFragment"))
        assertEquals(
            InstaFeedMatcher.MatchResult.NonFeed,
            InstaFeedMatcher.classify("X.04Zy", originalName = "IgTabHostFragment")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.NonFeed,
            InstaFeedMatcher.classify("X.0c0v", originalName = "MainFeedFeedSwitcherHostFragment", moduleName = "feed_timeline")
        )

        // 1. Home Feed (obfuscated X.06HA with Redex originalName MainFeedFragment)
        assertEquals(
            InstaFeedMatcher.MatchResult.Feed(InstaFeedMatcher.FeedSurface.HOME_FEED, "首页"),
            InstaFeedMatcher.classify("X.06HA", originalName = "MainFeedFragment", moduleName = "feed_timeline")
        )
        // Fallback when __redex_internal_original_name is absent
        assertEquals(
            InstaFeedMatcher.MatchResult.Feed(InstaFeedMatcher.FeedSurface.HOME_FEED, "首页"),
            InstaFeedMatcher.classify("X.99ZZ", originalName = null, moduleName = "feed_timeline")
        )

        // 2. Reels Tab (ClipsTabFragment + nested ClipsViewerFragment)
        assertEquals(
            InstaFeedMatcher.MatchResult.Feed(InstaFeedMatcher.FeedSurface.REELS_TAB, "Reels"),
            InstaFeedMatcher.classify("X.0Bdy", originalName = "ClipsTabFragment", moduleName = "clips_viewer_clips_tab")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.FeedDescendant(InstaFeedMatcher.FeedSurface.REELS_TAB),
            InstaFeedMatcher.classify(
                "X.0AHG",
                originalName = "ClipsViewerFragment",
                moduleName = "clips_viewer_clips_tab",
                ancestorFeedSurface = InstaFeedMatcher.FeedSurface.REELS_TAB
            )
        )
        // Standalone ClipsViewerFragment when opened directly as Reels tab
        assertEquals(
            InstaFeedMatcher.MatchResult.Feed(InstaFeedMatcher.FeedSurface.REELS_TAB, "Reels"),
            InstaFeedMatcher.classify("X.0AHG", originalName = "ClipsViewerFragment", moduleName = "clips_viewer_clips_tab")
        )

        // 3. Explore Page (ExploreFragment)
        assertEquals(
            InstaFeedMatcher.MatchResult.Feed(InstaFeedMatcher.FeedSurface.EXPLORE_FEED, "发现"),
            InstaFeedMatcher.classify("X.0GGz", originalName = "ExploreFragment", moduleName = "explore_popular")
        )

        // 4. CRITICAL PROTECTED SCREENS: Single Reels from DM / Search / Profile / Notifications / UNKNOWN MUST be Excluded!
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.0AHG", originalName = "ClipsViewerFragment", moduleName = "clips_viewer_direct")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.0AHG", originalName = "ClipsViewerFragment", moduleName = "clips_viewer_serp_top_clips_unit")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.0AHG", originalName = "ClipsViewerFragment", moduleName = "clips_viewer_clips_profile")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.0AHG", originalName = "ClipsViewerFragment", moduleName = "clips_viewer_newsfeed_you")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.0AHG", originalName = "ClipsViewerFragment", moduleName = "UNKNOWN")
        )

        // Active Search Typeahead & SERP Search Results MUST be Excluded (even if mistakenly parented under Explore)
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify(
                "X.0F6e",
                originalName = "SingleSearchTypeaheadTabFragment",
                moduleName = "blended_search",
                ancestorFeedSurface = InstaFeedMatcher.FeedSurface.EXPLORE_FEED
            )
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.0HNB", originalName = "CompositeSerpTabbedFragment", moduleName = "serp_top")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.0D1W", originalName = "ForYouSerpGridFragment", moduleName = "serp_for_you")
        )

        // Direct Messages (DM), disappearing DM videos, Profile, Notifications, Comments, Single Post Detail MUST be Excluded
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.01Mn", originalName = "DirectInboxFragment", moduleName = "direct_inbox")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.07B5", originalName = "DirectThreadFragment", moduleName = "direct_thread")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.09AA", originalName = "DirectVisualMessageViewerFragment", moduleName = "direct_story_playback")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.09AB", originalName = "DirectThreadSharedMediaFragment", moduleName = "direct_thread_info")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.09AC", originalName = "CommentListBottomsheetFragment", moduleName = "comments_v2")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.09AD", originalName = "SearchFragment", moduleName = "search")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("com.instagram.profile.fragment.UserDetailFragment", moduleName = "self_profile")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("com.instagram.newsfeed.fragment.NewsfeedFragment", moduleName = "newsfeed_you")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("X.0GGo", originalName = "SingleMediaFeedFragment", moduleName = "feed_contextual_profile")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Excluded,
            InstaFeedMatcher.classify("instagram.features.feed.contextualfeed.ContextualFeedFragment", moduleName = "feed_contextual_direct")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Feed(InstaFeedMatcher.FeedSurface.HOME_FEED, "首页"),
            InstaFeedMatcher.classify("X.06HA", originalName = "MainFeedFragment", moduleName = "feed_timeline_following")
        )
        assertEquals(
            InstaFeedMatcher.MatchResult.Feed(InstaFeedMatcher.FeedSurface.REELS_TAB, "Reels"),
            InstaFeedMatcher.classify("X.0AHG", originalName = "ClipsViewerFragment", moduleName = "clips_viewer_clips_tab_homecoming")
        )
    }

    @Test
    fun bottomBarMatcherClassifiesRealV457TabsAndProtectsCoreTabs() {
        assertTrue(InstaBottomBarMatcher.isBottomBarContainerId("tab_bar"))
        assertTrue(InstaBottomBarMatcher.isBottomBarContainerId("bottom_navigation_bar"))
        assertFalse(InstaBottomBarMatcher.isBottomBarContainerId("refreshable_container"))

        assertEquals(BottomTabKind.HOME, InstaBottomBarMatcher.classifyTab("feed_tab", "Home"))
        assertEquals(BottomTabKind.SEARCH, InstaBottomBarMatcher.classifyTab("search_tab", "Search and explore"))
        assertEquals(BottomTabKind.REELS, InstaBottomBarMatcher.classifyTab("clips_tab", "Reels"))
        assertEquals(BottomTabKind.CREATE, InstaBottomBarMatcher.classifyTab("creation_tab", "Create"))
        assertEquals(BottomTabKind.CREATE, InstaBottomBarMatcher.classifyTab("share_tab", "New post"))
        assertEquals(BottomTabKind.DIRECT, InstaBottomBarMatcher.classifyTab("direct_tab", "Messages"))
        assertEquals(BottomTabKind.PROFILE, InstaBottomBarMatcher.classifyTab("profile_tab", "Profile"))
        assertEquals(BottomTabKind.NEWS, InstaBottomBarMatcher.classifyTab("news_tab", "Notifications"))

        // Enum name fallback
        assertEquals(BottomTabKind.REELS, InstaBottomBarMatcher.classifyTab(null, null, "CLIPS"))
        assertEquals(BottomTabKind.HOME, InstaBottomBarMatcher.classifyTab(null, null, "FEED"))

        // Strict protection of Home, Search, Direct, Profile, News even when all hide toggles are ON
        val allHideCfg = defaultConfig.copy(hideReelsTab = true, hideCreateTab = true)
        assertTrue(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.REELS, allHideCfg))
        assertTrue(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.CREATE, allHideCfg))
        assertFalse(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.HOME, allHideCfg))
        assertFalse(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.SEARCH, allHideCfg))
        assertFalse(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.DIRECT, allHideCfg))
        assertFalse(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.PROFILE, allHideCfg))
        assertFalse(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.NEWS, allHideCfg))

        // Master toggle off restores hidden tabs
        val pausedCfg = allHideCfg.copy(masterEnabled = false)
        assertFalse(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.REELS, pausedCfg))
        assertFalse(InstaBottomBarMatcher.shouldHideTab(BottomTabKind.CREATE, pausedCfg))

        // Unmute classification for safe tabs
        assertTrue(InstaBottomBarMatcher.isAlwaysUnmutedTab(BottomTabKind.DIRECT))
        assertTrue(InstaBottomBarMatcher.isAlwaysUnmutedTab(BottomTabKind.PROFILE))
        assertTrue(InstaBottomBarMatcher.isAlwaysUnmutedTab(BottomTabKind.NEWS))
        assertFalse(InstaBottomBarMatcher.isAlwaysUnmutedTab(BottomTabKind.HOME))
        assertFalse(InstaBottomBarMatcher.isAlwaysUnmutedTab(BottomTabKind.REELS))
    }

    @Test
    fun exploreSearchHintPolicyPreservesNeutralPlaceholderAndCleansRotatingPrompts() {
        assertTrue(InstaSearchHintPolicy.shouldCleanExploreHints(defaultConfig))
        assertFalse(InstaSearchHintPolicy.shouldCleanExploreHints(defaultConfig.copy(hideSearchHint = false)))
        assertFalse(InstaSearchHintPolicy.shouldCleanExploreHints(defaultConfig.copy(masterEnabled = false)))

        assertTrue(InstaSearchHintPolicy.isNeutralPlaceholder("Search"))
        assertTrue(InstaSearchHintPolicy.isNeutralPlaceholder("搜索"))
        assertFalse(InstaSearchHintPolicy.isNeutralPlaceholder("Ask Meta AI or Search"))
        assertFalse(InstaSearchHintPolicy.isNeutralPlaceholder("Trending reels today"))

        assertFalse(InstaSearchHintPolicy.shouldReplaceHintList(emptyList()))
        assertFalse(InstaSearchHintPolicy.shouldReplaceHintList(listOf("Search")))
        assertFalse(InstaSearchHintPolicy.shouldReplaceHintList(listOf("搜索")))
        assertTrue(InstaSearchHintPolicy.shouldReplaceHintList(listOf("Ask Meta AI or Search")))
        assertTrue(InstaSearchHintPolicy.shouldReplaceHintList(listOf("Search", "Trending topic")))

        assertTrue(InstaSearchHintPolicy.isExploreSearchHintViewId("action_bar_search_hints_text_layout"))
        assertTrue(InstaSearchHintPolicy.isExploreSearchHintViewId("action_bar_search_edit_text"))
        assertFalse(InstaSearchHintPolicy.isExploreSearchHintViewId("reply_bar_edittext"))
    }

    @Test
    fun swipeTransitionRangeDetectsMidFlightAndStopsWhenSettled() {
        assertFalse(InstaFeedGuard.isSwipeInTransition(0f))
        assertFalse(InstaFeedGuard.isSwipeInTransition(0.01f))
        assertFalse(InstaFeedGuard.isSwipeInTransition(-0.01f))
        assertTrue(InstaFeedGuard.isSwipeInTransition(0.02f))
        assertTrue(InstaFeedGuard.isSwipeInTransition(0.5f))
        assertTrue(InstaFeedGuard.isSwipeInTransition(-0.5f))
        assertTrue(InstaFeedGuard.isSwipeInTransition(0.98f))
        assertTrue(InstaFeedGuard.isSwipeInTransition(-0.98f))
        assertFalse(InstaFeedGuard.isSwipeInTransition(0.99f))
        assertFalse(InstaFeedGuard.isSwipeInTransition(1.0f))
        assertFalse(InstaFeedGuard.isSwipeInTransition(-1.0f))
        assertFalse(InstaFeedGuard.isSwipeInTransition(1.05f))
        assertFalse(InstaFeedGuard.isSwipeInTransition(Float.NaN))
    }

    @Test
    fun swipeSettleScheduleKeeps460msCheckAndCapsSlowSpringRetries() {
        // After 180ms (index 0): ALWAYS schedule the 460ms (+280ms) check while foreground,
        // even if frame jank delayed spring movement so pos is still 0f or 1f
        assertEquals(280L, InstaFeedGuard.nextSwipeSettleDelayMs(0, 0.0f, isForeground = true))
        assertEquals(280L, InstaFeedGuard.nextSwipeSettleDelayMs(0, 1.0f, isForeground = true))
        assertEquals(280L, InstaFeedGuard.nextSwipeSettleDelayMs(0, 0.5f, isForeground = true))
        assertEquals(280L, InstaFeedGuard.nextSwipeSettleDelayMs(0, null, isForeground = true))
        assertNull(InstaFeedGuard.nextSwipeSettleDelayMs(0, 0.5f, isForeground = false))

        // After 460ms (index 1): zero polling when settled, +250ms when still mid-flight
        assertNull(InstaFeedGuard.nextSwipeSettleDelayMs(1, 0.0f, isForeground = true))
        assertNull(InstaFeedGuard.nextSwipeSettleDelayMs(1, 1.0f, isForeground = true))
        assertNull(InstaFeedGuard.nextSwipeSettleDelayMs(1, null, isForeground = true))
        assertEquals(250L, InstaFeedGuard.nextSwipeSettleDelayMs(1, 0.45f, isForeground = true))

        // After 710ms (index 2): up to 1 more +250ms check if still mid-flight, else stop
        assertEquals(250L, InstaFeedGuard.nextSwipeSettleDelayMs(2, -0.05f, isForeground = true))
        assertNull(InstaFeedGuard.nextSwipeSettleDelayMs(2, 0.0f, isForeground = true))

        // After 960ms (index 3): hard cap reached, never polls indefinitely
        assertNull(InstaFeedGuard.nextSwipeSettleDelayMs(3, 0.5f, isForeground = true))
    }

    @Test
    fun audioTrackVolumeLedgerPreservesIntendedVolumeAcrossNestedSetStereoVolume() {
        val ledger = TrackVolumeLedger<Any>()
        val loudTrack = Any()
        val silentAutoplayTrack = Any()
        val stereoDirectTrack = Any()

        ledger.ensureTracked(loudTrack, 1f)
        ledger.ensureTracked(silentAutoplayTrack, 1f)
        ledger.ensureTracked(stereoDirectTrack, 1f)

        // Simulate AOSP AudioTrack#setVolume(0.85f) rewritten to 0f while muted,
        // which internally calls setStereoVolume(0f, 0f) before setVolume exits.
        ledger.onSetVolumeEnter(loudTrack, 0.85f)
        ledger.onSetStereoVolume(loudTrack, 0f)
        ledger.onSetVolumeExit()

        // Simulate host explicitly muting a silent autoplay track to 0f.
        ledger.onSetVolumeEnter(silentAutoplayTrack, 0f)
        ledger.onSetStereoVolume(silentAutoplayTrack, 0f)
        ledger.onSetVolumeExit()

        // Simulate direct host call to deprecated setStereoVolume(0.6f, 0.6f) while muted.
        ledger.onSetStereoVolume(stereoDirectTrack, 0.6f)

        val map = ledger.snapshot().toMap()
        assertEquals(0.85f, map[loudTrack]!!, 0.0001f)
        assertEquals(0f, map[silentAutoplayTrack]!!, 0.0001f)
        assertEquals(0.6f, map[stereoDirectTrack]!!, 0.0001f)

        ledger.remove(loudTrack)
        assertFalse(ledger.snapshot().any { it.first === loudTrack })
    }

    @Test
    fun configSanitizationClampsOutOfRangeValues() {
        val dirty = ModuleConfig(
            defaultSessionMinutes = 999,
            maxSessionMinutes = 3,
            cooldownMinutes = -50,
            dailyMaxMinutes = 2,
            dailyMaxSessions = 0,
            dayResetHour = 99,
            curfewStartMinute = -5,
            curfewEndMinute = 9999,
            customQuote = "   "
        ).sanitized()
        assertEquals(5, dirty.maxSessionMinutes)
        assertEquals(5, dirty.defaultSessionMinutes)
        assertEquals(0, dirty.cooldownMinutes)
        assertEquals(5, dirty.dailyMaxMinutes)
        assertEquals(1, dirty.dailyMaxSessions)
        assertEquals(23, dirty.dayResetHour)
        assertEquals(0, dirty.curfewStartMinute)
        assertEquals(1439, dirty.curfewEndMinute)
        assertEquals(ModuleConfig.DEFAULT_QUOTE, dirty.customQuote)
    }

    @Test
    fun bilingualStringsFormatProperlyAndContainNoMiddleDots() {
        val zh = AppStrings.of(AppLanguage.ZH)
        val en = AppStrings.of(AppLanguage.EN)
        assertFalse(AppLanguage.SYSTEM.resolveIsEnglish(Locale.SIMPLIFIED_CHINESE))
        assertTrue(AppLanguage.SYSTEM.resolveIsEnglish(Locale.US))
        assertEquals("2 小时", zh.formatDuration(120))
        assertEquals("2h", en.formatDuration(120))
        assertEquals("Who did you open Instagram to message or search for?", en.resolveQuote(ModuleConfig.DEFAULT_QUOTE))
        assertEquals("发现页推荐流已屏蔽", zh.overlayTitleFor(InstaFeedMatcher.FeedSurface.EXPLORE_FEED))
        assertEquals("Reels Feed Blocked", en.overlayTitleFor(InstaFeedMatcher.FeedSurface.REELS_TAB))

        val badChars = listOf('\u00B7', '\u2022', '\u30FB', '\u2027')
        for (bundle in listOf(zh, en)) {
            for (field in AppStrings::class.java.declaredFields) {
                field.isAccessible = true
                when (val v = field.get(bundle)) {
                    is String -> {
                        for (bad in badChars) {
                            assertFalse("Forbidden dot in ${field.name}: $v", v.contains(bad))
                        }
                    }
                    is List<*> -> {
                        for (item in v) {
                            if (item is String) {
                                for (bad in badChars) {
                                    assertFalse("Forbidden dot in ${field.name}: $item", item.contains(bad))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
