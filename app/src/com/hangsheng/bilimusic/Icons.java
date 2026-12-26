package com.hangsheng.bilimusic;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

/**
 * 统一图标集。
 *
 * 所有图标都在 0..1 的归一化坐标里定义，绘制时统一缩放，
 * 因此整套图标线条粗细、视觉重量、留白比例完全一致 —— 混用不同风格的图标
 * 是界面显得廉价的最常见原因。
 *
 * 线性图标（搜索、歌词、退出、关闭、对勾）用圆头描边；
 * 实体图标（播放、暂停、切歌、音质柱）用填充。同一语义只出现一种风格。
 */
public final class Icons {

    public static final int PLAY = 0;
    public static final int PAUSE = 1;
    public static final int NEXT = 2;
    public static final int PREV = 3;
    public static final int LYRIC = 4;
    public static final int SEARCH = 5;
    public static final int LOGOUT = 6;
    public static final int QUALITY = 7;
    public static final int NOTE = 8;
    public static final int CLOSE = 9;
    public static final int CHECK = 10;

    private Icons() {
    }

    /**
     * 在以 (cx, cy) 为中心、边长 size 的正方形内绘制图标。
     */
    public static void draw(Canvas c, int type, float cx, float cy, float size, int color) {
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(color);
        fill.setStyle(Paint.Style.FILL);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(color);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(size * 0.085f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);

        float x = cx - size / 2f;
        float y = cy - size / 2f;
        float u = size;

        switch (type) {
            case PLAY:
                tri(c, fill, x + 0.30f * u, y + 0.20f * u,
                        x + 0.30f * u, y + 0.80f * u,
                        x + 0.82f * u, y + 0.50f * u);
                break;

            case PAUSE:
                rr(c, fill, x + 0.28f * u, y + 0.22f * u, x + 0.44f * u, y + 0.78f * u, 0.04f * u);
                rr(c, fill, x + 0.56f * u, y + 0.22f * u, x + 0.72f * u, y + 0.78f * u, 0.04f * u);
                break;

            case NEXT:
                tri(c, fill, x + 0.18f * u, y + 0.22f * u,
                        x + 0.18f * u, y + 0.78f * u,
                        x + 0.60f * u, y + 0.50f * u);
                rr(c, fill, x + 0.66f * u, y + 0.22f * u, x + 0.80f * u, y + 0.78f * u, 0.04f * u);
                break;

            case PREV:
                rr(c, fill, x + 0.20f * u, y + 0.22f * u, x + 0.34f * u, y + 0.78f * u, 0.04f * u);
                tri(c, fill, x + 0.82f * u, y + 0.22f * u,
                        x + 0.82f * u, y + 0.78f * u,
                        x + 0.40f * u, y + 0.50f * u);
                break;

            case LYRIC:
                line(c, stroke, x + 0.20f * u, y + 0.30f * u, x + 0.80f * u, y + 0.30f * u);
                line(c, stroke, x + 0.20f * u, y + 0.50f * u, x + 0.80f * u, y + 0.50f * u);
                line(c, stroke, x + 0.20f * u, y + 0.70f * u, x + 0.56f * u, y + 0.70f * u);
                break;

            case SEARCH:
                c.drawCircle(x + 0.44f * u, y + 0.44f * u, 0.21f * u, stroke);
                line(c, stroke, x + 0.60f * u, y + 0.60f * u, x + 0.80f * u, y + 0.80f * u);
                break;

            case LOGOUT:
                // 电源符号：开口圆弧 + 竖线
                RectF arc = new RectF(x + 0.22f * u, y + 0.24f * u, x + 0.78f * u, y + 0.80f * u);
                c.drawArc(arc, -60f, 300f, false, stroke);
                line(c, stroke, x + 0.50f * u, y + 0.14f * u, x + 0.50f * u, y + 0.48f * u);
                break;

            case QUALITY:
                rr(c, fill, x + 0.20f * u, y + 0.52f * u, x + 0.33f * u, y + 0.82f * u, 0.03f * u);
                rr(c, fill, x + 0.43f * u, y + 0.26f * u, x + 0.56f * u, y + 0.82f * u, 0.03f * u);
                rr(c, fill, x + 0.66f * u, y + 0.40f * u, x + 0.79f * u, y + 0.82f * u, 0.03f * u);
                break;

            case NOTE:
                c.drawCircle(x + 0.38f * u, y + 0.72f * u, 0.13f * u, fill);
                line(c, stroke, x + 0.51f * u, y + 0.72f * u, x + 0.51f * u, y + 0.20f * u);
                line(c, stroke, x + 0.51f * u, y + 0.20f * u, x + 0.74f * u, y + 0.30f * u);
                break;

            case CLOSE:
                line(c, stroke, x + 0.26f * u, y + 0.26f * u, x + 0.74f * u, y + 0.74f * u);
                line(c, stroke, x + 0.74f * u, y + 0.26f * u, x + 0.26f * u, y + 0.74f * u);
                break;

            case CHECK:
                Path p = new Path();
                p.moveTo(x + 0.22f * u, y + 0.52f * u);
                p.lineTo(x + 0.42f * u, y + 0.72f * u);
                p.lineTo(x + 0.78f * u, y + 0.30f * u);
                c.drawPath(p, stroke);
                break;

            default:
                break;
        }
    }

    private static void tri(Canvas c, Paint p, float x1, float y1, float x2, float y2,
                            float x3, float y3) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        path.lineTo(x3, y3);
        path.close();
        c.drawPath(path, p);
    }

    private static void rr(Canvas c, Paint p, float l, float t, float r, float b, float radius) {
        c.drawRoundRect(new RectF(l, t, r, b), radius, radius, p);
    }

    private static void line(Canvas c, Paint p, float x1, float y1, float x2, float y2) {
        c.drawLine(x1, y1, x2, y2, p);
    }
}
