package io.github.hackwoodl.instafocus.hook

import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.hackwoodl.instafocus.XLog
import java.util.Collections
import java.util.WeakHashMap

/**
 * Instagram 焦点门控静音引擎（主进程纯客户端音量控制）：
 * 1. android.media.AudioTrack（覆写 HeroPlayer / ExoPlayer DefaultAudioSink 在主进程内的全部音轨，含 AudioTrack.Builder.build()）
 * 2. android.media.MediaPlayer（覆盖 Reels 环境音 / 预览等辅助播放器，含 release 释放态清理）
 *
 * 仅在 InstagramMainActivity 处于被屏蔽的首页 / Reels / Explore 前台焦点且屏蔽生效时将音量置 0；
 * 点开 DM 私信视频、搜索结果视频、个人主页或单条帖子/Reels 详情页时立即解除静音恢复 1f。
 */
class InstaAudioSilencer {

    @Volatile var muted: Boolean = false
        private set

    private val audioTracks = Collections.newSetFromMap(WeakHashMap<AudioTrack, Boolean>())
    private val mediaPlayers = Collections.newSetFromMap(WeakHashMap<MediaPlayer, Boolean>())
    @Volatile private var lastEnforceMono = 0L

    fun install() {
        installAudioTrackHooks()
        installMediaPlayerHooks()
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
                    synchronized(audioTracks) { audioTracks.add(t) }
                    if (muted) applyTrackVolume(t, 0f)
                }
            })

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    XposedBridge.hookAllMethods(AudioTrack.Builder::class.java, "build", object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val t = param.result as? AudioTrack ?: return
                            synchronized(audioTracks) { audioTracks.add(t) }
                            if (muted) applyTrackVolume(t, 0f)
                        }
                    })
                } catch (_: Throwable) {}
            }

            XposedBridge.hookAllMethods(AudioTrack::class.java, "play", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val t = param.thisObject as? AudioTrack ?: return
                    synchronized(audioTracks) { audioTracks.add(t) }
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
                    synchronized(audioTracks) { audioTracks.remove(t) }
                }
            })

            for (m in listOf("setVolume", "setStereoVolume")) {
                try {
                    XposedBridge.hookAllMethods(AudioTrack::class.java, m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!muted) return
                            val args = param.args ?: return
                            for (i in args.indices) {
                                if (args[i] is Float) args[i] = 0f
                            }
                        }
                    })
                } catch (_: Throwable) {}
            }
            XLog.i("已挂 AudioTrack 静音钩子（覆盖 ExoPlayer / HeroPlayer 主进程音轨）")
        } catch (t: Throwable) {
            XLog.e("挂载 AudioTrack Hook 失败", t)
        }
    }

    private fun installMediaPlayerHooks() {
        try {
            XposedBridge.hookAllConstructors(MediaPlayer::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val mp = param.thisObject as? MediaPlayer ?: return
                    synchronized(mediaPlayers) { mediaPlayers.add(mp) }
                    if (muted) applyMediaPlayerVolume(mp, 0f)
                }
            })

            for (m in listOf("start", "prepare", "prepareAsync")) {
                try {
                    XposedBridge.hookAllMethods(MediaPlayer::class.java, m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val mp = param.thisObject as? MediaPlayer ?: return
                            synchronized(mediaPlayers) { mediaPlayers.add(mp) }
                            if (muted) applyMediaPlayerVolume(mp, 0f)
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            val mp = param.thisObject as? MediaPlayer ?: return
                            if (muted) applyMediaPlayerVolume(mp, 0f)
                        }
                    })
                } catch (_: Throwable) {}
            }

            XposedBridge.hookAllMethods(MediaPlayer::class.java, "setVolume", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!muted) return
                    val args = param.args ?: return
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

    private fun enforceMuteAll() {
        snapshotTracks().forEach { applyTrackVolume(it, 0f) }
        snapshotPlayers().forEach { applyMediaPlayerVolume(it, 0f) }
    }

    private fun restoreAll() {
        snapshotTracks().forEach { applyTrackVolume(it, 1f) }
        snapshotPlayers().forEach { applyMediaPlayerVolume(it, 1f) }
    }

    private fun applyTrackVolume(track: AudioTrack, vol: Float) {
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
        } catch (_: Throwable) {}
    }

    private fun applyMediaPlayerVolume(mp: MediaPlayer, vol: Float) {
        try {
            mp.setVolume(vol, vol)
        } catch (_: Throwable) {}
    }

    private fun snapshotTracks(): List<AudioTrack> = try {
        synchronized(audioTracks) { audioTracks.toList() }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun snapshotPlayers(): List<MediaPlayer> = try {
        synchronized(mediaPlayers) { mediaPlayers.toList() }
    } catch (_: Throwable) {
        emptyList()
    }

    companion object {
        private const val ENFORCE_THROTTLE_MS = 600L
    }
}
