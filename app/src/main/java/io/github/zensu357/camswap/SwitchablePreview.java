package io.github.zensu357.camswap;

import io.github.zensu357.camswap.utils.VideoManager;

/**
 * Simple runtime soft-switch helper for toggling between the physical camera
 * and virtual camera without restarting the target app.
 */
public final class SwitchablePreview {
    private SwitchablePreview() {
    }

    public static boolean useOriginalCamera() {
        ConfigManager config = VideoManager.getConfig();
        if (config == null) {
            return false;
        }
        return config.getBoolean(ConfigManager.KEY_USE_ORIGINAL_CAMERA, false)
                || config.getBoolean(ConfigManager.KEY_DISABLE_MODULE, false);
    }
}
