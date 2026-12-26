package com.hangsheng.bilimusic;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/**
 * 图标按钮。
 *
 * 图标本身只是视觉元素，触控目标必须比图标大 —— 这里的视图尺寸就是触控热区，
 * 图标按 iconRatio 居中缩小，保证手指点得中。
 *
 * 按下态用一层半透明白色叠在底色上，不改变布局、不做位移，
 * 避免行车中点击时界面跳动。
 */
public class IconButton extends View {

    private int icon;
    private int iconColor;
    private int bgColor;
    private boolean circle;
    private float iconRatio;
    private int sizePx;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public IconButton(Context ctx, int sizePx, int icon, int iconColor, int bgColor,
                      boolean circle, float iconRatio) {
        super(ctx);
        this.sizePx = sizePx;
        this.icon = icon;
        this.iconColor = iconColor;
        this.bgColor = bgColor;
        this.circle = circle;
        this.iconRatio = iconRatio;
        setClickable(true);
    }

    public void setIcon(int icon) {
        if (this.icon != icon) {
            this.icon = icon;
            invalidate();
        }
    }

    public void setIconColor(int color) {
        this.iconColor = color;
        invalidate();
    }

    public void setBgColor(int color) {
        this.bgColor = color;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = resolveSize(sizePx, widthMeasureSpec);
        int h = resolveSize(sizePx, heightMeasureSpec);
        setMeasuredDimension(w, h);
    }

    @Override
    public void setPressed(boolean pressed) {
        super.setPressed(pressed);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        float cx = w / 2f;
        float cy = h / 2f;
        float r = Math.min(w, h) / 2f;

        if (circle && bgColor != Color.TRANSPARENT) {
            bgPaint.setColor(bgColor);
            canvas.drawCircle(cx, cy, r, bgPaint);
        }
        if (isPressed()) {
            bgPaint.setColor(0x26FFFFFF);
            if (circle) {
                canvas.drawCircle(cx, cy, r, bgPaint);
            } else {
                canvas.drawRect(0, 0, w, h, bgPaint);
            }
        }
        Icons.draw(canvas, icon, cx, cy, Math.min(w, h) * iconRatio, iconColor);
    }
}
