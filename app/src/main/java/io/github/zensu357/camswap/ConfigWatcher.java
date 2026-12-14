package io.github.zensu357.camswap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;

import java.io.File;

import io.github.zensu357.camswap.utils.LogUtil;
import io.github.zensu357.camswap.utils.VideoManager;

/**
 * Watches for configuration changes via ContentObserver, FileObserver, and
 * BroadcastReceiver, then notifies via {@link Callback}.
 */
public final class ConfigWatcher {

    public interface Callback {
        void onMediaSourceChanged();

        void onRotationChanged(int degrees);

        void onCameraSourceChanged();
    }

    private final Callback callback;
    private final Object stateLock = new Object();
    private volatile Context appContext;
    private android.database.ContentObserver configObserver;
    private FileObserver configFileObserver;

    private boolean lastOriginalCamera;
    private int lastRotation;
    private String lastVideo = "";
    private String lastImage = "";
    private String lastMode = ConfigManager.REPLACE_MODE_VIDEO;
    private boolean lastFpd = false;
    private String lastSourceType = ConfigManager.MEDIA_SOURCE_LOCAL;
    private String lastStreamUrl = "";
    private volatile String lastExtractedMediaKey = "";

    public ConfigWatcher(Callback callback) {
        this.callback = callback;
    }

    /**
     * Register all observers and receivers.
     * Safe to call from background warmup thread.
     */
    public void init(final Context context) {
        if (configObserver != null)
            return; // already initialized

        this.appContext = context != null ? context.getApplicationContext() : null;
        LogUtil.log("【CS】初始化配置监听");
        snapshotCurrentState();

        // If ContentProvider is available and force_private_dir is off, remove any stale
        // vcam_private.mp4 so VideoManager.getVideoPFD() always reads the latest video from Provider.
        if (VideoManager.isProviderAvailable()
                && !VideoManager.getConfig().getBoolean(ConfigManager.KEY_FORCE_PRIVATE_DIR, false)) {
            deletePrivateCachedVideo();
        }

        Handler mainHandler = new Handler(Looper.getMainLooper());
        configObserver = new android.database.ContentObserver(mainHandler) {
            @Override
            public void onChange(boolean selfChange) {
                super.onChange(selfChange);
                LogUtil.log("【CS】Provider 配置变更");
                VideoManager.getConfig().forceReload();
                dispatchConfigChanges(null);
            }
        };

        boolean observerRegistered = false;
        try {
            context.getContentResolver().registerContentObserver(IpcContract.URI_CONFIG, true, configObserver);
            observerRegistered = true;
        } catch (Exception e) {
            LogUtil.log("【CS】注册 ContentObserver 失败: " + e);
        }

        // Fallback: FileObserver when Provider unavailable
        if (!observerRegistered) {
            LogUtil.log("【CS】降级到 FileObserver 监听");
            try {
                String configDir = ConfigManager.DEFAULT_CONFIG_DIR;
                configFileObserver = new FileObserver(configDir,
                        FileObserver.MODIFY | FileObserver.CREATE | FileObserver.MOVED_TO) {
                    @Override
                    public void onEvent(int event, String path) {
                        if (path != null && path.endsWith(".json")) {
                            LogUtil.log("【CS】文件变更: " + path);
                            mainHandler.postDelayed(() -> {
                                VideoManager.getConfig().forceReload();
                                dispatchConfigChanges(null);
                            }, 200);
                        }
                    }
                };
                configFileObserver.startWatching();
                LogUtil.log("【CS】FileObserver 已启动: " + configDir);
            } catch (Exception e) {
                LogUtil.log("【CS】FileObserver 启动失败: " + e);
            }
        }

        // BroadcastReceiver for control signals & configuration updates
        registerBroadcastReceiver(context);

        // Always register this hooked app with host ConfigReceiver immediately so future
        // rotate / camera-source / next-video broadcasts are delivered explicitly to this package.
        mainHandler.post(() -> VideoManager.getConfig().requestConfig(context));
    }

