package ru.big.town.restoremode.appearance;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;

import androidx.core.graphics.ColorUtils;

final class WidgetSurfaceDrawable extends Drawable implements ContrastSurface {
    private final View tile;
    private final View wallpaperView;
    private final AppearanceSettings settings;
    private final WallpaperDrawable blurredWallpaper;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path clip = new Path();
    private final RectF rectangle = new RectF();
    private final int[] tilePosition = new int[2];
    private final int[] wallpaperPosition = new int[2];
    private final float radius;
    private final float stroke;
    private int alpha = 255;

    WidgetSurfaceDrawable(
            View tile,
            View wallpaperView,
            AppearanceSettings settings,
            WallpaperDrawable blurredWallpaper) {
        this.tile = tile;
        this.wallpaperView = wallpaperView;
        this.settings = settings;
        this.blurredWallpaper = blurredWallpaper;
        float density = tile.getResources().getDisplayMetrics().density;
        radius = settings.cornerRadiusDp * density;
        stroke = settings.borderDp * density;
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        rectangle.set(bounds);
        rectangle.inset(stroke / 2, stroke / 2);
        clip.reset();
        clip.addRoundRect(new RectF(bounds), radius, radius, Path.Direction.CW);
    }

    @Override
    public void draw(Canvas canvas) {
        if (showsBlurredWallpaper()) {
            tile.getLocationOnScreen(tilePosition);
            wallpaperView.getLocationOnScreen(wallpaperPosition);
            canvas.save();
            canvas.clipPath(clip);
            if (tile.getScaleX() > 0 && tile.getScaleY() > 0) {
                canvas.scale(1f / tile.getScaleX(), 1f / tile.getScaleY());
            }
            canvas.translate(
                    wallpaperPosition[0] - tilePosition[0], wallpaperPosition[1] - tilePosition[1]);
            blurredWallpaper.drawInto(canvas, wallpaperView.getWidth(), wallpaperView.getHeight());
            canvas.restore();
        }
        int surfaceAlpha = surfaceAlpha();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(settings.backgroundColor);
        paint.setAlpha(surfaceAlpha);
        canvas.drawRoundRect(rectangle, radius, radius, paint);
        if (stroke > 0) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setColor(0xff373f4a);
            paint.setAlpha(surfaceAlpha);
            canvas.drawRoundRect(rectangle, radius, radius, paint);
            paint.setStyle(Paint.Style.FILL);
        }
    }

    @Override
    public int colorOver(int background) {
        int surfaceAlpha = surfaceAlpha();
        Drawable wallpaper = showsBlurredWallpaper() ? blurredWallpaper : wallpaperView.getBackground();
        if (surfaceAlpha < 255 && wallpaper instanceof WallpaperDrawable) {
            tile.getLocationOnScreen(tilePosition);
            wallpaperView.getLocationOnScreen(wallpaperPosition);
            float centerX = tilePosition[0] - wallpaperPosition[0] + tile.getWidth() / 2f;
            float centerY = tilePosition[1] - wallpaperPosition[1] + tile.getHeight() / 2f;
            background = ((WallpaperDrawable) wallpaper).colorOver(
                    background, centerX, centerY, wallpaperView.getWidth(), wallpaperView.getHeight());
        }
        int fill = ColorUtils.setAlphaComponent(settings.backgroundColor, surfaceAlpha);
        return ColorUtils.compositeColors(fill, background);
    }

    private boolean showsBlurredWallpaper() {
        return settings.transparencyEnabled
                && settings.blurEnabled
                && settings.blurAmount > 0
                && blurredWallpaper != null;
    }

    private int surfaceAlpha() {
        return settings.surfaceAlpha() * alpha / 255;
    }

    @Override
    public void getOutline(Outline outline) {
        outline.setRoundRect(getBounds(), radius);
    }

    @Override
    public void setAlpha(int value) {
        alpha = value;
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter filter) {
        paint.setColorFilter(filter);
        invalidateSelf();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
