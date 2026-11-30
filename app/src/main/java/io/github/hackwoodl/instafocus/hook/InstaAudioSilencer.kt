package io.github.hackwoodl.instafocus.hook

import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.hackwoodl.instafocus.XLog
import java.util.WeakHashMap

/**
 * Instagram 焦点门控静音引擎（主进程纯客户端音量与焦点控制）：
 * 1. android.media.AudioTrack（覆盖 HeroPlayer / ExoPlayer DefaultAudioSink 在主进程内的全部音轨，含 AudioTrack.Builder.build()）；
 * 2. android.media.MediaPlayer（覆盖 Reels 环境音 / 预览等辅助播放器，含 release 释放态清理）；
 * 3. android.media.AudioManager#requestAudioFocus（屏蔽态下拒绝隐藏视频抢占音频焦点，避免后台打断音乐或播客 App）。
 *
 * 精确记录宿主为每条音轨设置的原始目标音量：
 * - 切入 DM 私信视频、搜索结果视频、个人主页或单条帖子/Reels 详情页时仅按各音轨原始目标音量恢复，
 *   绝不会把首页原本静音自动播放（0f）的背景视频误恢复为 1f 造成漏音。
 */
class InstaAudioSilencer {

    @Volatile var muted: Boolean = false
        private set

    private val trackLedger = TrackVolumeLedger<AudioTrack>()
    private val mediaPlayers = WeakHashMap<MediaPlayer, Pair<Float, Float>>()
    private val applyingSelf = ThreadLocal<Boolean>()
    @Volatile private var lastEnforceMono = 0L

    fun install() {
        installAudioTrackHooks()
        installMediaPlayerHooks()
        installAudioFocusHooks()
    }

    fun setMuted(mute: Boolean, force: Boolean = false) {
        val stateChanged = muted != mute
        muted = mute
        val nowMono = SystemClock.elapsedRealtime()
        if (!stateChanged && !force && (nowMono - lastEnforceMono) < ENFORCE_THROTTLE_MS) {
            return
        }
        lastEnforceMono = nowMono
        if (mute) {
            enforceMuteAll()
        } else {
            restoreAll()
        }
    }

    private fun installAudioTrackHooks() {
        try {
            XposedBridge.hookAllConstructors(AudioTrack::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val t = param.thisObject as? AudioTrack ?: return
                    trackLedger.ensureTracked(t, 1f)
                    if (muted) applyTrackVolume(t, 0f)
                }
            })

