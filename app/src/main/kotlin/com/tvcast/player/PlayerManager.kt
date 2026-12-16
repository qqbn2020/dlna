package com.tvcast.player

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.tvcast.dlna.EventSubscribers
import com.tvcast.dlna.UpnpXml
import com.tvcast.util.TvLog
import kotlin.math.roundToInt
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 播放内核 + 投屏状态机（单例）。
 *
 * TransportState 与 DLNA AVTransport 标准对齐：
 *   NO_MEDIA_PRESENT / TRANSITIONING / PLAYING / PAUSED_PLAYBACK / STOPPED
 *
 * 暂停/恢复核心逻辑：
 *   pause()            -> PAUSED_PLAYBACK（手机端点"暂停"）
 *   play()             -> 若暂停则恢复；若停止但有 lastUri 则重新加载后播放（"停止后恢复"兼容）
 *   状态每次变化都通过 GENA NOTIFY 回传给手机端，保证手机端按钮状态与电视同步。
 */
object PlayerManager {

    private const val TAG = "PlayerManager"

    interface Listener {
        /** TransportState 变化回调（主线程外调用，UI 使用时自行切线程）。 */
        fun onTransportStateChanged(state: String, title: String)

        /** 收到新的播放请求，需要拉起播放界面。 */
        fun onLaunchPlayback()

        /** 收到图片推送，需要拉起图片页。 */
        fun onLaunchImage() {}
    }

    fun get(): PlayerManager = this

    private val playerThread = HandlerThread("TVCastPlayer")

    @Volatile
    private var handler: Handler? = null
    private var exoPlayer: ExoPlayer? = null

    /** HTTP 数据源工厂：UA/Referer/请求头透传 + 跨协议重定向（防盗链流必需）。 */
    private val httpFactory = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(10_000)
        .setReadTimeoutMs(20_000)
        .setUserAgent("TVCast/1.0 (Linux; Android)")
    private var audioManager: AudioManager? = null
    private var applicationContext: Context? = null

    @Volatile
    var transportState: String = "NO_MEDIA_PRESENT"
        private set

    @Volatile
    var currentUri: String = ""
        private set

    @Volatile
    var currentTitle: String = ""
        private set

    @Volatile
    private var lastUri = ""

    @Volatile
    private var lastTitle = ""

    /** 上一次播放的完整配置，Stop 后 Play 重新加载时复用（原来只用 fromUri，会丢字幕/画质/倍速）。 */
    @Volatile
    private var lastSubUrl: String? = null

    @Volatile
    private var lastHeaders: Map<String, String> = emptyMap()

    @Volatile
    private var lastSpeed = 1f

    @Volatile
    private var lastQuality = "auto"

    @Volatile
    private var volumeValue = 1f

    @Volatile
    private var muted = false

    @Volatile
    private var positionMs = 0L

    @Volatile
    private var durationMs = 0L

    @Volatile
    var pendingImageUri: String = ""
        private set

    private val listeners: MutableList<Listener> = CopyOnWriteArrayList()

    private val positionPoller = object : Runnable {
        override fun run() {
            val p = exoPlayer
            if (p != null) {
                positionMs = maxOf(0, p.currentPosition)
                durationMs = maxOf(0, p.duration)
                handler?.postDelayed(this, 1000)
            }
        }
    }

