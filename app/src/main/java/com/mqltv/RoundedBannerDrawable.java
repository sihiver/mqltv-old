package com.mqltv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.SparseArray;

import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Hardware-accelerated center-crop rounded banner {@link Drawable} compatible with Android 4.2+
 * (API 17+), where {@code ViewOutlineProvider} / {@code setClipToOutline(true)} does not exist and
 * {@code Canvas.clipPath()} is unsupported on hardware-accelerated GLES20 canvases.
 */
public final class RoundedBannerDrawable extends Drawable {

    private static final SparseArray<Bitmap> RES_BITMAP_CACHE = new SparseArray<>();

    private final Bitmap bitmap;
    private final Paint bitmapPaint;
    @Nullable private final Paint strokePaint;
    private final BitmapShader shader;
    private final Matrix shaderMatrix = new Matrix();
    private final RectF drawBounds = new RectF();
    private final RectF strokeBounds = new RectF();
    private final float cornerRadiusPx;
    private final float strokeWidthPx;

    public RoundedBannerDrawable(
            @NonNull Bitmap bitmap,
            float cornerRadiusPx,
            float strokeWidthPx,
            int strokeColor) {
        this.bitmap = bitmap;
        this.cornerRadiusPx = Math.max(0f, cornerRadiusPx);
        this.strokeWidthPx = Math.max(0f, strokeWidthPx);

        this.shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        this.bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        this.bitmapPaint.setShader(this.shader);

        if (this.strokeWidthPx > 0f && (strokeColor >>> 24) != 0) {
            this.strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            this.strokePaint.setStyle(Paint.Style.STROKE);
            this.strokePaint.setStrokeWidth(this.strokeWidthPx);
            this.strokePaint.setColor(strokeColor);
        } else {
            this.strokePaint = null;
        }
    }

    @Nullable
    public static RoundedBannerDrawable fromResource(
            @NonNull Context context,
            @DrawableRes int resId,
            float cornerRadiusPx,
            float strokeWidthPx,
            int strokeColor) {
        Bitmap bmp;
        synchronized (RES_BITMAP_CACHE) {
            bmp = RES_BITMAP_CACHE.get(resId);
        }
        if (bmp == null || bmp.isRecycled()) {
            BitmapFactory.Options boundsOpts = new BitmapFactory.Options();
            boundsOpts.inJustDecodeBounds = true;
            BitmapFactory.decodeResource(context.getResources(), resId, boundsOpts);

            int sample = 1;
            int maxTargetWidth = 720;
            while (boundsOpts.outWidth / (sample * 2) >= maxTargetWidth) {
                sample *= 2;
            }

            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            decodeOpts.inSampleSize = sample;
            decodeOpts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bmp = BitmapFactory.decodeResource(context.getResources(), resId, decodeOpts);
            if (bmp != null) {
                synchronized (RES_BITMAP_CACHE) {
                    RES_BITMAP_CACHE.put(resId, bmp);
                }
            }
        }
        if (bmp == null) {
            return null;
        }
        return new RoundedBannerDrawable(bmp, cornerRadiusPx, strokeWidthPx, strokeColor);
    }

    @Nullable
    public static Drawable wrapDrawable(
            @Nullable Drawable source,
            float cornerRadiusPx,
            float strokeWidthPx,
            int strokeColor) {
        if (source == null) return null;
        if (source instanceof RoundedBannerDrawable) return source;

        Bitmap bmp = extractOrRenderBitmap(source);
        if (bmp == null) {
            return source;
        }
        return new RoundedBannerDrawable(bmp, cornerRadiusPx, strokeWidthPx, strokeColor);
    }

    @Nullable
    private static Bitmap extractOrRenderBitmap(@NonNull Drawable d) {
        if (d instanceof BitmapDrawable) {
            Bitmap b = ((BitmapDrawable) d).getBitmap();
            if (b != null && !b.isRecycled()) {
                return b;
            }
        }
        int w = d.getIntrinsicWidth() > 0 ? Math.min(d.getIntrinsicWidth(), 640) : 320;
        int h = d.getIntrinsicHeight() > 0 ? Math.min(d.getIntrinsicHeight(), 360) : 180;
        try {
            Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            d.setBounds(0, 0, w, h);
            d.draw(canvas);
            return bitmap;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    protected void onBoundsChange(@NonNull Rect bounds) {
        super.onBoundsChange(bounds);
        drawBounds.set(bounds);
        if (strokePaint != null) {
            float half = strokeWidthPx * 0.5f;
            strokeBounds.set(
                    bounds.left + half,
                    bounds.top + half,
                    bounds.right - half,
                    bounds.bottom - half);
        }

        float viewW = bounds.width();
        float viewH = bounds.height();
        int bmpW = bitmap.getWidth();
        int bmpH = bitmap.getHeight();
        if (viewW <= 0f || viewH <= 0f || bmpW <= 0 || bmpH <= 0) {
            return;
        }

        // Exact CENTER_CROP matrix mapped into bounds
        float scale;
        float dx = 0f;
        float dy = 0f;
        if (bmpW * viewH > viewW * bmpH) {
            scale = viewH / (float) bmpH;
            dx = (viewW - bmpW * scale) * 0.5f;
        } else {
            scale = viewW / (float) bmpW;
            dy = (viewH - bmpH * scale) * 0.5f;
        }

        shaderMatrix.setScale(scale, scale);
        shaderMatrix.postTranslate(bounds.left + dx, bounds.top + dy);
        shader.setLocalMatrix(shaderMatrix);
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        if (drawBounds.isEmpty() || bitmap.isRecycled()) return;
        canvas.drawRoundRect(drawBounds, cornerRadiusPx, cornerRadiusPx, bitmapPaint);
        if (strokePaint != null) {
            float sr = Math.max(0f, cornerRadiusPx - strokeWidthPx * 0.5f);
            canvas.drawRoundRect(strokeBounds, sr, sr, strokePaint);
        }
    }

    @Override
    public int getIntrinsicWidth() {
        // Return -1 so ImageView fills exact view bounds without cropping off rounded corners
        return -1;
    }

    @Override
    public int getIntrinsicHeight() {
        return -1;
    }

    @Override
    public void setAlpha(int alpha) {
        bitmapPaint.setAlpha(alpha);
        if (strokePaint != null) {
            int baseAlpha = 0x30;
            strokePaint.setAlpha((baseAlpha * alpha) / 255);
        }
        invalidateSelf();
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        bitmapPaint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override
    @SuppressWarnings("deprecation")
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}

