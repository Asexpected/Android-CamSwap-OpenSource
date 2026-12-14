package io.github.zensu357.camswap;

import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.Surface;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.zensu357.camswap.utils.LogUtil;
import io.github.zensu357.camswap.utils.VideoManager;

/**
 * Manages all player backends, GLVideoRenderer, and SurfaceRelay instances.
 * Centralizes player lifecycle, restart, rotation, and release logic.
 * <p>
 * In local mode each slot gets its own {@link AndroidMediaPlayerBackend}.
 * In stream mode all slots share frames from a single {@link ExoPlayerBackend}
 * routed through their respective GL renderers.
 */
public final class MediaPlayerManager {
    private final Object mediaLock = new Object();
    private final Map<MediaPlayer, ParcelFileDescriptor> activePfds = new ConcurrentHashMap<>();
    private String currentPackageName;
    private volatile long lastCamera2PlaybackStartRealtimeMs;
    private volatile int lastCamera2PlaybackDurationMs;

    // ---- Camera1 players (created by Camera1Handler) ----
    MediaPlayer mplayer1;
    MediaPlayer mMediaPlayer;
    GLVideoRenderer c1_renderer_holder;
    GLVideoRenderer c1_renderer_texture;

    // ---- Camera2 preview players ----
    MediaPlayer c2_player;
    MediaPlayer c2_player_1;
    GLVideoRenderer c2_renderer;
    GLVideoRenderer c2_renderer_1;
    SurfaceRelay c2_relay;
    SurfaceRelay c2_relay_1;

    // ---- Camera2 reader players ----
    MediaPlayer c2_reader_player;
    MediaPlayer c2_reader_player_1;
    GLVideoRenderer c2_reader_renderer;
    GLVideoRenderer c2_reader_renderer_1;
    SurfaceRelay c2_reader_relay;
    SurfaceRelay c2_reader_relay_1;

    // Per-slot surface tracking: skip re-init when surface unchanged
    private Surface lastC2ReaderSurface, lastC2ReaderSurface1;
    private Surface lastC2PreviewSurface, lastC2PreviewSurface1;
    private volatile String lastLoadedMediaKey = "";

    // ---- Stream mode: single shared ExoPlayerBackend ----
    private SurfacePlayerBackend streamBackend;

    /** Set current package name (future per-app video). */
    public void setPackageName(String packageName) {
        this.currentPackageName = packageName;
    }

    private String buildMediaKey() {
        ConfigManager cfg = VideoManager.getConfig();
        if (cfg == null) {
            return "";
        }
        return cfg.getString(ConfigManager.KEY_MEDIA_SOURCE_TYPE, ConfigManager.MEDIA_SOURCE_LOCAL)
                + "|" + cfg.getString(ConfigManager.KEY_SELECTED_VIDEO, "")
                + "|" + cfg.getString(ConfigManager.KEY_SELECTED_IMAGE, "")
                + "|" + cfg.getString(ConfigManager.KEY_REPLACE_MODE, ConfigManager.REPLACE_MODE_VIDEO)
                + "|" + cfg.getString(ConfigManager.KEY_STREAM_URL, "");
    }

    void updateCameraSourceVolume() {
        float volume = !SwitchablePreview.useOriginalCamera()
                && VideoManager.getConfig().getBoolean(ConfigManager.KEY_PLAY_VIDEO_SOUND, false) ? 1f : 0f;
        for (MediaPlayer player : new MediaPlayer[] { c2_player, c2_player_1 }) {
            if (player != null) {
                try { player.setVolume(volume, volume); } catch (IllegalStateException ignored) {}
            }
        }
        if (streamBackend != null) streamBackend.setVolume(volume);
    }

