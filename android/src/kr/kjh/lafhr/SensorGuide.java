package kr.kjh.lafhr;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/** S24 Ultra rear view, drawn as a schematic on a 192 × 212 artboard. Positions are approximate. */
final class SensorGuide extends View {
    private static final int STEEL = 0xffaebbd0;
    private static final float HALO_RADIUS = 15;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RadialGradient halo = new RadialGradient(0, 0, HALO_RADIUS,
            new int[]{0x000052ca, 0xb50052ca, 0x000052ca},
            new float[]{.60f, .75f, 1f}, Shader.TileMode.CLAMP);

    SensorGuide(Context context) {
        super(context);
        paint.setStrokeCap(Paint.Cap.ROUND);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override protected void onDraw(Canvas c) {
        float scale = Math.min(getWidth() / 192f, getHeight() / 212f);
        c.save();
        c.translate((getWidth() - 178 * scale) / 2, getHeight() - 212 * scale);
        c.scale(scale, scale);
        c.rotate(-8, 91, 132);

        // The bottom of the body runs offscreen.
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(STEEL);
        c.drawRoundRect(18, 29, 169, 240, 10, 10, paint);
        paint.setColor(0xff6c7d9c);
        c.drawRoundRect(20, 31, 167, 240, 8, 8, paint);

        lens(c, 47, 59, 16);
        lens(c, 47, 98, 16);
        lens(c, 47, 137, 16);
        lens(c, 85, 118, 11);
        disc(c, 85, 88, 6, 0xfffff0b8); // Flash

        // Mark the black Laser AF sensor only, leaving the flash below it visible.
        c.translate(85, 59);
        c.rotate(8);
        disc(c, 0, 0, 6, 0xff05070c);
        paint.setShader(halo);
        c.drawCircle(0, 0, HALO_RADIUS, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        reticle(c, 0xff073583, 3);
        reticle(c, 0xff58f6ff, 1.7f);
        c.restore();
    }

    private void lens(Canvas c, float x, float y, float radius) {
        disc(c, x, y, radius, STEEL);
        disc(c, x, y, radius - 2, 0xff141d31);
        disc(c, x, y, radius * .5f, 0xff2c3e63);
        disc(c, x - radius * .2f, y - radius * .2f, radius * .12f, 0xff8fa8d2);
    }

    private void disc(Canvas c, float x, float y, float radius, int color) {
        paint.setColor(color);
        c.drawCircle(x, y, radius, paint);
    }

    private void reticle(Canvas c, int color, float width) {
        paint.setColor(color);
        paint.setStrokeWidth(width);
        c.drawCircle(0, 0, 11, paint);
        for (int i = 0; i < 4; i++) {
            c.drawLine(-13.5f, -8.5f, -13.5f, -12, paint);
            c.drawArc(-13.5f, -13.5f, -10.5f, -10.5f, 180, 90, false, paint);
            c.drawLine(-12, -13.5f, -8.5f, -13.5f, paint);
            c.rotate(90);
        }
    }
}