            try {
                XposedBridge.hookAllMethods(AudioTrack.Builder::class.java, "build", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val t = param.result as? AudioTrack ?: return
                        trackLedger.ensureTracked(t, 1f)
                        if (muted) applyTrackVolume(t, 0f)
                    }
                })
            } catch (_: Throwable) {}

            XposedBridge.hookAllMethods(AudioTrack::class.java, "play", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val t = param.thisObject as? AudioTrack ?: return
                    trackLedger.ensureTracked(t, 1f)
                    if (muted) applyTrackVolume(t, 0f)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val t = param.thisObject as? AudioTrack ?: return
                    if (muted) applyTrackVolume(t, 0f)
                }
            })

            XposedBridge.hookAllMethods(AudioTrack::class.java, "release", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val t = param.thisObject as? AudioTrack ?: return
                    trackLedger.remove(t)
                }
            })

            // AOSP AudioTrack#setVolume(float) 内部直接委托给 setStereoVolume(gain, gain)；
            // 静音态改写参数为 0f 后必须通过嵌套深度守卫屏蔽内部 setStereoVolume(0f, 0f) 对原目标音量的覆写。
            try {
                XposedBridge.hookAllMethods(AudioTrack::class.java, "setVolume", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (applyingSelf.get() == true) return
                        val t = param.thisObject as? AudioTrack ?: return
                        val args = param.args ?: return
                        param.setObjectExtra(EXTRA_TRACKED_SET_VOLUME, true)
                        trackLedger.onSetVolumeEnter(t, extractMaxFloatVolume(args))
                        if (!muted) return
                        for (i in args.indices) {
                            if (args[i] is Float) args[i] = 0f
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.getObjectExtra(EXTRA_TRACKED_SET_VOLUME) == true) {
                            trackLedger.onSetVolumeExit()
                        }
                    }
                })
            } catch (_: Throwable) {}

            try {
                XposedBridge.hookAllMethods(AudioTrack::class.java, "setStereoVolume", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (applyingSelf.get() == true) return
                        val t = param.thisObject as? AudioTrack ?: return
                        val args = param.args ?: return
                        trackLedger.onSetStereoVolume(t, extractMaxFloatVolume(args))
                        if (!muted) return
                        for (i in args.indices) {
                            if (args[i] is Float) args[i] = 0f
                        }
                    }
                })
            } catch (_: Throwable) {}
            XLog.i("已挂 AudioTrack 静音钩子（覆盖 ExoPlayer / HeroPlayer 主进程音轨，保留原音轨意图音量）")
        } catch (t: Throwable) {
            XLog.e("挂载 AudioTrack Hook 失败", t)
        }
    }

    private fun installMediaPlayerHooks() {
        try {
            XposedBridge.hookAllConstructors(MediaPlayer::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val mp = param.thisObject as? MediaPlayer ?: return
                    synchronized(mediaPlayers) { mediaPlayers.putIfAbsent(mp, 1f to 1f) }
                    if (muted) applyMediaPlayerVolume(mp, 0f, 0f)
                }
            })

            for (m in listOf("start", "prepare", "prepareAsync")) {
                try {
                    XposedBridge.hookAllMethods(MediaPlayer::class.java, m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val mp = param.thisObject as? MediaPlayer ?: return
                            synchronized(mediaPlayers) { mediaPlayers.putIfAbsent(mp, 1f to 1f) }
                            if (muted) applyMediaPlayerVolume(mp, 0f, 0f)
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            val mp = param.thisObject as? MediaPlayer ?: return
                            if (muted) applyMediaPlayerVolume(mp, 0f, 0f)
                        }
                    })
                } catch (_: Throwable) {}
            }

            XposedBridge.hookAllMethods(MediaPlayer::class.java, "setVolume", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (applyingSelf.get() == true) return
                    val mp = param.thisObject as? MediaPlayer ?: return
                    val args = param.args ?: return
                    if (args.size >= 2 && args[0] is Float && args[1] is Float) {
                        val l = (args[0] as Float).coerceIn(0f, 1f)
                        val r = (args[1] as Float).coerceIn(0f, 1f)
                        synchronized(mediaPlayers) { mediaPlayers[mp] = l to r }
                    }
                    if (!muted) return
                    for (i in args.indices) {
                        if (args[i] is Float) args[i] = 0f
                    }
                }
            })

            XposedBridge.hookAllMethods(MediaPlayer::class.java, "release", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val mp = param.thisObject as? MediaPlayer ?: return
                    synchronized(mediaPlayers) { mediaPlayers.remove(mp) }
                }
            })

            XLog.i("已挂 MediaPlayer 辅助静音钩子")
        } catch (t: Throwable) {
            XLog.e("挂载 MediaPlayer Hook 失败", t)
        }
    }

    private fun installAudioFocusHooks() {
        try {
            XposedBridge.hookAllMethods(AudioManager::class.java, "requestAudioFocus", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (muted) {
                        param.result = AudioManager.AUDIOFOCUS_REQUEST_FAILED
                    }
                }
            })
            XLog.i("已挂 AudioManager#requestAudioFocus 焦点门控钩子（防隐藏视频打断后台音乐）")
        } catch (t: Throwable) {
            XLog.d("挂载 AudioManager 焦点钩子失败（已忽略）: ${t.message}")
        }
    }

    private fun enforceMuteAll() {
        snapshotTracks().forEach { (track, _) -> applyTrackVolume(track, 0f) }
        snapshotPlayers().forEach { (mp, _) -> applyMediaPlayerVolume(mp, 0f, 0f) }
    }

    private fun restoreAll() {
        snapshotTracks().forEach { (track, intendedVol) -> applyTrackVolume(track, intendedVol) }
        snapshotPlayers().forEach { (mp, intendedPair) ->
            applyMediaPlayerVolume(mp, intendedPair.first, intendedPair.second)
        }
    }

    private fun applyTrackVolume(track: AudioTrack, vol: Float) {
        applyingSelf.set(true)
        try {
            if (track.state != AudioTrack.STATE_UNINITIALIZED) {
                var ok = false
                try {
                    XposedHelpers.callMethod(track, "setVolume", vol)
                    ok = true
                } catch (_: Throwable) {}
                if (!ok) {
                    try {
                        XposedHelpers.callMethod(track, "setStereoVolume", vol, vol)
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {
        } finally {
            applyingSelf.set(false)
        }
    }

    private fun applyMediaPlayerVolume(mp: MediaPlayer, left: Float, right: Float) {
        applyingSelf.set(true)
        try {
            mp.setVolume(left, right)
        } catch (_: Throwable) {
        } finally {
            applyingSelf.set(false)
        }
    }

    private fun extractMaxFloatVolume(args: Array<Any?>): Float? {
        var found: Float? = null
        for (a in args) {
            if (a is Float && !a.isNaN()) {
                val c = a.coerceIn(0f, 1f)
                found = if (found == null) c else maxOf(found, c)
            }
        }
        return found
    }

    private fun snapshotTracks(): List<Pair<AudioTrack, Float>> = trackLedger.snapshot()

    private fun snapshotPlayers(): List<Pair<MediaPlayer, Pair<Float, Float>>> = try {
        synchronized(mediaPlayers) { mediaPlayers.entries.map { it.key to it.value } }
    } catch (_: Throwable) {
        emptyList()
    }

    companion object {
        private const val ENFORCE_THROTTLE_MS = 600L
        private const val EXTRA_TRACKED_SET_VOLUME = "instafocus_tracked_set_volume"
    }
}

/**
 * 纯 Kotlin 音轨意图音量账本（支持 JVM 单元测试）：
 * - 记录宿主最后一次设置的真实目标音量，避免恢复声音时把原本静音自动播放（0f）的视频误恢复为 1f；
 * - 防御 AOSP AudioTrack#setVolume(0f) 内部链式调用 setStereoVolume(0f, 0f) 时覆写宿主原始非零音量。
 */
internal class TrackVolumeLedger<K : Any> {

    private val intendedVolumes = WeakHashMap<K, Float>()
    private val setVolumeDepth = ThreadLocal<Int>()

    fun ensureTracked(key: K, defaultVolume: Float = 1f) {
        synchronized(intendedVolumes) { intendedVolumes.putIfAbsent(key, defaultVolume) }
    }

    fun remove(key: K) {
        synchronized(intendedVolumes) { intendedVolumes.remove(key) }
    }

    fun onSetVolumeEnter(key: K, hostVolume: Float?) {
        setVolumeDepth.set((setVolumeDepth.get() ?: 0) + 1)
        if (hostVolume != null) {
            synchronized(intendedVolumes) { intendedVolumes[key] = hostVolume }
        }
    }

    fun onSetVolumeExit() {
        val next = ((setVolumeDepth.get() ?: 1) - 1).coerceAtLeast(0)
        setVolumeDepth.set(next)
    }

    fun onSetStereoVolume(key: K, hostVolume: Float?) {
        if ((setVolumeDepth.get() ?: 0) > 0) return
        if (hostVolume != null) {
            synchronized(intendedVolumes) { intendedVolumes[key] = hostVolume }
        }
    }

    fun snapshot(): List<Pair<K, Float>> = try {
        synchronized(intendedVolumes) { intendedVolumes.entries.map { it.key to it.value } }
    } catch (_: Throwable) {
        emptyList()
    }
}
