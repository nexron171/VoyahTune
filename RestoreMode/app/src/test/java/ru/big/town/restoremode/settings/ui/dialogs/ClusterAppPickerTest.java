package ru.big.town.restoremode.settings.ui.dialogs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowPackageManager;

import ru.big.town.common.VehiclePlatform;
import ru.big.town.restoremode.R;
import ru.big.town.restoremode.vehicle.steering.SteeringActionStore;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, application = Application.class)
public class ClusterAppPickerTest {
    private ActivityController<AppCompatActivity> controller;
    private AppCompatActivity activity;
    private SharedPreferences preferences;
    private FrameLayout anchor;

    @Before
    public void setUp() {
        controller = Robolectric.buildActivity(AppCompatActivity.class);
        activity = controller.get();
        activity.setTheme(R.style.Theme_RestoreMode_Settings);
        controller.setup();
        anchor = new FrameLayout(activity);
        activity.setContentView(anchor);
        preferences = activity.getSharedPreferences("steering", 0);
    }

    @After
    public void tearDown() {
        controller.pause().stop().destroy();
    }

    @Test
    public void shortAndLongPressesKeepTheirOwnAppAndPlacement() {
        registerLauncher("com.example.maps", "Карты");
        registerLauncher("com.example.music", "Музыка");
        registerLauncher("com.qinggan.instrumentcard", "Штатная карточка");

        choose("steerStarShort", "com.example.maps", "В левой медиакарточке");
        choose("steerStarLong", "com.example.music", "В центре приборной панели");
        assertEquals(
                List.of("cluster_app:media:com.example.maps"),
                SteeringActionStore.load(preferences, "steerStarShort"));
        assertEquals(
                List.of("cluster_app:center:com.example.music"),
                SteeringActionStore.load(preferences, "steerStarLong"));
        assertTrue(
                SettingsActionPicker.label(
                                activity, preferences, "cluster_app:center:com.example.music")
                        .contains("центр приборной панели"));
    }

    @Test
    public void mediaOnlyPlatformsAcceptImmediatelyWithoutShowingALocationDialog() {
        for (VehiclePlatform model : List.of(VehiclePlatform.H97X, VehiclePlatform.H97Y)) {
            android.app.Dialog previous = ShadowDialog.getLatestDialog();
            List<String> result = new ArrayList<>();
            SettingsActionPicker.pickClusterPlacement(
                    activity, model, "com.example.maps", result::add);
            assertEquals(List.of("cluster_app:media:com.example.maps"), result);
            assertSame(previous, ShadowDialog.getLatestDialog());
        }
    }

    @Test
    public void cancellingTheCardChoiceDoesNotCommitAnAssignment() {
        List<String> result = new ArrayList<>();
        SettingsActionPicker.pickClusterPlacement(
                activity, VehiclePlatform.H97C, "com.example.maps", result::add);
        latestDialog().getButton(DialogInterface.BUTTON_NEGATIVE).performClick();
        assertTrue(result.isEmpty());
    }

    @Test
    @Config(qualifiers = "w1000dp-h600dp-land")
    public void actionPickerDisplaysLargeCardsInTwoColumnsUnderTheirHeading() {
        List<String> result = new ArrayList<>();
        SettingsActionPicker.show(activity, preferences, anchor, result::add);
        AlertDialog picker = latestDialog();
        View decor = picker.getWindow().getDecorView();
        int width = dp(960);
        int height = dp(540);
        decor.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, width, height);

        TextView heading = findText(decor, "Обогрев и комфорт");
        Button enable = (Button) findText(decor, "Обогрев руля: включить");
        Button disable = (Button) findText(decor, "Обогрев руля: выключить");
        Button toggle = (Button) findText(decor, "Обогрев руля: вкл/выкл");
        View grid = (View) enable.getParent();
        assertTrue(heading.isAccessibilityHeading());
        assertSame(heading.getParent(), grid.getParent());
        assertTrue(heading.getBottom() < grid.getTop());
        assertEquals(enable.getTop(), disable.getTop());
        assertEquals(enable.getHeight(), disable.getHeight());
        assertTrue(enable.getWidth() > 0);
        assertTrue(enable.getRight() < disable.getLeft());
        assertTrue(toggle.getTop() > enable.getBottom());
        assertTrue(enable.getTextSize() >= TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 24, activity.getResources().getDisplayMetrics()));
        ScrollView scroll = (ScrollView) grid.getParent().getParent();
        assertTrue(scroll.canScrollVertically(1));
        assertTrue(enable.performClick());
        assertEquals(List.of("wheel_heat:on"), result);
        assertFalse(picker.isShowing());
    }

    private void choose(String slot, String packageName, String placement) {
        SettingsActionPicker.show(
                activity,
                preferences,
                anchor,
                action -> SteeringActionStore.save(preferences, slot, List.of(action)));
        View picker = latestDialog().getWindow().getDecorView();
        assertTrue(findText(picker, "Открыть приложение на приборной панели…").performClick());
        ListView apps = latestDialog().getListView();
        for (int i = 0; i < apps.getCount(); i++) {
            assertFalse(
                    apps.getItemAtPosition(i).toString().contains("com.qinggan.instrumentcard"));
        }
        clickItem(packageName);
        clickItem(placement);
    }

    private void registerLauncher(String packageName, String label) {
        ComponentName component = ComponentName.createRelative(packageName, ".MainActivity");
        ShadowPackageManager manager = shadowOf(activity.getPackageManager());
        manager.addActivityIfNotPresent(component).nonLocalizedLabel = label;
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_LAUNCHER);
        manager.addIntentFilterForActivity(component, filter);
    }

    private static AlertDialog latestDialog() {
        return (AlertDialog) ShadowDialog.getLatestDialog();
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private static TextView findText(View root, String text) {
        ArrayList<View> matches = new ArrayList<>();
        root.findViewsWithText(matches, text, View.FIND_VIEWS_WITH_TEXT);
        for (View match : matches) {
            if (match instanceof TextView && text.contentEquals(((TextView) match).getText())) {
                return (TextView) match;
            }
        }
        throw new AssertionError("Missing dialog text: " + text);
    }

    private static void clickItem(String text) {
        ListView list = latestDialog().getListView();
        for (int i = 0; i < list.getCount(); i++) {
            if (list.getItemAtPosition(i).toString().contains(text)) {
                list.performItemClick(null, i, i);
                return;
            }
        }
        throw new AssertionError("Missing dialog item: " + text);
    }
}