    /**
     * 实时切换 Camera2 预览的真实相机 / 虚拟视频源，无需退出重进。
     */
    void applyCameraSourceToCamera2() {
        boolean useOriginal = SwitchablePreview.useOriginalCamera();
        GLVideoRenderer[] previewRenderers = { c2_renderer, c2_renderer_1 };
        for (GLVideoRenderer r : previewRenderers) {
            if (r != null && r.isInitialized()) {
                r.setUseOriginalCamera(useOriginal);
            }
        }

        if (!useOriginal && !buildMediaKey().equals(lastLoadedMediaKey)) {
            restartAll();
        } else {
            MediaPlayer[] previewPlayers = { c2_player, c2_player_1 };
            for (int i = 0; i < previewPlayers.length; i++) {
                MediaPlayer p = previewPlayers[i];
                GLVideoRenderer r = previewRenderers[i];
                if (p == null) {
                    continue;
                }
                try {
                    if (useOriginal) {
                        if (r != null && r.hasCameraInput() && p.isPlaying()) {
                            p.pause();
                        }
                    } else {
                        if (!p.isPlaying()) {
                            p.start();
                        }
                    }
                } catch (IllegalStateException ignored) {
                }
            }
        }

        updateCameraSourceVolume();
        LogUtil.log("【CS】Camera2 渲染源已实时切换: useOriginalCamera=" + useOriginal);
    }

    /**
     * Central video path query.
     */
    String getVideoPath() {
        return VideoManager.getCurrentVideoPath();
    }

    /** Get current media source descriptor from config. */
    MediaSourceDescriptor getMediaSource() {
        return VideoManager.getCurrentMediaSource();
    }

    /** Whether we are currently in stream mode. */
    boolean isStreamMode() {
        return VideoManager.isStreamMode();
    }

    // =====================================================================
    // Camera2 player initialization
    // =====================================================================

    /**
     * Initialize Camera2 players for the given surfaces.
     * In stream mode, creates a single ExoPlayerBackend for the primary preview
     * and routes frames to reader surfaces via GL renderers.
     */
    void initCamera2Players(Surface readerSurface, Surface readerSurface1,
            Surface previewSurface, Surface previewSurface1) {
        initCamera2Players(readerSurface, readerSurface1, previewSurface, previewSurface1, null, null);
    }

    void initCamera2Players(Surface readerSurface, Surface readerSurface1,
            Surface previewSurface, Surface previewSurface1,
            SurfaceTexture previewCameraTexture, SurfaceTexture previewCameraTexture1) {

        MediaSourceDescriptor source = getMediaSource();
        lastLoadedMediaKey = buildMediaKey();

        if (source.isStream()) {
            initCamera2PlayersStream(readerSurface, readerSurface1,
                    previewSurface, previewSurface1, previewCameraTexture, previewCameraTexture1, source);
        } else {
            initCamera2PlayersLocal(readerSurface, readerSurface1,
                    previewSurface, previewSurface1, previewCameraTexture, previewCameraTexture1);
        }
    }

