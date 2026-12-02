package ru.voyahtune.installer;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;
import android.view.animation.LinearInterpolator;

final class InstallerSplashView extends View {
    private static final long DURATION_MILLIS = 2460;
    private static final int BACKGROUND = Color.rgb(11, 19, 26);
    private static final float ARTWORK_SIZE = 1254f;
    private static final float CALIBRATION_ANGLE = 10f;
    private static final float NEAR_LAMP_X = 698f;
    private static final float NEAR_LAMP_Y = 644f;
    private static final PorterDuffXfermode KEEP_ARTWORK = new PorterDuffXfermode(PorterDuff.Mode.DST_IN);
    private static final PorterDuffXfermode SCREEN_LIGHT = new PorterDuffXfermode(PorterDuff.Mode.SCREEN);
    private static final Bitmap BEAM_TEXTURE = createBeamTexture();
    private static final RectF BEAM_BOUNDS = new RectF(0, -0.44f, 1, 0.44f);

    private final Bitmap artwork;
    private final RectF artworkBounds = new RectF(0, 0, ARTWORK_SIZE, ARTWORK_SIZE);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Shader horizontalEdge = edgeFade(ARTWORK_SIZE, 0, 0.045f);
    private final Shader verticalEdge = edgeFade(0, ARTWORK_SIZE, 0.13f);

    private final Path runningLights = runningLightOutline();
    private final Path emblemLight = emblemOutline();
    private final Shader unlitOptic = new RadialGradient(0, 0, 1,
            new int[]{0xFF22303C, 0xF41B2633, 0x9624303D, 0x0024303D},
            new float[]{0f, 0.37f, 0.67f, 1f}, Shader.TileMode.CLAMP);
    private final Shader lampBloom = new RadialGradient(0, 0, 1,
            new int[]{0xFFFFFEF5, 0xCDE0F5FF, 0x548FC9EB, 0x008FC9EB},
            new float[]{0f, 0.22f, 0.50f, 1f}, Shader.TileMode.CLAMP);
    private final Shader lampStreak = new RadialGradient(0, 0, 1,
            new int[]{0xFFF9FEFF, 0x9DE0F3FF, 0x36A6D7F2, 0x00A6D7F2},
            new float[]{0f, 0.15f, 0.46f, 1f}, Shader.TileMode.CLAMP);
    private final Shader reflectedLight = new RadialGradient(0, 0, 1,
            new int[]{0x8EC5EDFD, 0x509BC8E5, 0x168CB8D6, 0x008CB8D6},
            new float[]{0f, 0.34f, 0.71f, 1f}, Shader.TileMode.CLAMP);

    private ValueAnimator animation;
    private float elapsed;

