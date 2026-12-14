package io.github.zensu357.camswap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import io.github.zensu357.camswap.utils.LogUtil;

public class ConfigReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (IpcContract.ACTION_REQUEST_CONFIG.equals(intent.getAction())) {
            String requesterPackage = intent.getStringExtra(IpcContract.EXTRA_REQUESTER_PACKAGE);
            if (requesterPackage == null || requesterPackage.isEmpty()) {
                LogUtil.log("【CS-Host】配置请求缺少 requester_package，已忽略");
                return;
            }

            LogUtil.log("【CS-Host】收到配置请求，正在发送当前配置 config request received");
            // Instantiate ConfigManager and reload directly from file in host process
            ConfigManager cm = new ConfigManager(false);
            cm.setSkipProviderReload(true);
            cm.setContext(context);
            cm.forceReload();
            cm.syncInactiveSessionToDiskIfStale();

            try {
                context.getPackageManager().getPackageInfo(requesterPackage, 0);
            } catch (Exception e) {
                LogUtil.log("【CS-Host】配置请求来源包不存在: " + requesterPackage);
                return;
            }

            java.util.Set<String> targetPackages = cm.getTargetPackages();
            if (!requesterPackage.equals(context.getPackageName())
                    && !targetPackages.isEmpty()
                    && !targetPackages.contains(requesterPackage)) {
                LogUtil.log("【CS-Host】拒绝向未授权包发送配置: " + requesterPackage);
                return;
            }

            // Remember this hooked client so future rotate/switch/session actions send explicit broadcasts to it
            ConfigManager.registerActiveClientPackage(context, requesterPackage);

            // Send broadcast response
            cm.sendConfigBroadcast(context, requesterPackage);
        }
    }
}
