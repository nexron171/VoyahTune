package ru.big.town.common;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.service.media.MediaBrowserService;

import java.util.ArrayList;
import java.util.List;

public final class SteeringMediaSettings {
    public static final String PLAYER_PACKAGE = "steeringMediaPlayer";
    public static final String DISABLED = "";
    private static final String NATIVE_PACKAGE = "ru.big.town.anative";

    private SteeringMediaSettings() {}

    public static List<ResolveInfo> accessibleBrowserServices(
            PackageManager packageManager, String playerPackage) {
        Intent intent = new Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(playerPackage);
        List<ResolveInfo> accessible = new ArrayList<>();
        for (ResolveInfo resolved : packageManager.queryIntentServices(intent, 0)) {
            ServiceInfo service = resolved.serviceInfo;
            if (service != null && service.exported
                    && (playerPackage == null || playerPackage.equals(service.packageName))
                    && (service.permission == null || packageManager.checkPermission(
                            service.permission, NATIVE_PACKAGE) == PackageManager.PERMISSION_GRANTED)) {
                accessible.add(resolved);
            }
        }
        return accessible;
    }
}
