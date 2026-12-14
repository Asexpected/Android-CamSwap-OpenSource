package io.github.zensu357.camswap;

import io.github.zensu357.camswap.utils.VideoManager;

/**
 * Runtime soft-switch helper (Plan A: pure native bypass when CamSwap is not opened
 * or when the user switches back to the original camera).
 */
public final class SwitchablePreview {
    private SwitchablePreview() {
    }

    public static boolean isHostSessionActive() {
        ConfigManager config = VideoManager.getConfig();
        if (config == null) {
            return false;
        }
        if (!config.getBoolean(ConfigManager.KEY_HOST_SESSION_ACTIVE, false)) {
            return false;
        }
        int savedBoot = config.getInt(ConfigManager.KEY_HOST_BOOT_COUNT, -1);
        if (savedBoot > 0) {
            int currentBoot = ConfigManager.getCurrentBootCount(HookMain.toast_content);
            if (currentBoot > 0 && savedBoot != currentBoot) {
                return false;
            }
        }
        return true;
    }

    public static boolean useOriginalCamera() {
        ConfigManager config = VideoManager.getConfig();
        if (config == null) {
            return true;
        }
        if (config.getBoolean(ConfigManager.KEY_DISABLE_MODULE, false)) {
            return true;
        }
        if (!isHostSessionActive()) {
            return true;
        }
        return config.getBoolean(ConfigManager.KEY_USE_ORIGINAL_CAMERA, false);
    }
}
