package io.github.zakuro.android;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * Renders Android launcher icons (adaptive foreground/background + legacy mipmap) for a standalone
 * game APK from the 3DS game's own 48×48 SMDH icon ({@link CartArt#icon}), or a clean dark-navy
 * monogram fallback when the ROM carries no icon.
 */
final class StandaloneIcon {
    static final int ADAPTIVE_PX = 432; // xxxhdpi 108dp
    static final int LEGACY_PX = 192;   // xxxhdpi 48dp

    static final class Rendered {
        final byte[] foregroundPng;
        final byte[] backgroundPng;
        final byte[] legacyPng;

        Rendered(byte[] foregroundPng, byte[] backgroundPng, byte[] legacyPng) {
            this.foregroundPng = foregroundPng;
            this.backgroundPng = backgroundPng;
            this.legacyPng = legacyPng;
        }
    }

    private StandaloneIcon() { }

    /** Builds adaptive foreground/background (432×432) and legacy (192×192) PNGs for {@code gameIcon} (may be null). */
    static Rendered render(Bitmap gameIcon, String gameName) throws IOException {
        if (gameIcon != null && gameIcon.getWidth() > 0 && gameIcon.getHeight() > 0) {
            int edgeColor = sampleEdgeColor(gameIcon);
            return new Rendered(
                    toPng(renderAdaptiveForeground(gameIcon)),
                    toPng(renderAdaptiveBackground(edgeColor)),
                    toPng(renderLegacy(gameIcon)));
        }
        return new Rendered(
                toPng(renderFallbackForeground(gameName)),
                toPng(renderAdaptiveBackground(0xFF1A2744)),
                toPng(renderFallbackLegacy(gameName)));
    }

    private static Bitmap renderAdaptiveForeground(Bitmap icon) {
        Bitmap out = Bitmap.createBitmap(ADAPTIVE_PX, ADAPTIVE_PX, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        // 6× integer upscale of 48×48 = 288×288, centred cleanly inside Android's 72dp (288px) safe zone.
        int side = 288;
        float left = (ADAPTIVE_PX - side) / 2f;
        float top = (ADAPTIVE_PX - side) / 2f;
        RectF dst = new RectF(left, top, left + side, top + side);
        Path clip = new Path();
        clip.addRoundRect(dst, 36f, 36f, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);
        Paint pixel = new Paint();
        pixel.setFilterBitmap(false);
        canvas.drawBitmap(icon, new Rect(0, 0, icon.getWidth(), icon.getHeight()), dst, pixel);
        canvas.restore();
        return out;
    }

    private static Bitmap renderAdaptiveBackground(int baseColor) {
        Bitmap out = Bitmap.createBitmap(ADAPTIVE_PX, ADAPTIVE_PX, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        int top = shade(baseColor, 0.85f);
        int bottom = shade(baseColor, 0.42f);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, ADAPTIVE_PX, ADAPTIVE_PX, top, bottom, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, ADAPTIVE_PX, ADAPTIVE_PX, p);
        return out;
    }

    private static Bitmap renderLegacy(Bitmap icon) {
        Bitmap out = Bitmap.createBitmap(LEGACY_PX, LEGACY_PX, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        RectF dst = new RectF(0, 0, LEGACY_PX, LEGACY_PX);
        Path clip = new Path();
        clip.addRoundRect(dst, 24f, 24f, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);
        Paint pixel = new Paint();
        pixel.setFilterBitmap(false);
        canvas.drawBitmap(icon, new Rect(0, 0, icon.getWidth(), icon.getHeight()), dst, pixel);
        canvas.restore();
        return out;
    }

    private static Bitmap renderFallbackForeground(String gameName) {
        Bitmap out = Bitmap.createBitmap(ADAPTIVE_PX, ADAPTIVE_PX, Bitmap.Config.ARGB_8888);
        drawMonogram(new Canvas(out), ADAPTIVE_PX, monogram(gameName));
        return out;
    }

    private static Bitmap renderFallbackLegacy(String gameName) {
        Bitmap out = Bitmap.createBitmap(LEGACY_PX, LEGACY_PX, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setShader(new LinearGradient(0, 0, LEGACY_PX, LEGACY_PX, 0xFF1F3560, 0xFF0E1628, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(new RectF(0, 0, LEGACY_PX, LEGACY_PX), 28f, 28f, bg);
        drawMonogram(canvas, LEGACY_PX, monogram(gameName));
        return out;
    }

    private static void drawMonogram(Canvas canvas, int size, String text) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFFFFFFFF);
        paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(size * 0.34f);
        float cy = size / 2f - (paint.ascent() + paint.descent()) / 2f;
        canvas.drawText(text, size / 2f, cy, paint);
    }

    private static String monogram(String name) {
        if (name == null || name.trim().isEmpty()) return "3DS";
        StringBuilder sb = new StringBuilder();
        for (String word : name.trim().split("\\s+")) {
            for (int i = 0; i < word.length(); i++) {
                char c = word.charAt(i);
                if (Character.isLetterOrDigit(c)) {
                    sb.append(Character.toUpperCase(c));
                    break;
                }
            }
            if (sb.length() >= 2) break;
        }
        return sb.length() > 0 ? sb.toString() : "3DS";
    }

    /** Averages the perimeter pixels of the 3DS icon so the adaptive background harmonizes with it. */
    private static int sampleEdgeColor(Bitmap icon) {
        int w = icon.getWidth(), h = icon.getHeight();
        long r = 0, g = 0, b = 0, count = 0;
        for (int x = 0; x < w; x++) {
            for (int y : new int[]{0, h - 1}) {
                int p = icon.getPixel(x, y);
                if (Color.alpha(p) < 128) continue;
                r += Color.red(p); g += Color.green(p); b += Color.blue(p); count++;
            }
        }
        for (int y = 1; y < h - 1; y++) {
            for (int x : new int[]{0, w - 1}) {
                int p = icon.getPixel(x, y);
                if (Color.alpha(p) < 128) continue;
                r += Color.red(p); g += Color.green(p); b += Color.blue(p); count++;
            }
        }
        if (count == 0) return 0xFF1A2744;
        return Color.rgb((int) (r / count), (int) (g / count), (int) (b / count));
    }

    private static int shade(int color, float factor) {
        int r = Math.min(255, Math.max(0, Math.round(Color.red(color) * factor)));
        int g = Math.min(255, Math.max(0, Math.round(Color.green(color) * factor)));
        int b = Math.min(255, Math.max(0, Math.round(Color.blue(color) * factor)));
        return Color.rgb(r, g, b);
    }

    private static byte[] toPng(Bitmap bitmap) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                throw new IOException("Failed to encode launcher icon PNG");
            return out.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }
}
