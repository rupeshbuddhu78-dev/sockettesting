package com.example.childapp;

import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;

import java.io.ByteArrayOutputStream;

/** Converts one AccessibilityService screenshot into a bounded JPEG frame.
 *  Two-step adaptive quality: starts at STANDARD (720p-ish, small frames) and
 *  ramps up to HD (1080 long edge, higher JPEG quality) once the stream is
 *  stable — see {@link #setQualityLevel(int)}. */
public final class ScreenFrameEncoder {
    // ── Quality levels ──
    public static final int LEVEL_STANDARD = 0; // start low (fast, light)
    public static final int LEVEL_HD = 1;       // step up once stream is stable

    // STANDARD step: ~20-24 KB frames, long-edge 720.
    private static final int STANDARD_LONG_EDGE = 720;
    private static final int STANDARD_JPEG_START = 60;
    private static final int STANDARD_JPEG_MIN = 34;
    private static final int STANDARD_TARGET_BYTES = 24 * 1024;
    private static final int STANDARD_PREFERRED_BYTES = 20 * 1024;

    // HD step: long-edge 1080, richer JPEG (~90-120 KB frames).
    private static final int HD_LONG_EDGE = 1080;
    private static final int HD_JPEG_START = 70;
    private static final int HD_JPEG_MIN = 40;
    private static final int HD_TARGET_BYTES = 120 * 1024;
    private static final int HD_PREFERRED_BYTES = 90 * 1024;

    // Current active level (volatile: tuned from the stream manager thread)
    private static volatile int qualityLevel = LEVEL_STANDARD;

    private static int maxLongEdge() {
        return qualityLevel == LEVEL_HD ? HD_LONG_EDGE : STANDARD_LONG_EDGE;
    }
    private static int jpegQualityStart() {
        return qualityLevel == LEVEL_HD ? HD_JPEG_START : STANDARD_JPEG_START;
    }
    private static int jpegQualityMin() {
        return qualityLevel == LEVEL_HD ? HD_JPEG_MIN : STANDARD_JPEG_MIN;
    }
    private static int targetFrameBytes() {
        return qualityLevel == LEVEL_HD ? HD_TARGET_BYTES : STANDARD_TARGET_BYTES;
    }
    private static int preferredFrameBytes() {
        return qualityLevel == LEVEL_HD ? HD_PREFERRED_BYTES : STANDARD_PREFERRED_BYTES;
    }

    /**
     * Switch the encoder between quality steps. Level 0 = standard start,
     * level 1 = HD ramp-up. Safe to call from any thread between frames.
     */
    public static void setQualityLevel(int level) {
        if (level == LEVEL_HD || level == LEVEL_STANDARD) {
            qualityLevel = level;
        }
    }
    public static int getQualityLevel() { return qualityLevel; }

    private static final ThreadLocal<ByteArrayOutputStream> REUSABLE_BUFFER =
            ThreadLocal.withInitial(() -> new ByteArrayOutputStream(128 * 1024));

    private ScreenFrameEncoder() {}

    /** Fast path: copy HardwareBuffer to ARGB (caller closes buffer after). */
    public static Bitmap copyArgb(HardwareBuffer hardwareBuffer, ColorSpace colorSpace) {
        if (hardwareBuffer == null) throw new IllegalArgumentException("HardwareBuffer is null");
        Bitmap hardwareBitmap = null;
        try {
            hardwareBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace);
            if (hardwareBitmap == null) throw new IllegalStateException("wrapHardwareBuffer null");
            Bitmap argb = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false);
            if (argb == null) throw new IllegalStateException("ARGB copy failed");
            return downscaleIfNeeded(argb, maxLongEdge());
        } finally {
            if (hardwareBitmap != null && !hardwareBitmap.isRecycled()) {
                try { hardwareBitmap.recycle(); } catch (Exception ignored) {}
            }
        }
    }

    public static EncodedFrame encodeArgb(Bitmap argbBitmap) {
        if (argbBitmap == null || argbBitmap.isRecycled()) {
            throw new IllegalArgumentException("ARGB bitmap null/recycled");
        }
        Bitmap owned = null;
        try {
            Bitmap toCompress = argbBitmap;
            int longEdge = Math.max(argbBitmap.getWidth(), argbBitmap.getHeight());
            if (longEdge > maxLongEdge()) {
                owned = downscaleIfNeeded(argbBitmap, maxLongEdge());
                toCompress = owned;
            }
            // ── STABILITY FIX: Use ThreadLocal buffer instead of allocating new one per frame ──
            ByteArrayOutputStream output = REUSABLE_BUFFER.get();

            final int targetBytes = targetFrameBytes();
            final int preferredBytes = preferredFrameBytes();

            // Adaptive quality: start high → step down until size <= target
            // This keeps the highest possible quality under the size limit.
            int quality = jpegQualityStart();
            byte[] resultBytes = null;
            while (quality >= jpegQualityMin()) {
                output.reset();
                if (!toCompress.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                    throw new IllegalStateException("JPEG compress failed");
                }
                int size = output.size();
                if (size <= targetBytes) {
                    resultBytes = output.toByteArray();
                    // Good enough: under preferred or already near min quality
                    if (size <= preferredBytes || quality <= jpegQualityMin() + 4) {
                        break;
                    }
                    // Slightly over preferred → step down gently to find sweet spot
                    quality -= 3;
                    continue;
                }
                // Over ceiling → step down more aggressively
                quality -= 5;
            }
            if (resultBytes == null) {
                // Absolute last resort at min quality
                output.reset();
                if (!toCompress.compress(Bitmap.CompressFormat.JPEG, jpegQualityMin(), output)) {
                    throw new IllegalStateException("JPEG re-compress failed");
                }
                resultBytes = output.toByteArray();
            }
            return new EncodedFrame(toCompress.getWidth(), toCompress.getHeight(), resultBytes);
        } finally {
            // ── STABILITY FIX: Do NOT close ThreadLocal buffer (it's reused) ──
            if (owned != null && owned != argbBitmap && !owned.isRecycled()) {
                owned.recycle();
            }
            if (argbBitmap != null && !argbBitmap.isRecycled()) {
                argbBitmap.recycle();
            }
        }
    }

    public static EncodedFrame encode(HardwareBuffer hardwareBuffer, ColorSpace colorSpace) {
        if (hardwareBuffer == null) throw new IllegalArgumentException("HardwareBuffer is null");
        Bitmap argb = null;
        try {
            argb = copyArgb(hardwareBuffer, colorSpace);
            return encodeArgb(argb);
        } finally {
            try { hardwareBuffer.close(); } catch (Exception ignored) {}
        }
    }

    private static Bitmap downscaleIfNeeded(Bitmap source, int maxLongEdge) {
        int width = source.getWidth();
        int height = source.getHeight();
        int longEdge = Math.max(width, height);
        if (longEdge <= maxLongEdge) return source;
        float scale = (float) maxLongEdge / (float) longEdge;
        int targetWidth = Math.max(1, Math.round(width * scale));
        int targetHeight = Math.max(1, Math.round(height * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true);
        if (scaled != source && !source.isRecycled()) {
            try { source.recycle(); } catch (Exception ignored) {}
        }
        return scaled;
    }

    public static final class EncodedFrame {
        public final int width;
        public final int height;
        public final byte[] jpeg;

        EncodedFrame(int width, int height, byte[] jpeg) {
            this.width = width;
            this.height = height;
            this.jpeg = jpeg;
        }
    }
}
