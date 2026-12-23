package com.alpha269.hyperisland.island;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * GPU shader driver and lifecycle manager for expanded media music glow effect.
 */
public final class HyperOsMusicGlow {
    private static final String TAG = "HyperOsMusicGlow";
    private static final String TRANSPARENT_SHADER = "half4 main(float2 p){return half4(0);}";

    public static final int EVENT_NONE = 0;
    public static final int EVENT_START_ANIM = 1;
    public static final int EVENT_START_TRANS = 2;
    public static final int EVENT_STOP_ANIM = 3;
    public static final int EVENT_STOP_TRANS = 4;
    public static final int EVENT_RESET = 5;
    public static final int EVENT_START_STILL = 6;

    private final Context context;
    private final String explicitApkPath;
    private long nativeHandle;
    private boolean initialized;
    private boolean available;
    private boolean errorLogged;

    private static final int TEX_W = 60;
    private static final int TEX_H = 37;
    private static final float[] UV_X = new float[TEX_W];
    private static final float[] UV_Y = new float[TEX_H];
    static {
        for (int x = 0; x < TEX_W; x++) {
            float vU = (x + 0.5f) / TEX_W;
            UV_X[x] = (-0.75f + 1.5f * vU) * 0.8f;
        }
        for (int y = 0; y < TEX_H; y++) {
            float vV = 1.0f - (y + 0.5f) / TEX_H;
            UV_Y[y] = (0.465625f * (1.0f - 2.0f * vV)) * 2.9644097222f * 0.8f;
        }
    }

    private RuntimeShader bgShader;
    private RuntimeShader fgShader;
    private Shader emptyShader;
    private Bitmap[] texBitmaps;
    private BitmapShader[] texShaders;
    private final int[] texPixels = new int[TEX_W * TEX_H];
    private int texIndex;
    private Paint bgPaint;
    private Paint fgPaint;

    private final float[] packet = new float[63];
    private final float[] lights = new float[22];
    private final float[] colors = new float[33];
    private final RectF viewport = new RectF();

    private String currentOwnerKey;
    private int pendingEvent = EVENT_NONE;
    private boolean running;
    private long lastSampleTimeMs = -1;

    public HyperOsMusicGlow(Context context) {
        this(context, null);
    }

    public HyperOsMusicGlow(Context context, String explicitApkPath) {
        this.context = context;
        this.explicitApkPath = explicitApkPath;
    }

    public boolean isAvailable() {
        return ensureInitialized();
    }

