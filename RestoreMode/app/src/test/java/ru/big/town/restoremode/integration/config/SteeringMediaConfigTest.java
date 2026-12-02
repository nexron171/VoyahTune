package ru.big.town.restoremode.integration.config;

import static org.junit.Assert.assertEquals;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.service.media.MediaBrowserService;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import ru.big.town.common.SteeringMediaSettings;
import ru.big.town.restoremode.widgets.media.MediaSourceCatalog;

import java.util.Set;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, application = Application.class)
public class SteeringMediaConfigTest {
    @Test
    public void publishesDisabledByDefaultAndAfterClearingTheSelection() {
        Application application = RuntimeEnvironment.getApplication();
        SharedPreferences preferences = application.getSharedPreferences("DrivePreferences", Context.MODE_PRIVATE);
        assertEquals(SteeringMediaSettings.DISABLED, publish(application, preferences));

        preferences.edit().putString(SteeringMediaSettings.PLAYER_PACKAGE, "test.music").apply();
        assertEquals("test.music", publish(application, preferences));

        preferences.edit().putString(SteeringMediaSettings.PLAYER_PACKAGE, SteeringMediaSettings.DISABLED).apply();
        assertEquals(SteeringMediaSettings.DISABLED, publish(application, preferences));
    }

    @Test
    public void offersOnlyPlayersWithAnAccessibleBrowserService() {
        Application application = RuntimeEnvironment.getApplication();
        ResolveInfo activity = new ResolveInfo();
        activity.activityInfo = new ActivityInfo();
        activity.activityInfo.packageName = "test.activity";
        activity.nonLocalizedLabel = "Activity only";
        shadowOf(application.getPackageManager()).addResolveInfoForIntent(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC), activity);
        addService(application, "test.private", false, null);
        addService(application, "test.permission", true, "test.ungranted");
        addService(application, "test.public", true, null);

        assertEquals(Set.of("test.public"), MediaSourceCatalog.installedMediaApps(application).keySet());
    }

    private static void addService(Application application, String packageName, boolean exported,
            String permission) {
        ResolveInfo service = new ResolveInfo();
        service.serviceInfo = new ServiceInfo();
        service.serviceInfo.packageName = packageName;
        service.serviceInfo.name = packageName + ".Browser";
        service.serviceInfo.exported = exported;
        service.serviceInfo.permission = permission;
        service.nonLocalizedLabel = packageName;
        shadowOf(application.getPackageManager()).addResolveInfoForIntent(
                new Intent(MediaBrowserService.SERVICE_INTERFACE), service);
    }

    private static String publish(Application application, SharedPreferences preferences) {
        SplitConfigSync.pushSteering(application, preferences);
        Intent config = shadowOf(application).getBroadcastIntents().stream()
                .filter(intent -> "ru.big.town.anative.STEER_CONFIG".equals(intent.getAction()))
                .reduce((previous, newest) -> newest)
                .orElseThrow();
        return config.getStringExtra(SteeringMediaSettings.PLAYER_PACKAGE);
    }
}