    private void initCamera2PlayersLocal(Surface readerSurface, Surface readerSurface1,
            Surface previewSurface, Surface previewSurface1,
            SurfaceTexture previewCameraTexture, SurfaceTexture previewCameraTexture1) {
        if (readerSurface != null && readerSurface != lastC2ReaderSurface) {
            c2_reader_player = recreatePlayer(c2_reader_player);
            GLVideoRenderer[] r = { c2_reader_renderer };
            SurfaceRelay[] rr = { c2_reader_relay };
            setupMediaPlayer(c2_reader_player, r, rr, readerSurface, "c2_reader", false, null);
            c2_reader_renderer = r[0];
            c2_reader_relay = rr[0];
            lastC2ReaderSurface = readerSurface;
        }
        if (readerSurface1 != null && readerSurface1 != lastC2ReaderSurface1) {
            c2_reader_player_1 = recreatePlayer(c2_reader_player_1);
            GLVideoRenderer[] r = { c2_reader_renderer_1 };
            SurfaceRelay[] rr = { c2_reader_relay_1 };
            setupMediaPlayer(c2_reader_player_1, r, rr, readerSurface1, "c2_reader_1", false, null);
            c2_reader_renderer_1 = r[0];
            c2_reader_relay_1 = rr[0];
            lastC2ReaderSurface1 = readerSurface1;
        }

        boolean playSound = VideoManager.getConfig().getBoolean(ConfigManager.KEY_PLAY_VIDEO_SOUND, false);

        if (previewSurface != null && previewSurface != lastC2PreviewSurface) {
            c2_player = recreatePlayer(c2_player);
            GLVideoRenderer[] r = { c2_renderer };
            SurfaceRelay[] rr = { c2_relay };
            setupMediaPlayer(c2_player, r, rr, previewSurface, "c2_preview", playSound, previewCameraTexture);
            c2_renderer = r[0];
            c2_relay = rr[0];
            lastC2PreviewSurface = previewSurface;
        }
        if (previewSurface1 != null && previewSurface1 != lastC2PreviewSurface1) {
            c2_player_1 = recreatePlayer(c2_player_1);
            GLVideoRenderer[] r = { c2_renderer_1 };
            SurfaceRelay[] rr = { c2_relay_1 };
            setupMediaPlayer(c2_player_1, r, rr, previewSurface1, "c2_preview_1", playSound, previewCameraTexture1);
            c2_renderer_1 = r[0];
            c2_relay_1 = rr[0];
            lastC2PreviewSurface1 = previewSurface1;
        }
        LogUtil.log("【CS】Camera2处理过程完全执行（本地模式）");
    }

    private void initCamera2PlayersStream(Surface readerSurface, Surface readerSurface1,
            Surface previewSurface, Surface previewSurface1,
            SurfaceTexture previewCameraTexture, SurfaceTexture previewCameraTexture1,
            MediaSourceDescriptor source) {
        // Release any old stream backend
        releaseStreamBackend();

        int rotation = VideoManager.getConfig().getInt(ConfigManager.KEY_VIDEO_ROTATION_OFFSET, 0);
        boolean useOriginal = SwitchablePreview.useOriginalCamera();

        // Choose primary surface: prefer preview, fallback to reader
        Surface primaryTarget = previewSurface != null ? previewSurface : readerSurface;
        if (primaryTarget == null) {
            LogUtil.log("【CS】流模式：无可用目标 Surface");
            return;
        }

        // Set up GL renderers for all surfaces (stream frames are shared)
        if (readerSurface != null) {
            GLVideoRenderer.releaseSafely(c2_reader_renderer);
            SurfaceRelay.releaseSafely(c2_reader_relay);
            c2_reader_renderer = GLVideoRenderer.createSafely(readerSurface, "c2_reader_stream");
            if (c2_reader_renderer != null) c2_reader_renderer.setRotation(rotation);
        }
        if (readerSurface1 != null) {
            GLVideoRenderer.releaseSafely(c2_reader_renderer_1);
            SurfaceRelay.releaseSafely(c2_reader_relay_1);
            c2_reader_renderer_1 = GLVideoRenderer.createSafely(readerSurface1, "c2_reader_1_stream");
            if (c2_reader_renderer_1 != null) c2_reader_renderer_1.setRotation(rotation);
        }
        if (previewSurface != null) {
            GLVideoRenderer.releaseSafely(c2_renderer);
            SurfaceRelay.releaseSafely(c2_relay);
            c2_renderer = GLVideoRenderer.createSafely(previewSurface, "c2_preview_stream", previewCameraTexture);
            if (c2_renderer != null) {
                c2_renderer.setRotation(rotation);
                c2_renderer.setUseOriginalCamera(useOriginal);
            }
        }
        if (previewSurface1 != null) {
            GLVideoRenderer.releaseSafely(c2_renderer_1);
            SurfaceRelay.releaseSafely(c2_relay_1);
            c2_renderer_1 = GLVideoRenderer.createSafely(previewSurface1, "c2_preview_1_stream", previewCameraTexture1);
            if (c2_renderer_1 != null) {
                c2_renderer_1.setRotation(rotation);
                c2_renderer_1.setUseOriginalCamera(useOriginal);
            }
        }

        // Create stream backend — output to primary GL renderer's input surface
        try {
            streamBackend = createStreamBackend();
            GLVideoRenderer primaryRenderer = (previewSurface != null) ? c2_renderer : c2_reader_renderer;
            Surface backendSurface;
            if (primaryRenderer != null && primaryRenderer.isInitialized()) {
                backendSurface = primaryRenderer.getInputSurface();
            } else {
                backendSurface = primaryTarget;
            }
            streamBackend.setOutputSurface(backendSurface);
            streamBackend.setVolume(VideoManager.getConfig().getBoolean(
                    ConfigManager.KEY_PLAY_VIDEO_SOUND, false) ? 1.0f : 0f);
            streamBackend.setLooping(false); // streams don't loop
            streamBackend.setListener(new SurfacePlayerBackend.Listener() {
                @Override
                public void onReady() {
                    LogUtil.log("【CS】流播放器就绪");
                    lastCamera2PlaybackStartRealtimeMs = SystemClock.elapsedRealtime();
                }

                @Override
                public void onError(String message, Throwable cause) {
                    LogUtil.log("【CS】流播放器错误: " + message
                            + (cause != null ? " " + cause : ""));
                }

                @Override
                public void onDisconnected() {
                    LogUtil.log("【CS】流断开连接");
                }

                @Override
                public void onReconnected() {
                    LogUtil.log("【CS】流重连成功");
                }

                @Override
                public void onCompletion() {
                    LogUtil.log("【CS】流播放完成");
                }
            });
            streamBackend.open(source);
            LogUtil.log("【CS】Camera2处理过程完全执行（流模式: " + source.streamUrl + "）");
        } catch (Exception e) {
            LogUtil.log("【CS】流模式初始化失败: " + android.util.Log.getStackTraceString(e));
        }
    }