    private boolean ensureInitialized() {
        if (initialized) return available;
        initialized = true;
        try {
            if (!HyperOsNative.isLoaded()) {
                HyperOsNative.load(context);
            }
            nativeHandle = HyperOsNative.nativeCreateGlow();
            if (nativeHandle == 0) {
                throw new IllegalStateException("Failed to create native glow engine handle");
            }

            String[] sources = loadAssets(new String[]{
                "light_background.agsl", "light_foreground.agsl"
            });
            String bgSource = sources[0];
            String fgSource = patchForegroundEarlyExit(sources[1]);

            bgShader = new RuntimeShader(bgSource);
            fgShader = new RuntimeShader(fgSource);
            emptyShader = new RuntimeShader(TRANSPARENT_SHADER);

            texBitmaps = new Bitmap[3];
            texShaders = new BitmapShader[3];
            for (int i = 0; i < 3; i++) {
                texBitmaps[i] = Bitmap.createBitmap(TEX_W, TEX_H, Bitmap.Config.ARGB_8888);
                texShaders[i] = new BitmapShader(texBitmaps[i], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                texShaders[i].setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            }

            bgShader.setInputShader("uTex", emptyShader);
            bgShader.setInputBuffer("uTex1", texShaders[0]);
            fgShader.setInputShader("uTex", emptyShader);
            fgShader.setInputBuffer("uTex1", texShaders[0]);

            fgShader.setFloatUniform("uInputResolution", (float) TEX_W, (float) TEX_H);
            fgShader.setFloatUniform("uEdgeHighlightDim", 0.0f);

            bgShader.setFloatUniform("uInputResolution", (float) TEX_W, (float) TEX_H);
            bgShader.setFloatUniform("uEdgeHighlightDim", 0.0f);
            bgShader.setFloatUniform("uLightness", 0.8f);
            bgShader.setFloatUniform("uOrigin", 0.0f, 1.35f);
            bgShader.setFloatUniform("uMin", 0.02f);
            bgShader.setFloatUniform("uMax", 0.1f);

            bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            bgPaint.setShader(bgShader);

            fgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            fgPaint.setShader(fgShader);

            available = true;
        } catch (Throwable t) {
            available = false;
            if (!errorLogged) {
                errorLogged = true;
                Log.w(TAG, "Glow effect unavailable; disabling safely", t);
            }
            if (nativeHandle != 0) {
                try { HyperOsNative.nativeDestroyGlow(nativeHandle); } catch (Throwable ignored) {}
                nativeHandle = 0;
            }
        }
        return available;
    }

    private String[] loadAssets(String[] names) throws Exception {
        String[] results = new String[names.length];
        if (explicitApkPath != null) {
            File apkFile = new File(explicitApkPath);
            if (!apkFile.isFile()) {
                throw new java.io.FileNotFoundException("Explicit APK file does not exist: " + explicitApkPath);
            }
            try (ZipFile zip = new ZipFile(apkFile)) {
                for (int i = 0; i < names.length; i++) {
                    String assetPath = "assets/hyperbar/glow/" + names[i];
                    ZipEntry entry = zip.getEntry(assetPath);
                    if (entry == null) {
                        throw new java.io.FileNotFoundException("Missing asset entry " + assetPath + " in explicit APK " + explicitApkPath);
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        results[i] = readFully(in);
                    }
                }
            }
            return results;
        }

        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo("com.alpha269.hyperisland", 0);
            if (info != null && info.sourceDir != null) {
                File apkFile = new File(info.sourceDir);
                if (apkFile.isFile()) {
                    try (ZipFile zip = new ZipFile(apkFile)) {
                        boolean complete = true;
                        for (int i = 0; i < names.length; i++) {
                            ZipEntry entry = zip.getEntry("assets/hyperbar/glow/" + names[i]);
                            if (entry == null) { complete = false; break; }
                            try (InputStream in = zip.getInputStream(entry)) {
                                results[i] = readFully(in);
                            }
                        }
                        if (complete) return results;
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            Context moduleContext = context.createPackageContext("com.alpha269.hyperisland", 0);
            for (int i = 0; i < names.length; i++) {
                try (InputStream in = moduleContext.getAssets().open("hyperbar/glow/" + names[i])) {
                    results[i] = readFully(in);
                }
            }
            return results;
        } catch (Throwable ignored) {}

        throw new java.io.FileNotFoundException("Unable to load glow assets from com.alpha269.hyperisland");
    }

    private static String readFully(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        return bos.toString("UTF-8");
    }

    public void onMediaEnter(String ownerKey) {
        if (!ensureInitialized()) return;
        if (ownerKey == null) {
            clear();
            return;
        }
        if (ownerKey.equals(currentOwnerKey)) {
            // Retain glow through interrupted transition with same owner
            if (!running || pendingEvent == EVENT_STOP_TRANS || pendingEvent == EVENT_STOP_ANIM) {
                pendingEvent = EVENT_START_TRANS;
            }
        } else {
            currentOwnerKey = ownerKey;
            pendingEvent = EVENT_START_ANIM;
        }
    }

    public void onClosing() {
        if (!available) return;
        if (running || pendingEvent == EVENT_START_ANIM || pendingEvent == EVENT_START_TRANS) {
            pendingEvent = EVENT_STOP_TRANS;
        }
    }

    public void clear() {
        running = false;
        currentOwnerKey = null;
        pendingEvent = EVENT_NONE;
        lastSampleTimeMs = -1;
        java.util.Arrays.fill(packet, 0.0f);
        java.util.Arrays.fill(lights, 0.0f);
        java.util.Arrays.fill(colors, 0.0f);
        if (available && nativeHandle != 0) {
            HyperOsNative.nativeGlowFrame(nativeHandle, 0, EVENT_RESET, 1.0f, packet);
        }
    }

    private static String patchForegroundEarlyExit(String source) {
        if (source == null) return null;
        String anchor = "half4 color = uTex1.eval(st * uInputResolution);";
        int idx = source.indexOf(anchor);
        if (idx < 0) return source;
        // staticPower is always 1.0 and flickerPower <= 1.0, so power <= 1.0 everywhere.
        // Reject dead interior pixels before sampling uTex1 or computing luminance/pow/atan.
        String guard = "half _preR = mix(20.0, 40.0, uEdgeHighlightProgress);\n"
            + "    if (drawInnerGlowRoundedRect(uv, _preR, 1.0) <= 0.00001) { return half4(0.,0.,0.,0.); }\n    ";
        return source.substring(0, idx) + guard + source.substring(idx);
    }

    public void release() {
        if (nativeHandle != 0) {
            HyperOsNative.nativeDestroyGlow(nativeHandle);
            nativeHandle = 0;
        }
        if (texBitmaps != null) {
            for (int i = 0; i < texBitmaps.length; i++) {
                if (texBitmaps[i] != null && !texBitmaps[i].isRecycled()) {
                    texBitmaps[i].recycle();
                }
                texBitmaps[i] = null;
            }
            texBitmaps = null;
        }
        texShaders = null;
        available = false;
        running = false;
        currentOwnerKey = null;
        pendingEvent = EVENT_NONE;
        lastSampleTimeMs = -1;
        java.util.Arrays.fill(packet, 0.0f);
        java.util.Arrays.fill(lights, 0.0f);
        java.util.Arrays.fill(colors, 0.0f);
    }

    public boolean isRunning() {
        return running;
    }

    public boolean hasActiveMedia() {
        return currentOwnerKey != null;
    }

    public boolean sampleFrame(long nowMs, float animationScale) {
        if (!ensureInitialized()) return false;
        if (nowMs == lastSampleTimeMs && pendingEvent == EVENT_NONE) {
            return running;
        }
        lastSampleTimeMs = nowMs;
        int event = pendingEvent;
        pendingEvent = EVENT_NONE;

        running = HyperOsNative.nativeGlowFrame(nativeHandle, nowMs, event, animationScale, packet);

        System.arraycopy(packet, 8, lights, 0, 22);
        System.arraycopy(packet, 30, colors, 0, 33);

        // Evaluate the exact 11-light light_texture.agsl once at 60x37 on CPU (~0.05ms)
        // instead of per-pixel across the full expanded card twice per frame on GPU.
        if (packet[5] > 0.001f || packet[6] > 0.001f) {
            updateLightTexture(packet[1], packet[2]);
        }

        return running;
    }

    private void updateLightTexture(float power, float lightness) {
        if (texBitmaps == null || texShaders == null) return;
        float mixValue = 0.75f + 0.025f * lightness;
        float brightness = 1.0f + power * 0.2f;
        int idx = 0;
        for (int y = 0; y < TEX_H; y++) {
            float uvY = UV_Y[y];
            for (int x = 0; x < TEX_W; x++) {
                float uvX = UV_X[x];
                float cr = 0.0f;
                float cg = 0.5884f;
                float cb = 1.0f;
                for (int i = 0; i < 11; i++) {
                    int li = i * 2;
                    float dx = lights[li] - uvX;
                    float dy = lights[li + 1] - uvY;
                    float factor = 1.0f - (float) Math.sqrt(dx * dx + dy * dy);
                    if (factor > 0.0f) {
                        if (factor > 1.0f) factor = 1.0f;
                        float s = factor * factor * (3.0f - 2.0f * factor);
                        float inv = 1.0f - s;
                        int ci = i * 3;
                        cr = cr * inv + colors[ci] * s;
                        cg = cg * inv + colors[ci + 1] * s;
                        cb = cb * inv + colors[ci + 2] * s;
                    }
                }
                if (cr > 1.0f) cr = 1.0f;
                if (cg > 1.0f) cg = 1.0f;
                if (cb > 1.0f) cb = 1.0f;
                float lum = cr * 0.2126f + cg * 0.7153f + cb * 0.0722f;
                float mr = (lum + (cr - lum) * brightness) * mixValue;
                float mg = (lum + (cg - lum) * brightness) * mixValue;
                float mb = (lum + (cb - lum) * brightness) * mixValue;
                int r = mr <= 0f ? 0 : mr >= 1f ? 255 : (int) (mr * 255.0f + 0.5f);
                int g = mg <= 0f ? 0 : mg >= 1f ? 255 : (int) (mg * 255.0f + 0.5f);
                int b = mb <= 0f ? 0 : mb >= 1f ? 255 : (int) (mb * 255.0f + 0.5f);
                texPixels[idx++] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }
        int slot = texIndex;
        texIndex = (slot + 1) % 3;
        Bitmap bmp = texBitmaps[slot];
        if (bmp == null || bmp.isRecycled()) return;
        bmp.setPixels(texPixels, 0, TEX_W, 0, 0, TEX_W, TEX_H);
        // Recreate the lightweight shader wrapper so HWUI/Skia binds the updated Bitmap generationId.
        BitmapShader shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        shader.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        texShaders[slot] = shader;
        bgShader.setInputBuffer("uTex1", shader);
        fgShader.setInputBuffer("uTex1", shader);
    }

    public void drawBackground(Canvas canvas, RectF outline, float radius, float visibleAlpha, float density) {
        if (!available || visibleAlpha <= 0.001f || packet[6] <= 0.001f) return;
        float glareWidth = 20.0f * density;
        viewport.set(outline.left - glareWidth, outline.top - glareWidth,
                     outline.right + glareWidth, outline.bottom + glareWidth);
        if (viewport.isEmpty()) return;

        bgShader.setFloatUniform("uResolution", viewport.width(), viewport.height());
        bgShader.setFloatUniform("uSize", outline.width(), outline.height());
        bgShader.setFloatUniform("uGlareWidth", glareWidth);
        bgShader.setFloatUniform("uSdfRadius", radius);
        bgShader.setFloatUniform("uEdgeHighlightProgress", packet[4]);
        bgShader.setFloatUniform("uTime", packet[0]);
        bgShader.setFloatUniform("uAlpha", packet[6] * visibleAlpha);

        int save = canvas.save();
        canvas.translate(viewport.left, viewport.top);
        canvas.drawRect(0, 0, viewport.width(), viewport.height(), bgPaint);
        canvas.restoreToCount(save);
    }

    public void drawForeground(Canvas canvas, RectF outline, float radius, float visibleAlpha, float density) {
        if (!available || visibleAlpha <= 0.001f || packet[5] <= 0.001f) return;
        float glareWidth = 20.0f * density;
        viewport.set(outline.left - glareWidth, outline.top - glareWidth,
                     outline.right + glareWidth, outline.bottom + glareWidth);
        if (viewport.isEmpty()) return;

        fgShader.setFloatUniform("uResolution", viewport.width(), viewport.height());
        fgShader.setFloatUniform("uSize", outline.width(), outline.height());
        fgShader.setFloatUniform("uSdfRadius", radius);
        fgShader.setFloatUniform("uEdgeHighlightProgress", packet[3]);
        fgShader.setFloatUniform("uTime", packet[0]);
        fgShader.setFloatUniform("uAlpha", packet[5] * visibleAlpha);

        int save = canvas.save();
        canvas.translate(viewport.left, viewport.top);
        canvas.drawRect(0, 0, viewport.width(), viewport.height(), fgPaint);
        canvas.restoreToCount(save);
    }
}
