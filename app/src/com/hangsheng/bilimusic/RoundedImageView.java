package com.hangsheng.bilimusic;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.widget.ImageView;

/**
 * 圆角封面图。
 *
 * 封面一律「居中裁切」填满方框，不拉伸变形 —— 专辑封面比例各不相同，
 * 拉伸会让图片明显变形，是界面显脏的常见来源。
 *
 * 用 BitmapShader 画圆角而不是 clipPath：部分车机的硬件加速对 clipPath 支持不稳。
 */
public class RoundedImageView extends ImageView {

    private float radius;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix matrix = new Matrix();
    private final RectF rect = new RectF();

    public RoundedImageView(Context ctx, float radiusPx) {
        super(ctx);
        this.radius = radiusPx;
        setScaleType(ScaleType.CENTER_CROP);
    }

    public void setRadius(float radiusPx) {
        this.radius = radiusPx;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Drawable d = getDrawable();
        if (!(d instanceof BitmapDrawable)) {
            super.onDraw(canvas);
            return;
        }
        Bitmap bmp = ((BitmapDrawable) d).getBitmap();
        if (bmp == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) {
            super.onDraw(canvas);
            return;
        }

        float vw = getWidth();
        float vh = getHeight();
        float scale = Math.max(vw / bmp.getWidth(), vh / bmp.getHeight());
        matrix.reset();
        matrix.setScale(scale, scale);
        matrix.postTranslate((vw - bmp.getWidth() * scale) / 2f,
                (vh - bmp.getHeight() * scale) / 2f);

        paint.setShader(new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        paint.getShader().setLocalMatrix(matrix);
        rect.set(0, 0, vw, vh);
        canvas.drawRoundRect(rect, radius, radius, paint);
    }
}