    private void snapshotCurrentState() {
        synchronized (stateLock) {
            ConfigManager config = VideoManager.getConfig();
            lastOriginalCamera = SwitchablePreview.useOriginalCamera();
            lastRotation = config.getInt(ConfigManager.KEY_VIDEO_ROTATION_OFFSET, 0);
            lastVideo = config.getString(ConfigManager.KEY_SELECTED_VIDEO, "");
            lastImage = config.getString(ConfigManager.KEY_SELECTED_IMAGE, "");
            lastMode = config.getString(ConfigManager.KEY_REPLACE_MODE, ConfigManager.REPLACE_MODE_VIDEO);
            lastFpd = config.getBoolean(ConfigManager.KEY_FORCE_PRIVATE_DIR, false);
            lastSourceType = config.getString(ConfigManager.KEY_MEDIA_SOURCE_TYPE, ConfigManager.MEDIA_SOURCE_LOCAL);
            lastStreamUrl = config.getString(ConfigManager.KEY_STREAM_URL, "");
        }
    }

    private void registerBroadcastReceiver(final Context context) {
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    String action = intent.getAction();
                    if (IpcContract.ACTION_UPDATE_CONFIG.equals(action)) {
                        handleConfigUpdate(intent);
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(IpcContract.ACTION_UPDATE_CONFIG);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
            LogUtil.log("【CS】广播接收器已注册 (RECEIVER_EXPORTED)");
        } catch (Exception e) {
            LogUtil.log("【CS】注册广播接收器失败: " + e);
        }
    }

    private void handleConfigUpdate(Intent intent) {
        ConfigManager config = VideoManager.getConfig();
        String configJson = intent.getStringExtra(IpcContract.EXTRA_CONFIG_JSON);
        if (configJson == null)
            return;

        config.updateConfigFromJSON(configJson);
        dispatchConfigChanges(intent);
    }

    private void deletePrivateCachedVideo() {
        Context ctx = appContext != null ? appContext : HookMain.toast_content;
        if (ctx == null) {
            return;
        }
        try {
            File privateVideo = new File(ctx.getFilesDir(), "vcam_private.mp4");
            if (privateVideo.exists()) {
                boolean deleted = privateVideo.delete();
                LogUtil.log("【CS】清理旧私有视频缓存 vcam_private.mp4: " + deleted);
            }
        } catch (Throwable ignored) {
        }
    }