    private SurfacePlayerBackend createStreamBackend() {
        // Try to create ExoPlayerBackend via reflection to avoid hard compile dependency
        // when Media3 is not on classpath (should not happen with proper gradle setup)
        try {
            Class<?> clazz = Class.forName("io.github.zensu357.camswap.ExoPlayerBackend");
            return (SurfacePlayerBackend) clazz.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            LogUtil.log("【CS】ExoPlayerBackend 不可用，回退到 AndroidMediaPlayerBackend: " + e);
            return new AndroidMediaPlayerBackend();
        }
    }

    private void releaseStreamBackend() {
        if (streamBackend != null) {
            streamBackend.release();
            streamBackend = null;
        }
    }

    public void bindCamera1Pfd(MediaPlayer player, ParcelFileDescriptor pfd) {
        bindPfd(player, pfd);
    }

    public void closeCamera1Pfd(MediaPlayer player) {
        closePfd(player);
    }

    private void bindPfd(MediaPlayer player, ParcelFileDescriptor pfd) {
        if (player == null || pfd == null) return;
        ParcelFileDescriptor old = activePfds.put(player, pfd);
        if (old != null && old != pfd) {
            try {
                old.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void closePfd(MediaPlayer player) {
        if (player == null) return;
        ParcelFileDescriptor pfd = activePfds.remove(player);
        if (pfd != null) {
            try {
                pfd.close();
            } catch (Exception ignored) {
            }
        }
    }

    private MediaPlayer recreatePlayer(MediaPlayer old) {
        if (old != null) {
            closePfd(old);
            old.release();
        }
        return new MediaPlayer();
    }

    long getCamera2PlaybackPositionMs() {
        // Stream mode: query stream backend
        if (streamBackend != null) {
            try {
                long pos = streamBackend.getCurrentPositionMs();
                if (pos > 0) return pos;
            } catch (Exception ignored) {
            }
        }

        MediaPlayer[] players = {
                c2_player, c2_player_1,
                c2_reader_player, c2_reader_player_1,
                mplayer1, mMediaPlayer
        };
        for (MediaPlayer player : players) {
            if (player == null) {
                continue;
            }
            try {
                int position = player.getCurrentPosition();
                if (position > 0) {
                    return position;
                }
            } catch (Exception ignored) {
            }
        }
        if (lastCamera2PlaybackStartRealtimeMs > 0) {
            long elapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - lastCamera2PlaybackStartRealtimeMs);
            if (lastCamera2PlaybackDurationMs > 0) {
                return elapsedMs % lastCamera2PlaybackDurationMs;
            }
            return elapsedMs;
        }
        return 0;
    }

    private void markCamera2PlaybackStarted(MediaPlayer player, String tag) {
        if (tag == null || !tag.startsWith("c2_") || player == null) {
            return;
        }
        lastCamera2PlaybackStartRealtimeMs = SystemClock.elapsedRealtime();
        try {
            lastCamera2PlaybackDurationMs = Math.max(0, player.getDuration());
        } catch (Exception ignored) {
            lastCamera2PlaybackDurationMs = 0;
        }
    }

    // =====================================================================
    // Restart / rotation / release
    // =====================================================================

    /** Restart all active players with current video/stream. */
    void restartAll() {
        synchronized (mediaLock) {
            lastLoadedMediaKey = buildMediaKey();
            if (isStreamMode()) {
                // Stream mode: restart the single stream backend
                if (streamBackend != null) {
                    streamBackend.restart();
                }
            } else {
                // Local mode: restart individual MediaPlayers
                VideoManager.checkProviderAvailability();
                restartSinglePlayer(mplayer1, c1_renderer_holder, "mplayer1");
                restartSinglePlayer(mMediaPlayer, c1_renderer_texture, "mMediaPlayer");
                restartSinglePlayer(c2_reader_player, c2_reader_renderer, "c2_reader_player");
                restartSinglePlayer(c2_reader_player_1, c2_reader_renderer_1, "c2_reader_player_1");
                restartSinglePlayer(c2_player, c2_renderer, "c2_player");
                restartSinglePlayer(c2_player_1, c2_renderer_1, "c2_player_1");
            }
        }
    }

    private void restartSinglePlayer(MediaPlayer player, GLVideoRenderer renderer, String tag) {
        if (player == null)
            return;
        try {
            if (player.isPlaying())
                player.stop();
            player.reset();
            if (renderer != null && renderer.isInitialized()) {
                player.setSurface(renderer.getInputSurface());
            }
            android.os.ParcelFileDescriptor pfd = VideoManager.getVideoPFD();
            if (pfd != null) {
                bindPfd(player, pfd);
                player.setDataSource(pfd.getFileDescriptor());
            } else {
                closePfd(player);
                player.setDataSource(getVideoPath());
            }
            player.prepare();
            player.start();
        } catch (Exception e) {
            LogUtil.log("【CS】重启 " + tag + " 失败: " + android.util.Log.getStackTraceString(e));
        }
    }

    /**
     * 旋转偏移已更新，实时同步到所有 Camera1 / Camera2 渲染器与中继。
     */
    void updateRotation(int degrees) {
        int normalized = ((degrees % 360) + 360) % 360;
        GLVideoRenderer[] renderers = {
                c1_renderer_holder, c1_renderer_texture,
                c2_renderer, c2_renderer_1,
                c2_reader_renderer, c2_reader_renderer_1
        };
        for (GLVideoRenderer r : renderers) {
            if (r != null && r.isInitialized()) {
                r.setRotation(normalized);
            }
        }
        SurfaceRelay[] relays = {
                c2_relay, c2_relay_1,
                c2_reader_relay, c2_reader_relay_1
        };
        for (SurfaceRelay relay : relays) {
            if (relay != null) {
                try {
                    relay.setRotation(normalized);
                } catch (Throwable ignored) {
                }
            }
        }
        LogUtil.log("【CS】旋转偏移已实时应用到所有活跃渲染器: " + normalized + "°");
    }

    /** Release all GL renderers. */
    void releaseAllRenderers() {
        GLVideoRenderer.releaseSafely(c2_reader_renderer);
        c2_reader_renderer = null;
        GLVideoRenderer.releaseSafely(c2_reader_renderer_1);
        c2_reader_renderer_1 = null;
        GLVideoRenderer.releaseSafely(c2_renderer);
        c2_renderer = null;
        GLVideoRenderer.releaseSafely(c2_renderer_1);
        c2_renderer_1 = null;
        GLVideoRenderer.releaseSafely(c1_renderer_holder);
        c1_renderer_holder = null;
        GLVideoRenderer.releaseSafely(c1_renderer_texture);
        c1_renderer_texture = null;
    }

    /** Release Camera1 players and renderers (called from stopPreview/release). */
    void releaseCamera1Resources() {
        GLVideoRenderer.releaseSafely(c1_renderer_holder);
        c1_renderer_holder = null;
        GLVideoRenderer.releaseSafely(c1_renderer_texture);
        c1_renderer_texture = null;
        stopAndRelease(mplayer1);
        mplayer1 = null;
        stopAndRelease(mMediaPlayer);
        mMediaPlayer = null;
    }

    /** Release Camera2 players and renderers (called from onOpened). */
    void releaseCamera2Resources() {
        releaseStreamBackend();
        GLVideoRenderer.releaseSafely(c2_renderer);
        c2_renderer = null;
        GLVideoRenderer.releaseSafely(c2_renderer_1);
        c2_renderer_1 = null;
        GLVideoRenderer.releaseSafely(c2_reader_renderer);
        c2_reader_renderer = null;
        GLVideoRenderer.releaseSafely(c2_reader_renderer_1);
        c2_reader_renderer_1 = null;
        stopAndRelease(c2_player);
        c2_player = null;
        stopAndRelease(c2_reader_player_1);
        c2_reader_player_1 = null;
        stopAndRelease(c2_reader_player);
        c2_reader_player = null;
        stopAndRelease(c2_player_1);
        c2_player_1 = null;
        lastC2ReaderSurface = null;
        lastC2ReaderSurface1 = null;
        lastC2PreviewSurface = null;
        lastC2PreviewSurface1 = null;
    }

    private void stopAndRelease(MediaPlayer player) {
        if (player == null)
            return;
        closePfd(player);
        try {
            player.stop();
        } catch (Exception ignored) {
        }
        player.release();
    }

    // =====================================================================
    // Private: three-tier surface rendering setup (local mode)
    // =====================================================================

    private void setupMediaPlayer(MediaPlayer player, GLVideoRenderer[] rendererRef,
            SurfaceRelay[] relayRef, Surface targetSurface, String tag, boolean playSound,
            SurfaceTexture cameraSurfaceTexture) {
        if (targetSurface == null) {
            LogUtil.w("【CS】【播放器】[" + tag + "] 目标 Surface 为 null，跳过初始化");
            return;
        }
        boolean isSurfaceValid = targetSurface.isValid();
        LogUtil.log("【CS】【播放器】[" + tag + "] 开始配置 MediaPlayer -> TargetSurface: "
                + targetSurface + " (isValid=" + isSurfaceValid + ")");
        if (!isSurfaceValid) {
            LogUtil.w("【CS】【播放器】【警告】[" + tag + "] 目标 Surface 已失效 (isValid=false)，可能会导致渲染黑屏或失败！");
        }

        GLVideoRenderer.releaseSafely(rendererRef[0]);
        SurfaceRelay.releaseSafely(relayRef[0]);
        rendererRef[0] = null;
        relayRef[0] = null;

        boolean useOriginal = SwitchablePreview.useOriginalCamera();
        if (!playSound || useOriginal)
            player.setVolume(0, 0);
        player.setLooping(true);
        try {
            int rotation = VideoManager.getConfig().getInt(ConfigManager.KEY_VIDEO_ROTATION_OFFSET, 0);
            rendererRef[0] = GLVideoRenderer.createSafely(targetSurface, tag, cameraSurfaceTexture);
            if (rendererRef[0] != null) {
                player.setSurface(rendererRef[0].getInputSurface());
                rendererRef[0].setRotation(rotation);
                rendererRef[0].setUseOriginalCamera(useOriginal);
                LogUtil.log("【CS】【GL】[" + tag + "] 成功挂载 GL 渲染器 (旋转:" + rotation
                        + "°, 真实相机=" + useOriginal
                        + ", 相机直通=" + rendererRef[0].hasCameraInput()
                        + ", InputSurface: " + rendererRef[0].getInputSurface() + ")");
            } else {
                LogUtil.w("【CS】【Relay】[" + tag + "] GL 渲染器创建失败，尝试回退到 SurfaceTexture 中继");
                relayRef[0] = SurfaceRelay.createSafely(targetSurface, tag);
                if (relayRef[0] != null) {
                    player.setSurface(relayRef[0].getInputSurface());
                    relayRef[0].setRotation(rotation);
                    LogUtil.log("【CS】【Relay】[" + tag + "] 挂载 Relay 渲染器成功 (旋转:" + rotation + "°)");
                } else {
                    player.setSurface(targetSurface);
                    LogUtil.w("【CS】【播放器】[" + tag + "] 回退到直接绑定 TargetSurface（无 GL/Relay 加速）");
                }
            }

            android.os.ParcelFileDescriptor pfd = VideoManager.getVideoPFD();
            String currentPath = getVideoPath();
            if (pfd != null) {
                bindPfd(player, pfd);
                player.setDataSource(pfd.getFileDescriptor());
                LogUtil.log("【CS】【播放器】[" + tag + "] 使用 ContentProvider PFD 数据源: fd="
                        + pfd.getFd() + " (路径=" + currentPath + ")");
            } else {
                closePfd(player);
                player.setDataSource(currentPath);
                LogUtil.log("【CS】【播放器】[" + tag + "] 使用本地直接文件数据源: " + currentPath);
            }

            player.setOnErrorListener((mp, what, extra) -> {
                String diagnosis = LogUtil.explainMediaPlayerError(what, extra);
                LogUtil.e("【CS】【播放器】【致命错误】[" + tag + "] MediaPlayer 触发错误 -> "
                        + diagnosis + " (what=" + what + ", extra=" + extra + ")", null);
                return true;
            });

            player.setOnInfoListener((mp, what, extra) -> {
                if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    LogUtil.log("【CS】【播放器】[" + tag + "] 接收到首帧渲染就绪信号 (MEDIA_INFO_VIDEO_RENDERING_START)！画面已成功上屏！");
                } else if (what == android.media.MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                    LogUtil.log("【CS】【播放器】[" + tag + "] 正在缓冲数据...");
                } else if (what == android.media.MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                    LogUtil.log("【CS】【播放器】[" + tag + "] 数据缓冲完成");
                } else {
                    LogUtil.log("【CS】【播放器】[" + tag + "] MediaPlayer info: what=" + what + " extra=" + extra);
                }
                return false;
            });

            long prepareStart = SystemClock.elapsedRealtime();
            player.prepare();
            long prepareDuration = SystemClock.elapsedRealtime() - prepareStart;

            int videoW = player.getVideoWidth();
            int videoH = player.getVideoHeight();
            int duration = player.getDuration();

            player.start();
            if (useOriginal && rendererRef[0] != null && rendererRef[0].hasCameraInput()) {
                try {
                    player.pause();
                } catch (IllegalStateException ignored) {
                }
            }
            markCamera2PlaybackStarted(player, tag);
            LogUtil.log("【CS】【播放器】[" + tag + "] 播放器启动成功！(视频规格: " + videoW + "x" + videoH
                    + ", 时长: " + duration + "ms, prepare耗时: " + prepareDuration + "ms, isPlaying=" + player.isPlaying() + ")");
        } catch (Exception e) {
            LogUtil.e("【CS】【播放器】【初始化异常】[" + tag + "] 启动播放器失败: " + e.getMessage(), e);
        }
    }
}
