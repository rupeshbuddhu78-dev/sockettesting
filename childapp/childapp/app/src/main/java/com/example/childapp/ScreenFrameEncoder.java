package com.example.childapp;

import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.hardware.HardwareBuffer;

import java.io.ByteArrayOutputStream;

/** Converts one AccessibilityService screenshot into a bounded JPEG frame (~15-18 KB). */
public final class ScreenFrameEncoder {
    // Target: max ~18 KB, preferred ~15 KB, long-edge 720 for balance of clarity + bandwidth.
    private static final int MAX_LONG_EDGE = 720;
    private static final int JPEG_QUALITY_START = 55;
    private static final int MIN_JPEG_QUALITY = 28;
    private static final int TARGET_FRAME_BYTES = 18 * 1024;   // hard ceiling 18 KB
    private static final int PREFERRED_FRAME_BYTES = 15 * 1024; // sweet spot ~15 KB

    private static final ThreadLocal<ByteArrayOutputStream> REUSABLE_BUFFER =
            ThreadLocal.withInitial(() -> new ByteArrayOutputStream(24 * 1024));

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
            return downscaleIfNeeded(argb, MAX_LONG_EDGE);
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
            if (longEdge > MAX_LONG_EDGE) {
                owned = downscaleIfNeeded(argbBitmap, MAX_LONG_EDGE);
                toCompress = owned;
            }
            // ── STABILITY FIX: Use ThreadLocal buffer instead of allocating new one per frame ──
            ByteArrayOutputStream output = REUSABLE_BUFFER.get();

            // Adaptive quality: start high → step down until size <= 18 KB
            // This keeps the highest possible quality under the size limit.
            int quality = JPEG_QUALITY_START;
            byte[] resultBytes = null;
            while (quality >= MIN_JPEG_QUALITY) {
                output.reset();
                if (!toCompress.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                    throw new IllegalStateException("JPEG compress failed");
                }
                int size = output.size();
                if (size <= TARGET_FRAME_BYTES) {
                    resultBytes = output.toByteArray();
                    // Good enough: under preferred or already near min quality
                    if (size <= PREFERRED_FRAME_BYTES || quality <= MIN_JPEG_QUALITY + 4) {
                        break;
                    }
                    // Slightly over preferred → step down gently to find sweet spot
                    quality -= 3;
                    continue;
                }
                // Over 18 KB ceiling → step down more aggressively
                quality -= 5;
            }
            if (resultBytes == null) {
                // Absolute last resort at min quality
                output.reset();
                if (!toCompress.compress(Bitmap.CompressFormat.JPEG, MIN_JPEG_QUALITY, output)) {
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