    private void dispatchConfigChanges(Intent broadcastIntent) {
        boolean cameraSourceChanged;
        boolean mediaChanged;
        boolean rotationChanged;
        boolean newOriginal;
        boolean newFpd;
        int newRotation;
        String currentMediaKey;

        synchronized (stateLock) {
            ConfigManager config = VideoManager.getConfig();
            newOriginal = SwitchablePreview.useOriginalCamera();
            newRotation = config.getInt(ConfigManager.KEY_VIDEO_ROTATION_OFFSET, 0);
            String newVideo = config.getString(ConfigManager.KEY_SELECTED_VIDEO, "");
            String newImage = config.getString(ConfigManager.KEY_SELECTED_IMAGE, "");
            String newMode = config.getString(ConfigManager.KEY_REPLACE_MODE, ConfigManager.REPLACE_MODE_VIDEO);
            newFpd = config.getBoolean(ConfigManager.KEY_FORCE_PRIVATE_DIR, false);
            String newSourceType = config.getString(ConfigManager.KEY_MEDIA_SOURCE_TYPE, ConfigManager.MEDIA_SOURCE_LOCAL);
            String newStreamUrl = config.getString(ConfigManager.KEY_STREAM_URL, "");

            cameraSourceChanged = (lastOriginalCamera != newOriginal);
            rotationChanged = (lastRotation != newRotation);
            mediaChanged = !lastVideo.equals(newVideo) ||
                    !lastImage.equals(newImage) ||
                    !lastMode.equals(newMode) ||
                    (lastFpd != newFpd) ||
                    !lastSourceType.equals(newSourceType) ||
                    !lastStreamUrl.equals(newStreamUrl);

            lastOriginalCamera = newOriginal;
            lastRotation = newRotation;
            lastVideo = newVideo;
            lastImage = newImage;
            lastMode = newMode;
            lastFpd = newFpd;
            lastSourceType = newSourceType;
            lastStreamUrl = newStreamUrl;

            currentMediaKey = newVideo + "|" + newImage + "|" + newMode + "|" + newFpd
                    + "|" + newSourceType + "|" + newStreamUrl;
        }

        boolean providerAvailable = VideoManager.isProviderAvailable();
        boolean binderUpdatedPrivateVideo = false;

        if (!newOriginal) {
            if (providerAvailable && !newFpd) {
                // Provider can serve the latest video directly without stale private cache blocking it.
                if (mediaChanged || cameraSourceChanged) {
                    deletePrivateCachedVideo();
                    lastExtractedMediaKey = "";
                }
            } else {
                // Need private cache (force_private_dir enabled, or Provider unavailable in sandboxed app).
                if (broadcastIntent != null && broadcastIntent.hasExtra(IpcContract.EXTRA_VIDEO_BUNDLE)) {
                    if (!currentMediaKey.equals(lastExtractedMediaKey)) {
                        // Delete old cache first so equal-size videos/pseudo-videos are never skipped.
                        deletePrivateCachedVideo();
                        if (extractVideoFromBinder(broadcastIntent)) {
                            lastExtractedMediaKey = currentMediaKey;
                            binderUpdatedPrivateVideo = true;
                        }
                    }
                } else if (mediaChanged && providerAvailable) {
                    // ContentObserver fired first with force_private_dir=true: clear stale cache so
                    // VideoManager.updateVideoPath(false) copies the fresh video from URI_VIDEO.
                    deletePrivateCachedVideo();
                    lastExtractedMediaKey = "";
                }
            }
        }

        if (cameraSourceChanged) {
            LogUtil.log("【CS】配置更新: 相机源切换 useOriginalCamera=" + newOriginal);
            callback.onCameraSourceChanged();
        }
        if (mediaChanged || binderUpdatedPrivateVideo) {
            VideoManager.updateVideoPath(false);
            callback.onMediaSourceChanged();
            LogUtil.log("【CS】配置更新: 媒体源变化，重启播放器");
        }
        if (rotationChanged) {
            LogUtil.log("【CS】配置更新: 旋转 " + newRotation + "°");
            callback.onRotationChanged(newRotation);
        }
        if (!cameraSourceChanged && !mediaChanged && !binderUpdatedPrivateVideo && !rotationChanged) {
            LogUtil.log("【CS】配置更新: 无变化");
        }
    }

    private boolean extractVideoFromBinder(Intent intent) {
        android.os.Bundle bundle = intent.getBundleExtra(IpcContract.EXTRA_VIDEO_BUNDLE);
        if (bundle == null) {
            return false;
        }
        android.os.IBinder binder = bundle.getBinder(IpcContract.EXTRA_VIDEO_BINDER);
        if (binder == null) {
            LogUtil.log("【CS】video_binder 为 null");
            return false;
        }
        android.os.Parcel data = android.os.Parcel.obtain();
        android.os.Parcel reply = android.os.Parcel.obtain();
        try {
            binder.transact(1, data, reply, 0);
            reply.readException();
            int hasFd = reply.readInt();
            if (hasFd != 0) {
                android.os.ParcelFileDescriptor pfd = android.os.ParcelFileDescriptor.CREATOR.createFromParcel(reply);
                if (pfd != null) {
                    LogUtil.log("【CS】Binder 视频 FD 已获取，拷贝到私有目录");
                    VideoManager.copyToPrivateDir(pfd);
                    pfd.close();
                    return true;
                } else {
                    LogUtil.log("【CS】Binder PFD 为 null");
                }
            }
        } catch (Exception e) {
            LogUtil.log("【CS】Binder 获取 FD 失败: " + e);
        } finally {
            data.recycle();
            reply.recycle();
        }
        return false;
    }
}
