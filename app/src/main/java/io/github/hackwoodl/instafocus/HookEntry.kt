package io.github.hackwoodl.instafocus

import android.os.Process
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.hackwoodl.instafocus.core.model.ModuleConfig
import io.github.hackwoodl.instafocus.hook.HostBridgeClient
import io.github.hackwoodl.instafocus.hook.InstaAudioSilencer
import io.github.hackwoodl.instafocus.hook.InstaBottomBarGuard
import io.github.hackwoodl.instafocus.hook.InstaFeedGuard
import io.github.hackwoodl.instafocus.hook.InstaSearchBarGuard
import io.github.hackwoodl.instafocus.hook.InstaStoriesGuard
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LSPosed / Xposed 模块主入口（经典 API 82，兼容 LSPosed v1.9 至 v2.x 与 Android 8.1 至 17）。
 * 仅在 Instagram 主进程（com.instagram.android）安装一次 Hook，彻底跳过 :mqtt / :fbns / :AsyncScriptingProcess / :sandboxed_process 等子进程与同进程二次注入。
 */
class HookEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != ModuleConfig.TARGET_PACKAGE) return
        if (lpparam.processName != ModuleConfig.TARGET_PACKAGE) return

        if (!INSTALLED.compareAndSet(false, true)) {
            XLog.d("检测到同进程重复 handleLoadPackage，已幂等跳过 pid=${Process.myPid()}")
            return
        }

        try {
            // 优先通过 LSPosed XSharedPreferences 预加载配置并立即应用日志策略（零 IPC、零自启动）
            HostBridgeClient.preloadConfig()
            XLog.i("InstaFocus v${BuildConfig.VERSION_NAME} 注入 Instagram 主进程 pid=${Process.myPid()}")
            val silencer = InstaAudioSilencer()
            silencer.install()

            val bottomBarGuard = InstaBottomBarGuard()
            val searchBarGuard = InstaSearchBarGuard()
            val storiesGuard = InstaStoriesGuard()
            val feedGuard = InstaFeedGuard(
                audioSilencer = silencer,
                bottomBarGuard = bottomBarGuard,
                searchBarGuard = searchBarGuard,
                storiesGuard = storiesGuard
            )
            bottomBarGuard.onTabSelectionChanged = { tabKind ->
                feedGuard.onBottomTabChanged(tabKind)
            }
            bottomBarGuard.isCurrentlyOnReelsSurface = {
                feedGuard.isReelsSurfaceForeground()
            }

            bottomBarGuard.install(lpparam.classLoader)
            searchBarGuard.install(lpparam.classLoader)
            feedGuard.install(lpparam.classLoader)
        } catch (t: Throwable) {
            XLog.e("主入口安装 Hook 异常（已忽略，不影响 Instagram 运行）", t)
        }
    }

    companion object {
        private val INSTALLED = AtomicBoolean(false)
    }
}
