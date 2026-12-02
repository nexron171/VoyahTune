package ru.big.town.restoremode.settings.shell;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Switch;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.shape.MaterialShapeDrawable;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.util.ArrayList;

import ru.big.town.restoremode.AdvanceActivity;
import ru.big.town.restoremode.R;
import ru.big.town.restoremode.appearance.ContrastSurface;
import ru.big.town.restoremode.settings.core.SettingsSection;
import ru.big.town.restoremode.settings.ui.dialogs.SettingsDialogs;
import ru.big.town.restoremode.settings.ui.list.SettingsList;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, application = Application.class, qualifiers = "land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class SettingsContrastTest {
    @Test
    public void dialogWindowsUseTheContrastOfTheirOwnSurfaces() {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class)) {
            Activity activity = controller.get();
            activity.setTheme(R.style.Theme_RestoreMode_Settings);
            controller.setup();
            int originalSurface = dialogSurface(SettingsDialogs.material(activity, R.style.SettingsDialog));
            activity.setTheme(R.style.Theme_RestoreMode_Settings_HighContrast);

            TextView lightPanel = new TextView(activity);
            lightPanel.setBackgroundColor(Color.WHITE);
            lightPanel.setText("Светлый фон");
            lightPanel.setTextColor(0xff999999);
            MaterialAlertDialogBuilder builder = SettingsDialogs.material(activity, R.style.SettingsDialog);
            assertEquals(originalSurface, dialogSurface(builder));
            androidx.appcompat.app.AlertDialog material = builder.setView(lightPanel).show();
            try {
                material.getWindow().getDecorView().getViewTreeObserver().dispatchOnPreDraw();
                assertTrue(ColorUtils.calculateContrast(
                        lightPanel.getCurrentTextColor(), Color.WHITE) > 10);
            } finally {
                material.dismiss();
            }

            TextView darkPanel = new TextView(activity);
            darkPanel.setBackgroundColor(Color.BLACK);
            darkPanel.setText("Тёмный фон");
            darkPanel.setTextColor(0xff666666);
            android.app.AlertDialog platform = SettingsDialogs.platform(activity)
                    .setView(darkPanel)
                    .show();
            try {
                platform.getWindow().getDecorView().getViewTreeObserver().dispatchOnPreDraw();
                assertTrue(ColorUtils.calculateContrast(
                        darkPanel.getCurrentTextColor(), Color.BLACK) > 10);
            } finally {
                platform.dismiss();
            }
        }
    }

    private static int dialogSurface(MaterialAlertDialogBuilder builder) {
        return ((MaterialShapeDrawable) builder.getBackground()).getFillColor().getDefaultColor();
    }

    @Test
    public void textAndHintsFollowChangingSurfacesAndStates() {
        Intent intent = new Intent(RuntimeEnvironment.getApplication(), AdvanceActivity.class)
                .putExtra(SettingsActivity.EXTRA_SECTION, SettingsSection.OTHER.identifier);
        try (ActivityController<AdvanceActivity> controller =
                Robolectric.buildActivity(AdvanceActivity.class, intent).setup()) {
            findContrastSwitch(controller.get()).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            AdvanceActivity activity = controller.get();
            FrameLayout panel = new FrameLayout(activity);
            EditText field = new EditText(activity);
            field.setBackgroundColor(Color.TRANSPARENT);
            field.setTextColor(new ColorStateList(
                    new int[][] {{-android.R.attr.state_enabled}, {}},
                    new int[] {0xff888888, 0xff999999}));
            field.setHintTextColor(0xff999999);
            field.setHint("Поле");
            panel.addView(field);
            FrameLayout section = activity.findViewById(R.id.settingsSectionContainer);
            activity.addContentView(panel, new FrameLayout.LayoutParams(300, 100));

            panel.setBackgroundColor(Color.WHITE);
            section.getViewTreeObserver().dispatchOnPreDraw();
            assertTrue(ColorUtils.calculateContrast(field.getCurrentTextColor(), Color.WHITE) > 10);
            assertTrue(ColorUtils.calculateContrast(field.getCurrentHintTextColor(), Color.WHITE) > 10);

            panel.setBackgroundColor(Color.BLACK);
            field.setEnabled(false);
            section.getViewTreeObserver().dispatchOnPreDraw();
            assertTrue(ColorUtils.calculateContrast(field.getCurrentTextColor(), Color.BLACK) > 10);

            field.setTextColor(0xff438c64);
            section.getViewTreeObserver().dispatchOnPreDraw();
            assertTrue(ColorUtils.calculateContrast(field.getCurrentTextColor(), Color.BLACK) > 10);
        }
    }

    @Test
    public void togglePersistsAndRestoresOriginalTextStyle() {
        Intent intent = new Intent(RuntimeEnvironment.getApplication(), AdvanceActivity.class)
                .putExtra(SettingsActivity.EXTRA_SECTION, SettingsSection.OTHER.identifier);
        try (ActivityController<AdvanceActivity> controller =
                Robolectric.buildActivity(AdvanceActivity.class, intent).setup()) {
            AdvanceActivity activity = controller.get();
            Switch contrast = findContrastSwitch(activity);
            assertFalse(contrast.isChecked());
            int originalBackground = screenColor(activity);
            int originalCard = contrastCardColor(contrast);
            int originalNavigation = selectedNavigationColor(activity);
            TextView eyebrow = activity.findViewById(R.id.settingsEyebrow);
            TextView description = findDescription(activity);
            int originalColor = eyebrow.getCurrentTextColor();
            int originalDescriptionColor = description.getCurrentTextColor();
            float originalSize = eyebrow.getTextSize();
            float originalDescriptionSize = description.getTextSize();
            float originalTitleSize = ((TextView) activity.findViewById(R.id.sectionTitle))
                    .getTextSize();
            contrast.performClick();
            shadowOf(Looper.getMainLooper()).idle();

            assertNotSame(activity, controller.get());
            activity = controller.get();
            contrast = findContrastSwitch(activity);
            assertTrue(contrast.isChecked());
            activity.getWindow().getDecorView().getViewTreeObserver().dispatchOnPreDraw();
            eyebrow = activity.findViewById(R.id.settingsEyebrow);
            description = findDescription(activity);
            assertTrue(eyebrow.getTextSize() > originalSize);
            assertTrue(description.getTextSize() > originalDescriptionSize);
            int background = screenColor(activity);
            assertEquals(originalBackground, background);
            assertEquals(0xff13171e, background);
            assertTrue(ColorUtils.calculateContrast(eyebrow.getCurrentTextColor(), background)
                    > ColorUtils.calculateContrast(originalColor, originalBackground));
            int card = contrastCardColor(contrast);
            assertEquals(originalCard, card);
            assertEquals(0xff1c222d, card);
            assertEquals(originalNavigation, selectedNavigationColor(activity));
            assertTrue(ColorUtils.calculateLuminance(card) > ColorUtils.calculateLuminance(background));
            assertTrue(ColorUtils.calculateContrast(description.getCurrentTextColor(), card)
                    > ColorUtils.calculateContrast(originalDescriptionColor, originalCard));
            assertEquals(originalTitleSize,
                    ((TextView) activity.findViewById(R.id.sectionTitle)).getTextSize(), 0.01f);
            TextView apply = activity.findViewById(R.id.buttonApplyAdvance);
            assertTrue(ColorUtils.calculateContrast(
                    apply.getCurrentTextColor(), activity.getColor(R.color.settings_accent)) > 10);
            contrast.performClick();
            shadowOf(Looper.getMainLooper()).idle();

            assertNotSame(activity, controller.get());
            activity = controller.get();
            contrast = findContrastSwitch(activity);
            assertFalse(contrast.isChecked());
            assertEquals(originalBackground, screenColor(activity));
            assertEquals(originalCard, contrastCardColor(contrast));
            eyebrow = activity.findViewById(R.id.settingsEyebrow);
            assertEquals(originalSize, eyebrow.getTextSize(), 0.01f);
            assertEquals(originalColor, eyebrow.getCurrentTextColor());
            description = findDescription(activity);
            assertEquals(originalDescriptionSize, description.getTextSize(), 0.01f);
            assertEquals(originalDescriptionColor, description.getCurrentTextColor());
        }
    }

    private static int screenColor(AdvanceActivity activity) {
        return ((ColorDrawable) activity.findViewById(R.id.main).getBackground()).getColor();
    }

    private static int selectedNavigationColor(AdvanceActivity activity) {
        View item = activity.findViewById(R.id.navOther);
        return ((ContrastSurface) item.getBackground().getCurrent()).colorOver(screenColor(activity));
    }

    private static int contrastCardColor(Switch toggle) {
        View card = (View) toggle.getParent().getParent();
        return ((GradientDrawable) card.getBackground()).getColor().getDefaultColor();
    }

    private static Switch findContrastSwitch(AdvanceActivity activity) {
        SettingsList settings = activity.findViewById(R.id.settingsList);
        for (int position = 0; position < settings.getAdapter().getItemCount(); position++) {
            settings.scrollToPosition(position);
            shadowOf(Looper.getMainLooper()).idle();
            settings.measure(
                    View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY));
            settings.layout(0, 0, 1400, 720);
            Switch toggle = settings.findViewById(R.id.switchSettingsHighContrast);
            if (toggle != null) {
                return toggle;
            }
        }
        throw new AssertionError("Contrast switch in Other settings");
    }

    private static TextView findDescription(AdvanceActivity activity) {
        ArrayList<View> matches = new ArrayList<>();
        activity.findViewById(R.id.settingsList).findViewsWithText(
                matches,
                activity.getString(R.string.settings_high_contrast_description),
                View.FIND_VIEWS_WITH_TEXT);
        assertEquals(1, matches.size());
        return (TextView) matches.get(0);
    }
}