    InstallerSplashView(Context context) {
        super(context);
        artwork = BitmapFactory.decodeResource(getResources(), R.drawable.installer_splash_artwork);
        setClickable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    void start(Runnable finished) {
        animation = ValueAnimator.ofFloat(0f, DURATION_MILLIS);
        animation.setDuration(DURATION_MILLIS);
        animation.setInterpolator(new LinearInterpolator());
        animation.addUpdateListener(animator -> {
            elapsed = (float) animator.getAnimatedValue();
            setAlpha(1f - fadeBetween(elapsed, 2160f, DURATION_MILLIS));
            invalidate();
        });
        animation.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animator) {
                finished.run();
            }
        });
        animation.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animation != null) {
            animation.removeAllListeners();
            animation.removeAllUpdateListeners();
            animation.cancel();
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(BACKGROUND);
        float appearance = fadeBetween(elapsed, 0f, 400f);
        if (appearance == 0f) {
            return;
        }

        float maxSize = getResources().getDisplayMetrics().density * 790f;
        float size = Math.min(maxSize, Math.min(getWidth(), getHeight()));
        canvas.save();
        canvas.translate((getWidth() - size) / 2f, (getHeight() - size) / 2f);
        canvas.scale(size / ARTWORK_SIZE, size / ARTWORK_SIZE);
        int scene = canvas.saveLayerAlpha(artworkBounds, Math.round(appearance * 255f));

        paint.setShader(null);
        paint.setAlpha(255);
        canvas.drawBitmap(artwork, null, artworkBounds, paint);
        float power = fadeBetween(elapsed, 600f, 790f);
        drawDarkenedOptics(canvas, 1f - power);

        paint.setAlpha(255);
        paint.setXfermode(KEEP_ARTWORK);
        paint.setShader(horizontalEdge);
        canvas.drawRect(artworkBounds, paint);
        paint.setShader(verticalEdge);
        canvas.drawRect(artworkBounds, paint);
        paint.setXfermode(null);
        canvas.restoreToCount(scene);

        if (power > 0f) {
            drawHeadlights(canvas, power);
        }
        canvas.restore();
    }

    private void drawHeadlights(Canvas canvas, float power) {
        float pitch = CALIBRATION_ANGLE * (fadeBetween(elapsed, 920f, 1320f)
                - fadeBetween(elapsed, 1460f, 1890f));
        drawBeam(canvas, 162, 638, 460, 7f + pitch, power * 0.78f);
        drawBeam(canvas, NEAR_LAMP_X, NEAR_LAMP_Y, 830, 14f + pitch, power);
        drawFloorReflection(canvas, pitch, power);
        drawLampGlint(canvas, 162, 638, 43, 9f, power * 0.89f);
        drawLampGlint(canvas, 628, 650, 37, -8f, power * 0.76f);
        drawLampGlint(canvas, NEAR_LAMP_X, NEAR_LAMP_Y, 56, -8f, power);
    }

    private void drawDarkenedOptics(Canvas canvas, float darkness) {
        if (darkness == 0f) {
            return;
        }

        paint.setShader(unlitOptic);
        paint.setAlpha(Math.round(darkness * 255f));
        dimOptic(canvas, 163, 635, 49, 44);
        dimOptic(canvas, 628, 650, 50, 37);
        dimOptic(canvas, 699, 643, 52, 40);
        dimOptic(canvas, 351, 651, 35, 44);

        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(Color.rgb(17, 26, 35));
        paint.setAlpha(Math.round(darkness * 98f));
        paint.setStrokeWidth(22f);
        canvas.drawPath(runningLights, paint);
        canvas.drawPath(emblemLight, paint);
        paint.setColor(Color.rgb(40, 54, 68));
        paint.setAlpha(Math.round(darkness * 255f));
        paint.setStrokeWidth(10f);
        canvas.drawPath(runningLights, paint);
        canvas.drawPath(emblemLight, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private void dimOptic(Canvas canvas, float x, float y, float horizontalRadius, float verticalRadius) {
        canvas.save();
        canvas.translate(x, y);
        canvas.scale(horizontalRadius, verticalRadius);
        canvas.drawCircle(0, 0, 1, paint);
        canvas.restore();
    }

    private void drawBeam(Canvas canvas, float x, float y, float reach, float angle, float power) {
        canvas.save();
        canvas.translate(x, y);
        canvas.scale(-reach, reach);
        canvas.rotate(angle);
        paint.setAlpha(Math.round(power * 255f));
        paint.setShader(null);
        paint.setXfermode(SCREEN_LIGHT);
        canvas.drawBitmap(BEAM_TEXTURE, null, BEAM_BOUNDS, paint);
        paint.setXfermode(null);
        canvas.restore();
    }

    private void drawFloorReflection(Canvas canvas, float pitch, float power) {
        // The beam reaches a closer point on the illustrated floor as it tilts down.
        float distance = 1f - 0.23f * pitch / CALIBRATION_ANGLE;
        canvas.save();
        canvas.translate(NEAR_LAMP_X - 490f * distance, 966f + 4f * pitch);
        canvas.rotate(-13f);
        canvas.scale(235f * distance, 49f);
        paint.setAlpha(Math.round(power * 163f));
        paint.setShader(reflectedLight);
        canvas.drawCircle(0, 0, 1, paint);
        canvas.restore();
    }

    private void drawLampGlint(Canvas canvas, float x, float y, float radius, float angle, float power) {
        canvas.save();
        canvas.translate(x, y);
        canvas.rotate(angle);
        canvas.scale(radius, radius * 0.78f);
        paint.setAlpha(Math.round(power * 255f));
        paint.setShader(lampBloom);
        canvas.drawCircle(0, 0, 1, paint);
        canvas.scale(1.8f, 0.13f);
        paint.setShader(lampStreak);
        canvas.drawCircle(0, 0, 1, paint);
        canvas.restore();
    }

    private static Shader edgeFade(float x, float y, float margin) {
        return new LinearGradient(0, 0, x, y,
                new int[]{0x00FFFFFF, Color.WHITE, Color.WHITE, 0x00FFFFFF},
                new float[]{0f, margin, 1f - margin, 1f}, Shader.TileMode.CLAMP);
    }

    private static Path runningLightOutline() {
        var path = new Path();
        path.moveTo(153, 611);
        path.cubicTo(174, 632, 203, 636, 326, 639);
        path.moveTo(387, 639);
        path.quadTo(514, 643, 568, 637);
        path.moveTo(587, 636);
        path.quadTo(673, 628, 750, 617);
        return path;
    }

    private static Path emblemOutline() {
        var path = new Path();
        path.moveTo(337, 638);
        path.lineTo(352, 656);
        path.lineTo(354, 681);
        path.lineTo(359, 657);
        path.lineTo(372, 638);
        return path;
    }

    private static Bitmap createBeamTexture() {
        int width = 256;
        int height = 192;
        int[] pixels = new int[width * height];
        for (int column = 0; column < width; column++) {
            float distance = (float) column / (width - 1);
            float intensity = (0.50f + 0.50f * fadeBetween(distance, 0f, 0.12f))
                    * (1f - fadeBetween(distance, 0.12f, 1f));
            float coreWidth = 0.043f + distance * 0.36f;
            float scatterWidth = 0.095f + distance * 0.81f;
            for (int row = 0; row < height; row++) {
                float offset = Math.abs(2f * row / (height - 1) - 1f);
                float core = softProfile(offset / coreWidth);
                float scatter = softProfile(offset / scatterWidth);
                float opacity = intensity * (0.42f * core + 0.34f * scatter);
                pixels[row * width + column] = Color.argb(Math.round(255f * opacity),
                        113 + Math.round(124f * core),
                        162 + Math.round(83f * core),
                        201 + Math.round(54f * core));
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    private static float softProfile(float radius) {
        float falloff = Math.max(0f, 1f - radius * radius);
        return falloff * falloff;
    }

    private static float fadeBetween(float time, float start, float end) {
        float fraction = Math.max(0f, Math.min(1f, (time - start) / (end - start)));
        return fraction * fraction * (3f - 2f * fraction);
    }
}
