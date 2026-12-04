package com.tvcast.player;

import android.content.Context;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import com.tvcast.dlna.EventSubscribers;
import com.tvcast.dlna.UpnpXml;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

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
public final class PlayerManager {

    private static final String TAG = "PlayerManager";

    public interface Listener {
        /** TransportState 变化回调（主线程外调用，UI 使用时自行切线程）。 */
        void onTransportStateChanged(String state, String title);
        /** 收到新的播放请求，需要拉起播放界面。 */
        void onLaunchPlayback();
        /** 收到图片推送，需要拉起图片页。 */
        default void onLaunchImage() {}
    }

    private static final PlayerManager INSTANCE = new PlayerManager();

    public static PlayerManager get() { return INSTANCE; }

    private PlayerManager() {}

    private final HandlerThread playerThread = new HandlerThread("TVCastPlayer");
    private volatile Handler handler;
    private ExoPlayer player;
    /** HTTP 数据源工厂：UA/Referer/请求头透传 + 跨协议重定向（防盗链流必需）。 */
    private final DefaultHttpDataSource.Factory httpFactory =
            new DefaultHttpDataSource.Factory()
                    .setAllowCrossProtocolRedirects(true)
                    .setConnectTimeoutMs(10_000)
                    .setReadTimeoutMs(20_000)
                    .setUserAgent("TVCast/1.0 (Linux; Android)");
    private AudioManager audioManager;

    private volatile String transportState = "NO_MEDIA_PRESENT";
    private volatile String currentUri = "";
    private volatile String currentTitle = "";
    private volatile String lastUri = "";
    private volatile String lastTitle = "";
    private volatile float volume = 1f;
    private volatile boolean muted = false;
    private volatile long positionMs = 0;
    private volatile long durationMs = 0;
    private volatile String pendingImageUri = "";

    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    private final Runnable positionPoller = new Runnable() {
        @Override
        public void run() {
            if (player != null) {
                positionMs = Math.max(0, player.getCurrentPosition());
                durationMs = Math.max(0, player.getDuration());
                handler.postDelayed(this, 1000);
            }
        }
    };

    /** 在 Application.onCreate 里调用（任意线程安全）。 */
    public synchronized void init(Context appContext) {
        if (handler != null) return;
        playerThread.start();
        handler = new Handler(playerThread.getLooper());
        applicationContext = appContext;
        audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        handler.post(() -> {
            player = new ExoPlayer.Builder(appContext)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(httpFactory))
                    .setSeekBackIncrementMs(10_000)
                    .setSeekForwardIncrementMs(10_000)
                    .build();
            player.setAudioAttributes(
                    new AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(), true);
            player.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_READY) {
                        if (player.isPlaying()) setTransport("PLAYING");
                        else if (player.getPlayWhenReady()) setTransport("PLAYING");
                        else setTransport("PAUSED_PLAYBACK");
                    } else if (state == Player.STATE_ENDED) {
                        setTransport("STOPPED");
                    } else if (state == Player.STATE_IDLE) {
                        setTransport(currentUri.isEmpty() ? "NO_MEDIA_PRESENT" : "STOPPED");
                    } else if (state == Player.STATE_BUFFERING) {
                        setTransport("TRANSITIONING");
                    }
                }

