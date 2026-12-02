package ru.big.town.restoremode.settings.ui.style;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import com.google.android.material.shape.MaterialShapeDrawable;

import ru.big.town.restoremode.R;
import ru.big.town.restoremode.appearance.ContrastSurface;

public final class SettingsContrast {
    private static final String PREFERENCE = "settingsHighContrast";
    private static final int MINIMUM_TEXT_SP = 20;
    private static final int MINIMUM_EYEBROW_SP = 16;
    private static final double READABLE_CONTRAST = 7.0;
    private static final float CONTRAST_BLEND = 0.85f;

    private SettingsContrast() {}

    public static boolean isEnabled(SharedPreferences preferences) {
        return preferences.getBoolean(PREFERENCE, false);
    }

    public static void setEnabled(SharedPreferences preferences, boolean enabled) {
        preferences.edit().putBoolean(PREFERENCE, enabled).apply();
    }

    public static boolean isEnabled(Context context) {
        TypedValue value = new TypedValue();
        return context.getTheme().resolveAttribute(R.attr.settingsHighContrast, value, true)
                && value.data != 0;
    }

    public static void watch(View root) {
        if (isEnabled(root.getContext())) {
            int background = SettingsDesign.themeColor(
                    root.getContext(), R.attr.settingsBackgroundColor, R.color.settings_background);
            // Stateful backgrounds and text set by adapters can change after inflation.
            root.getViewTreeObserver().addOnPreDrawListener(() -> !applyToTree(root, background));
        }
    }

    public static void applyTo(View root) {
        if (isEnabled(root.getContext())) {
            int background = SettingsDesign.themeColor(
                    root.getContext(), R.attr.settingsBackgroundColor, R.color.settings_background);
            applyToTree(root, background);
        }
    }