    /** 在 Application.onCreate 里调用（任意线程安全）。 */
    @Synchronized
    fun init(appContext: Context) {
        if (handler != null) return
        playerThread.start()
        handler = Handler(playerThread.looper)
        applicationContext = appContext
        audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        handler?.post {
            val p = ExoPlayer.Builder(appContext)
                .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
                .setSeekBackIncrementMs(10_000)
                .setSeekForwardIncrementMs(10_000)
                .build()
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(), true
            )
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) {
                        if (p.isPlaying) setTransport("PLAYING")
                        else if (p.playWhenReady) setTransport("PLAYING")
                        else setTransport("PAUSED_PLAYBACK")
                    } else if (state == Player.STATE_ENDED) {
                        setTransport("STOPPED")
                    } else if (state == Player.STATE_IDLE) {
                        setTransport(if (currentUri.isEmpty()) "NO_MEDIA_PRESENT" else "STOPPED")
                    } else if (state == Player.STATE_BUFFERING) {
                        setTransport("TRANSITIONING")
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) {
                        setTransport("PLAYING")
                    } else if (p.playbackState == Player.STATE_READY
                        && p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                    ) {
                        setTransport("PAUSED_PLAYBACK")
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    TvLog.e(TAG, "播放错误: ${error.message}")
                    setTransport("STOPPED")
                }
            })
            exoPlayer = p
            handler?.post(positionPoller)
        }
    }

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    // ---------------- 控制（手机端遥控入口） ----------------

    /**
     * 设置新播放地址（SetAVTransportURI）。
     * @param subUrl 外挂字幕地址（srt/vtt），可为 null
     * @param headers 附加 HTTP 请求头（UA/Referer 等防盗链），可为 null
     */
    fun setUri(uri: String?, title: String?, subUrl: String? = null, headers: Map<String, String>? = null) {
        if (uri.isNullOrEmpty()) return
        // setDefaultRequestProperties 内部是 clearAndSet，每次覆盖，避免上一次推屏的
        // UA/Referer 残留到后续 DLNA 播放（否则防盗链会串味）
        httpFactory.setDefaultRequestProperties(headers.orEmpty())
        currentUri = uri
        currentTitle = if (title.isNullOrEmpty()) "" else title
        lastUri = uri
        lastTitle = currentTitle
        lastSubUrl = subUrl
        lastHeaders = headers.orEmpty()
        positionMs = 0
        durationMs = 0
        setTransport("TRANSITIONING")
        post {
            val item = buildMediaItem(uri, subUrl)
            exoPlayer?.setMediaItem(item)
            exoPlayer?.prepare()
            exoPlayer?.playWhenReady = true
        }
        // 拉起播放界面
        for (l in listeners) {
            try {
                l.onLaunchPlayback()
            } catch (ignored: Exception) {
            }
        }
    }

    private fun buildMediaItem(uri: String, subUrl: String?): MediaItem {
        val builder = MediaItem.Builder().setUri(uri)
        if (!subUrl.isNullOrEmpty()) {
            val mime = if (subUrl.lowercase().endsWith(".vtt")) MimeTypes.TEXT_VTT
            else MimeTypes.APPLICATION_SUBRIP
            val sub = MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(subUrl))
                .setMimeType(mime)
                .setLanguage("zh")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            builder.setSubtitleConfigurations(Collections.singletonList(sub))
        }
        return builder.build()
    }

    /** 设置倍速（0.25x-4x）。 */
    fun setSpeed(speed: Float) {
        val s = maxOf(0.25f, minOf(4f, speed))
        lastSpeed = s
        post { exoPlayer?.setPlaybackParameters(PlaybackParameters(s)) }
    }

    /** 画质限制（HLS/DASH 多码率）："auto"/"1080"/"720"/"480"。 */
    fun setQuality(quality: String?) {
        if (quality == null) return
        lastQuality = quality
        applyQuality(quality)
    }

    private fun applyQuality(quality: String) {
        val maxHeight = when (quality.lowercase()) {
            "1080" -> 1080
            "720" -> 720
            "480" -> 480
            "360" -> 360
            else -> Int.MAX_VALUE // auto
        }
        post {
            val ctx = applicationContext ?: return@post
            exoPlayer?.setTrackSelectionParameters(
                TrackSelectionParameters.Builder(ctx)
                    .setMaxVideoSize(Int.MAX_VALUE, maxHeight)
                    .build()
            )
        }
    }

    /** 图片推送：显示全屏图片页（不占用播放状态机）。 */
    fun setImage(uri: String?, title: String?) {
        if (uri.isNullOrEmpty()) return
        pendingImageUri = uri
        currentTitle = if (title.isNullOrEmpty()) "图片投屏" else title
        for (l in listeners) {
            try {
                l.onLaunchImage()
            } catch (ignored: Exception) {
            }
        }
    }

    /** 播放/恢复（AVTransport#Play）。 */
    fun play() {
        post {
            val p = exoPlayer
            if (p != null) {
                if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) {
                    // Stop 之后再按 Play：按上一次完整配置重新加载
                    if (lastUri.isNotEmpty()) {
                        httpFactory.setDefaultRequestProperties(lastHeaders)
                        p.setMediaItem(buildMediaItem(lastUri, lastSubUrl))
                        p.prepare()
                        p.setPlaybackParameters(PlaybackParameters(lastSpeed))
                        applyQuality(lastQuality)
                    }
                }
                p.playWhenReady = true
            }
        }
        setTransport("TRANSITIONING")
    }

    /** 暂停（AVTransport#Pause）。 */
    fun pause() {
        post { exoPlayer?.playWhenReady = false }
        setTransport("PAUSED_PLAYBACK")
    }

    /** 远程停止（AVTransport#Stop），保留 lastUri 以便恢复。 */
    fun stopByRemote() {
        post { exoPlayer?.stop() }
        currentUri = ""
        positionMs = 0
        setTransport("STOPPED")
    }

    /** 本地 UI 停止（清空媒体）。 */
    fun stopAndClear() {
        post {
            exoPlayer?.stop()
            exoPlayer?.clearMediaItems()
        }
        currentUri = ""
        lastUri = ""
        lastTitle = ""
        lastSubUrl = null
        lastHeaders = emptyMap()
        lastSpeed = 1f
        lastQuality = "auto"
        positionMs = 0
        durationMs = 0
        setTransport("NO_MEDIA_PRESENT")
    }

    /** 快进/快退（相对 seek，毫秒）。 */
    fun seekBy(deltaMs: Long) {
        post { exoPlayer?.let { it.seekTo(maxOf(0, it.currentPosition + deltaMs)) } }
    }

    /** 绝对定位（AVTransport#Seek REL_TIME）。 */
    fun seekTo(ms: Long) {
        if (ms < 0) return
        post { exoPlayer?.seekTo(ms) }
    }

    /**
     * 音量：映射到系统媒体音量（STREAM_MUSIC），与电视遥控器音量同步。
     * 手机端 SetVolume 后，电视上按音量键看到的是同一音量。
     */
    fun setVolume(v: Float) {
        volumeValue = maxOf(0f, minOf(1f, v))
        audioManager?.let { am ->
            try {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val idx = (volumeValue * max).roundToInt()
                am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0)
            } catch (e: Exception) {
                TvLog.w(TAG, "系统音量设置失败", e)
            }
        }
        EventSubscribers.get().notifyVolume((volume * 100).roundToInt(), isMuted)
    }

    fun setMuted(m: Boolean) {
        muted = m
        audioManager?.let { am ->
            try {
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (m) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0
                )
            } catch (e: Exception) {
                TvLog.w(TAG, "静音设置失败", e)
            }
        }
        EventSubscribers.get().notifyVolume((volume * 100).roundToInt(), m)
    }

    // ---------------- 状态查询 ----------------

    val position: Long get() = positionMs
    val duration: Long get() = durationMs

    /** 实时读取系统媒体音量比例（0-1），保证与遥控器调音量互相同步。 */
    val volume: Float
        get() {
            audioManager?.let { am ->
                try {
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    if (max > 0) {
                        return am.getStreamVolume(AudioManager.STREAM_MUSIC) / max.toFloat()
                    }
                } catch (ignored: Exception) {
                }
            }
            return volumeValue
        }

    /** 静音状态同样读系统值，保证电视遥控器取消静音后 DLNA GetMute 能同步。 */
    val isMuted: Boolean
        get() {
            audioManager?.let { am ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        return am.isStreamMute(AudioManager.STREAM_MUSIC)
                    } catch (ignored: Exception) {
                    }
                }
            }
            return muted
        }
    val isPaused: Boolean get() = "PAUSED_PLAYBACK" == transportState
    fun hasMedia(): Boolean = currentUri.isNotEmpty() || lastUri.isNotEmpty()
    val player: ExoPlayer? get() = exoPlayer

    // ---------------- 内部 ----------------

    private fun post(block: () -> Unit) {
        handler?.post {
            if (exoPlayer != null) block()
        }
    }

    private fun setTransport(state: String) {
        // 状态未变化时不重复广播，避免缓冲期间 TRANSITIONING 抖动刷屏
        if (state == transportState) return
        TvLog.d(TAG, "TransportState: $transportState -> $state")
        transportState = state
        positionMs = maxOf(positionMs, 0)
        val duration = UpnpXml.formatTime(durationMs)
        val relTime = UpnpXml.formatTime(positionMs)
        // 回传 GENA 事件给所有手机端订阅者（暂停/恢复同步的关键）
        EventSubscribers.get().notifyTransportState(state, currentUri, currentTitle, duration, relTime)
        for (l in listeners) {
            try {
                l.onTransportStateChanged(state, currentTitle)
            } catch (ignored: Exception) {
            }
        }
    }
}