                @Override
                public void onIsPlayingChanged(boolean isPlaying) {
                    if (isPlaying) {
                        setTransport("PLAYING");
                    } else if (player.getPlaybackState() == Player.STATE_READY
                            && player.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                        setTransport("PAUSED_PLAYBACK");
                    }
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    Log.e(TAG, "播放错误: " + error.getMessage());
                    setTransport("STOPPED");
                }
            });
            handler.post(positionPoller);
        });
    }

    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }

    // ---------------- 控制（手机端遥控入口） ----------------

    /**
     * 设置新播放地址（SetAVTransportURI）。
     * @param subUrl 外挂字幕地址（srt/vtt），可为 null
     * @param headers 附加 HTTP 请求头（UA/Referer 等防盗链），可为 null
     */
    public void setUri(String uri, String title, String subUrl, Map<String, String> headers) {
        if (uri == null || uri.isEmpty()) return;
        if (headers != null && !headers.isEmpty()) {
            httpFactory.setDefaultRequestProperties(headers);
        }
        currentUri = uri;
        currentTitle = title == null || title.isEmpty() ? "" : title;
        lastUri = uri;
        lastTitle = currentTitle;
        positionMs = 0;
        durationMs = 0;
        setTransport("TRANSITIONING");
        post(() -> {
            MediaItem item = buildMediaItem(uri, subUrl);
            player.setMediaItem(item);
            player.prepare();
            player.setPlayWhenReady(true);
        });
        // 拉起播放界面
        for (Listener l : listeners) {
            try { l.onLaunchPlayback(); } catch (Exception ignored) {}
        }
    }

    /** 兼容旧签名。 */
    public void setUri(String uri, String title) {
        setUri(uri, title, null, null);
    }

    private static MediaItem buildMediaItem(String uri, String subUrl) {
        MediaItem.Builder builder = new MediaItem.Builder().setUri(uri);
        if (subUrl != null && !subUrl.isEmpty()) {
            String mime = subUrl.toLowerCase().endsWith(".vtt")
                    ? MimeTypes.TEXT_VTT : MimeTypes.APPLICATION_SUBRIP;
            MediaItem.SubtitleConfiguration sub = new MediaItem.SubtitleConfiguration.Builder(
                    android.net.Uri.parse(subUrl))
                    .setMimeType(mime)
                    .setLanguage("zh")
                    .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    .build();
            builder.setSubtitleConfigurations(Collections.singletonList(sub));
        }
        return builder.build();
    }

    /** 设置倍速（0.5x-4x）。 */
    public void setSpeed(float speed) {
        final float s = Math.max(0.25f, Math.min(4f, speed));
        post(() -> player.setPlaybackParameters(new PlaybackParameters(s)));
    }

    /** 画质限制（HLS/DASH 多码率）："auto"/"1080"/"720"/"480"。 */
    public void setQuality(String quality) {
        if (quality == null) return;
        int maxHeight;
        switch (quality.toLowerCase()) {
            case "1080": maxHeight = 1080; break;
            case "720": maxHeight = 720; break;
            case "480": maxHeight = 480; break;
            case "360": maxHeight = 360; break;
            default: maxHeight = Integer.MAX_VALUE; break; // auto
        }
        final int mh = maxHeight;
        post(() -> player.setTrackSelectionParameters(
                new TrackSelectionParameters.Builder(applicationContext)
                        .setMaxVideoHeight(mh)
                        .build()));
    }

    private android.content.Context applicationContext;

    /** 图片推送：显示全屏图片页（不占用播放状态机）。 */
    public void setImage(String uri, String title) {
        if (uri == null || uri.isEmpty()) return;
        pendingImageUri = uri;
        currentTitle = title == null || title.isEmpty() ? "图片投屏" : title;
        for (Listener l : listeners) {
            try { l.onLaunchImage(); } catch (Exception ignored) {}
        }
    }

    /** 播放/恢复（AVTransport#Play）。 */
    public void play() {
        post(() -> {
            if (player.getPlaybackState() == Player.STATE_IDLE || player.getPlaybackState() == Player.STATE_ENDED) {
                // Stop 之后再按 Play：重新加载上一个地址
                if (!lastUri.isEmpty()) {
                    player.setMediaItem(MediaItem.fromUri(lastUri));
                    player.prepare();
                }
            }
            player.setPlayWhenReady(true);
        });
        setTransport("TRANSITIONING");
    }

    /** 暂停（AVTransport#Pause）。 */
    public void pause() {
        post(() -> player.setPlayWhenReady(false));
        setTransport("PAUSED_PLAYBACK");
    }

    /** 远程停止（AVTransport#Stop），保留 lastUri 以便恢复。 */
    public void stopByRemote() {
        post(() -> player.stop());
        currentUri = "";
        positionMs = 0;
        setTransport("STOPPED");
    }

    /** 本地 UI 停止（清空媒体）。 */
    public void stopAndClear() {
        post(() -> {
            player.stop();
            player.clearMediaItems();
        });
        currentUri = "";
        lastUri = "";
        lastTitle = "";
        positionMs = 0;
        durationMs = 0;
        setTransport("NO_MEDIA_PRESENT");
    }

    /** 快进/快退（相对 seek，毫秒）。 */
    public void seekBy(long deltaMs) {
        post(() -> player.seekTo(Math.max(0, player.getCurrentPosition() + deltaMs)));
    }

    /** 绝对定位（AVTransport#Seek REL_TIME）。 */
    public void seekTo(long ms) {
        if (ms < 0) return;
        post(() -> player.seekTo(ms));
    }

    /**
     * 音量：映射到系统媒体音量（STREAM_MUSIC），与电视遥控器音量同步。
     * 手机端 SetVolume 后，电视上按音量键看到的是同一音量。
     */
    public void setVolume(float v) {
        volume = Math.max(0f, Math.min(1f, v));
        if (audioManager != null) {
            try {
                int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int idx = Math.round(volume * max);
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0);
            } catch (Exception e) {
                Log.w(TAG, "系统音量设置失败", e);
            }
        }
        EventSubscribers.get().notifyVolume((int) Math.round(volume * 100), muted);
    }

    public void setMuted(boolean m) {
        muted = m;
        if (audioManager != null) {
            try {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        m ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
            } catch (Exception e) {
                Log.w(TAG, "静音设置失败", e);
            }
        }
        EventSubscribers.get().notifyVolume((int) Math.round(volume * 100), m);
    }

    // ---------------- 状态查询 ----------------

    public String getTransportState() { return transportState; }
    public String getCurrentUri() { return currentUri; }
    public String getCurrentTitle() { return currentTitle; }
    public long getPosition() { return positionMs; }
    public long getDuration() { return durationMs; }
    /** 实时读取系统媒体音量比例（0-1），保证与遥控器调音量互相同步。 */
    public float getVolume() {
        if (audioManager != null) {
            try {
                int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if (max > 0) {
                    return audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) max;
                }
            } catch (Exception ignored) {}
        }
        return volume;
    }
    public boolean isMuted() { return muted; }
    public boolean isPaused() { return "PAUSED_PLAYBACK".equals(transportState); }
    public boolean hasMedia() { return !currentUri.isEmpty() || !lastUri.isEmpty(); }
    /** 最近一次图片推送 URI（图片页据此加载/刷新）。 */
    public String getPendingImageUri() { return pendingImageUri; }

    public ExoPlayer getPlayer() { return player; }

    // ---------------- 内部 ----------------

    private void post(Runnable r) {
        Handler h = handler;
        if (h != null) h.post(() -> {
            if (player != null) r.run();
        });
    }

    private void setTransport(String state) {
        if (!state.equals(transportState)) {
            Log.d(TAG, "TransportState: " + transportState + " -> " + state);
        }
        transportState = state;
        positionMs = Math.max(positionMs, 0);
        String duration = UpnpXml.formatTime(durationMs);
        String relTime = UpnpXml.formatTime(positionMs);
        // 回传 GENA 事件给所有手机端订阅者（暂停/恢复同步的关键）
        EventSubscribers.get().notifyTransportState(state, currentUri, currentTitle, duration, relTime);
        for (Listener l : listeners) {
            try { l.onTransportStateChanged(state, currentTitle); } catch (Exception ignored) {}
        }
    }
}