    private static boolean applyToTree(View view, int parentBackground) {
        if (view.getVisibility() != View.VISIBLE) {
            return false;
        }
        int background = surfaceColor(view, parentBackground);
        boolean layoutChanged = false;
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            layoutChanged = enlargeText(text);
            setTextColors(text, background);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                layoutChanged |= applyToTree(group.getChildAt(index), background);
            }
        }
        return layoutChanged;
    }

    private static int surfaceColor(View view, int parentBackground) {
        Drawable background = view.getBackground();
        if (background == null) {
            return parentBackground;
        }
        ColorStateList tint = view.getBackgroundTintList();
        if (tint != null) {
            int color = tint.getColorForState(view.getDrawableState(), tint.getDefaultColor());
            return ColorUtils.compositeColors(color, parentBackground);
        }
        return surfaceColor(background, parentBackground);
    }

    private static int surfaceColor(Drawable drawable, int parentBackground) {
        Drawable current = drawable.getCurrent();
        if (current != drawable && current != null) {
            return surfaceColor(current, parentBackground);
        }
        if (drawable instanceof InsetDrawable) {
            Drawable content = ((InsetDrawable) drawable).getDrawable();
            return content == null ? parentBackground : surfaceColor(content, parentBackground);
        }
        if (drawable instanceof LayerDrawable) {
            LayerDrawable layers = (LayerDrawable) drawable;
            int background = parentBackground;
            for (int index = 0; index < layers.getNumberOfLayers(); index++) {
                if (layers.getId(index) != android.R.id.mask) {
                    background = surfaceColor(layers.getDrawable(index), background);
                }
            }
            return background;
        }
        if (drawable instanceof ColorDrawable) {
            return ColorUtils.compositeColors(((ColorDrawable) drawable).getColor(), parentBackground);
        }
        if (drawable instanceof GradientDrawable) {
            GradientDrawable gradient = (GradientDrawable) drawable;
            ColorStateList fill = gradient.getColor();
            if (fill != null) {
                return compositeFill(fill, drawable.getState(), parentBackground);
            }
            int[] stops = gradient.getColors();
            if (stops != null && stops.length >= 2) {
                int middle = stops.length / 2;
                int color = stops.length % 2 == 0
                        ? ColorUtils.blendARGB(stops[middle - 1], stops[middle], 0.5f)
                        : stops[middle];
                return ColorUtils.compositeColors(color, parentBackground);
            }
        }
        if (drawable instanceof MaterialShapeDrawable) {
            MaterialShapeDrawable shape = (MaterialShapeDrawable) drawable;
            ColorStateList tint = shape.getTintList();
            return compositeFill(
                    tint == null ? shape.getFillColor() : tint, drawable.getState(), parentBackground);
        }
        if (drawable instanceof ContrastSurface) {
            return ((ContrastSurface) drawable).colorOver(parentBackground);
        }
        return parentBackground;
    }

    private static int compositeFill(ColorStateList fill, int[] state, int parentBackground) {
        if (fill == null) {
            return parentBackground;
        }
        int color = fill.getColorForState(state, fill.getDefaultColor());
        return ColorUtils.compositeColors(color, parentBackground);
    }

    private static boolean enlargeText(TextView text) {
        int minimumSp = text.getId() == R.id.settingsEyebrow ? MINIMUM_EYEBROW_SP : MINIMUM_TEXT_SP;
        float minimumPixels = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, minimumSp, text.getResources().getDisplayMetrics());
        if (text.getTextSize() < minimumPixels) {
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, minimumSp);
            SettingsDesign.applyLineHeight(text);
            return true;
        }
        return false;
    }

    private static void setTextColors(TextView text, int background) {
        ColorStateList foreground = text.getTextColors();
        ColorStateList contrast = withContrast(foreground, background);
        if (contrast != foreground) {
            text.setTextColor(contrast);
        }
        ColorStateList hints = text.getHintTextColors();
        ColorStateList hintContrast = withContrast(hints, background);
        if (hintContrast != hints) {
            text.setHintTextColor(hintContrast);
        }
        ColorStateList links = text.getLinkTextColors();
        ColorStateList linkContrast = withContrast(links, background);
        if (linkContrast != links) {
            text.setLinkTextColor(linkContrast);
        }
    }

    private static ColorStateList withContrast(ColorStateList colors, int background) {
        if (colors == null) {
            return null;
        }
        if (colors instanceof SurfaceTextColors) {
            SurfaceTextColors current = (SurfaceTextColors) colors;
            return current.background == background
                    ? current : new SurfaceTextColors(current.source, background);
        }
        return new SurfaceTextColors(colors, background);
    }

    public static int textColor(View view, int color, int background) {
        return isEnabled(view.getContext()) ? contrastingColor(color, background) : color;
    }

    private static int contrastingColor(int color, int background) {
        if (Color.alpha(color) == 0) {
            return color;
        }
        double whiteContrast = ColorUtils.calculateContrast(Color.WHITE, background);
        double blackContrast = ColorUtils.calculateContrast(Color.BLACK, background);
        int endpoint = blackContrast > whiteContrast ? Color.BLACK : Color.WHITE;
        int tinted = ColorUtils.blendARGB(ColorUtils.setAlphaComponent(color, 255), endpoint,
                CONTRAST_BLEND);
        int foreground = ColorUtils.setAlphaComponent(tinted, Math.max(Color.alpha(color), 220));
        return ColorUtils.calculateContrast(foreground, background) >= READABLE_CONTRAST
                ? foreground : endpoint;
    }

    private static final class SurfaceTextColors extends ColorStateList {
        private final ColorStateList source;
        private final int background;

        SurfaceTextColors(ColorStateList source, int background) {
            super(new int[][] {new int[0]},
                    new int[] {contrastingColor(source.getDefaultColor(), background)});
            this.source = source;
            this.background = background;
        }

        @Override
        public boolean isStateful() {
            return source.isStateful();
        }

        @Override
        public int getColorForState(int[] state, int fallback) {
            return contrastingColor(source.getColorForState(state, fallback), background);
        }
    }
}
