package com.douyinclip.mobile;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

/** Resolution-independent, entirely offline artwork; no image assets or media access. */
public final class ThemeArtView extends View {
    private ThemeCatalog.Theme theme;
    private final boolean preview;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private Typeface titleFace;

    public ThemeArtView(Context context, ThemeCatalog.Theme theme, boolean preview) {
        super(context);
        this.preview = preview;
        setTheme(theme);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setFocusable(false);
    }

    public void setTheme(ThemeCatalog.Theme theme) {
        this.theme = theme == null ? ThemeCatalog.get(0) : theme;
        titleFace = Typeface.create(this.theme.titleFamily, Typeface.BOLD);
        invalidate();
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        float density = getResources().getDisplayMetrics().density;
        int width = Math.round((preview ? 150 : 320) * density) + getPaddingLeft() + getPaddingRight();
        int height = Math.round((preview ? 130 : 64) * density) + getPaddingTop() + getPaddingBottom();
        setMeasuredDimension(resolveSize(Math.max(width, getSuggestedMinimumWidth()), widthMeasureSpec),
            resolveSize(Math.max(height, getSuggestedMinimumHeight()), heightMeasureSpec));
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth() - getPaddingLeft() - getPaddingRight();
        float h = getHeight() - getPaddingTop() - getPaddingBottom();
        if (w <= 0 || h <= 0) return;
        int save = canvas.save();
        canvas.translate(getPaddingLeft(), getPaddingTop());
        canvas.clipRect(0, 0, w, h);
        if (preview) drawPreview(canvas, w, h);
        else drawMotif(canvas, 0, 0, w, h);
        canvas.restoreToCount(save);
    }

    private void drawPreview(Canvas canvas, float w, float h) {
        drawMotif(canvas, 0, 0, w, h);
        fill(alpha(theme.bg, 205));
        canvas.drawRect(0, 0, w, h, paint);
        // A portrait mini-app, not the desktop sidebar: header, input, 2-column cards, bottom tabs.
        float phoneH = h * .91f;
        float phoneW = Math.min(w * .82f, phoneH * .86f);
        float x = (w - phoneW) / 2f, y = (h - phoneH) / 2f;
        int save = canvas.save();
        canvas.translate(x, y);
        canvas.scale(phoneW / 100f, phoneH / 118f);
        float r = Math.min(theme.radius * .45f, 9f);
        round(canvas, 2, 3, 102, 121, r, alpha(theme.text, theme.shadow > 0 ? 35 : 14));
        round(canvas, 0, 0, 100, 118, r, theme.surface);
        strokeRound(canvas, 0, 0, 100, 118, r, theme.line, theme.borderWidth == 2 ? 1.4f : .65f);
        path.reset();
        rect.set(0, 0, 100, 118);
        path.addRoundRect(rect, r, r, Path.Direction.CW);
        canvas.clipPath(path);
        fill(theme.bg); canvas.drawRect(0, 0, 100, 23, paint);
        circle(canvas, 10, 11, 3, theme.accent);
        fill(theme.text); paint.setTypeface(titleFace); paint.setTextSize(8.5f);
        canvas.drawText("抖音提取", 17, 14, paint);
        for (int i = 0; i < 3; i++) circle(canvas, 83 + i * 4, 10, .8f, theme.muted);
        round(canvas, 7, 27, 93, 39, theme.buttonRadius * .3f, theme.field);
        strokeRound(canvas, 7, 27, 93, 39, theme.buttonRadius * .3f, theme.line, .6f);
        ovalStroke(canvas, 11, 30, 15, 34, theme.muted, .8f);
        line(canvas, 15, 34, 17, 36, theme.muted, .8f);
        round(canvas, 22, 32, 63, 34, 1, alpha(theme.muted, 130));
        round(canvas, 74, 29, 90, 37, theme.buttonRadius * .25f, theme.accent);
        line(canvas, 79, 33, 85, 33, theme.accentText, 1);
        drawMotif(canvas, 7, 43, 86, 20);
        for (int i = 0; i < 2; i++) {
            float cx = 7 + i * 45;
            round(canvas, cx, 68, cx + 41, 101, theme.coverRadius * .3f, theme.field);
            int card = canvas.save();
            path.reset(); rect.set(cx, 68, cx + 41, 92);
            path.addRoundRect(rect, theme.coverRadius * .3f, theme.coverRadius * .3f, Path.Direction.CW);
            canvas.clipPath(path);
            drawMotif(canvas, cx, 68, 41, 24);
            canvas.restoreToCount(card);
            round(canvas, cx + 3, 95, cx + 28, 97, .6f, theme.text);
            round(canvas, cx + 3, 99, cx + 19, 100, .4f, theme.muted);
        }
        fill(theme.bg); canvas.drawRect(0, 106, 100, 118, paint);
        line(canvas, 0, 106, 100, 106, theme.line, .6f);
        for (int i = 0; i < 3; i++) {
            circle(canvas, 22 + i * 28, 111, 1.7f, i == 0 ? theme.accent : theme.muted);
            round(canvas, 18 + i * 28, 115, 26 + i * 28, 116, .5f, i == 0 ? theme.accent : theme.muted);
        }
        canvas.restoreToCount(save);
    }

    /** Each motif uses a 300 x 100 design space, independently fitted to its destination. */
    private void drawMotif(Canvas canvas, float x, float y, float w, float h) {
        int save = canvas.save();
        canvas.translate(x, y); canvas.scale(w / 300f, h / 100f);
        canvas.clipRect(0, 0, 300, 100);
        fill(theme.bg); canvas.drawRect(0, 0, 300, 100, paint);
        switch (theme.index) {
            case 1: ink(canvas); break;
            case 2: glass(canvas); break;
            case 3: notes(canvas); break;
            case 4: swiss(canvas); break;
            case 5: brutal(canvas); break;
            case 6: botanical(canvas); break;
            case 7: pixel(canvas); break;
            case 8: architecture(canvas); break;
            case 9: chrome(canvas); break;
            default: aurora(canvas); break;
        }
        paint.setShader(null);
        canvas.restoreToCount(save);
    }

    private void ink(Canvas c) {
        polygon(c, 0x66AAB19D, 0,68, 54,34, 87,55, 144,20, 210,62, 246,42, 300,68, 300,100, 0,100);
        polygon(c, 0xAA727E68, 0,78, 66,53, 114,72, 183,43, 237,72, 300,56, 300,100, 0,100);
        for (int i = 0; i < 35; i++) circle(c, (i * 37) % 300, (i * 19) % 100, .4f, 0x33857F6B);
        strokeRound(c, 268, 10, 286, 28, 0, 0xFFA14D38, 1.4f);
        round(c, 271, 13, 283, 25, 0, 0xFFA14D38);
        line(c, 274, 15, 274, 23, theme.bg, .7f);
        line(c, 277, 19, 281, 19, theme.bg, .7f);
    }

    private void glass(Canvas c) {
        fill(theme.bg);
        paint.setShader(new LinearGradient(0, 0, 0, 100, 0xFF9FC5D1, 0xFF526F7A, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 300, 100, paint); paint.setShader(null);
        oval(c, 174, -65, 324, 20, 0x66F5FBF1);
        polygon(c, 0xAA436771, 0,68, 60,32, 117,64, 186,25, 246,63, 300,38, 300,100, 0,100);
        polygon(c, 0xBB21464C, 0,80, 66,58, 141,76, 216,51, 300,77, 300,100, 0,100);
        round(c, 186, 12, 276, 73, 8, 0x32F5FAFA);
        strokeRound(c, 186, 12, 276, 73, 8, 0x88FFFFFF, .9f);
        line(c, 202, 25, 254, 25, 0x99FFFFFF, 1.5f);
        line(c, 202, 32, 238, 32, 0x55FFFFFF, 1);
    }

    private void notes(Canvas c) {
        int s = c.save(); c.rotate(-5, 85, 48);
        round(c, 24, 19, 148, 79, 1, 0x18807960);
        round(c, 21, 15, 145, 75, 1, 0xFFD9DFBC); c.restoreToCount(s);
        s = c.save(); c.rotate(5, 218, 37);
        round(c, 165, 12, 276, 65, 1, 0x18807960);
        round(c, 162, 8, 273, 61, 1, 0xFFE8D3C8); c.restoreToCount(s);
        round(c, 87, 52, 219, 97, 1, 0x18807960);
        round(c, 84, 49, 216, 93, 1, 0xFFD9D8EA);
        round(c, 130, 44, 168, 54, 0, 0x99DFCCAE);
        for (int i = 0; i < 4; i++) line(c, 102, 61 + i * 6, 195, 61 + i * 6, 0x555E5B51, .9f);
        polygon(c, 0xCCCAA58A, 235,78, 260,67, 276,83, 243,91);
    }

    private void swiss(Canvas c) {
        grid(c, 24, 0x1920211E);
        round(c, 24, 16, 132, 53, 0, 0xFF2346E8);
        oval(c, 178, 15, 252, 43, 0xFFF24B2C);
        round(c, 165, 57, 273, 83, 0, theme.bg);
        line(c, 24, 74, 144, 74, theme.text, 2);
        line(c, 24, 82, 98, 82, theme.text, .8f);
        line(c, 165, 57, 273, 57, theme.text, .8f);
    }

    private void brutal(Canvas c) {
        round(c, 31, 24, 181, 84, 0, theme.text);
        round(c, 24, 16, 174, 76, 1, theme.accent);
        strokeRound(c, 24, 16, 174, 76, 1, theme.text, 2.5f);
        strokeRound(c, 48, 26, 198, 85, 0, theme.text, 2.5f);
        polygon(c, 0xFFD5C7F5, 234,16, 282,31, 234,46, 186,31);
        line(c, 234, 16, 282, 31, theme.text, 1.8f);
        line(c, 282, 31, 234, 46, theme.text, 1.8f);
        line(c, 234, 46, 186, 31, theme.text, 1.8f);
        line(c, 186, 31, 234, 16, theme.text, 1.8f);
        for (int i = 0; i < 4; i++) line(c, 24, 90 + i * 2, 144, 90 + i * 2, theme.text, .6f);
    }

    private void aurora(Canvas c) {
        fill(theme.bg);
        paint.setShader(new RadialGradient(65, 65, 130, new int[] {0xAA8E69E3, 0x008E69E3}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 300, 100, paint);
        paint.setShader(new RadialGradient(225, 15, 125, new int[] {0x8844B397, 0x0044B397}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 300, 100, paint); paint.setShader(null);
        arc(c, 36, 12, 276, 112, 190, 145, 0x99C0B0F4, 1.5f);
        arc(c, 60, 20, 249, 92, 190, 145, 0x886CC1A6, .9f);
        for (int i = 0; i < 9; i++) circle(c, 22 + i * 31, 14 + (i * 17) % 49, .6f, 0x99ECEEF1);
    }

    private void botanical(Canvas c) {
        for (float bx : new float[] {75, 216}) {
            arc(c, bx - 30, 20, bx + 30, 130, 180, 180, 0xAA294635, 1.7f);
            line(c, bx, 91, bx, 35, 0x99294635, 1);
            for (int i = 0; i < 5; i++) {
                float yy = 42 + i * 8.5f;
                float side = i % 2 == 0 ? -1 : 1;
                path.reset(); path.moveTo(bx, yy);
                path.cubicTo(bx + side * 8, yy - 10, bx + side * 27, yy - 8, bx + side * 25, yy - 2);
                path.cubicTo(bx + side * 20, yy + 5, bx + side * 8, yy + 5, bx, yy);
                fill(0xBB91A17E); c.drawPath(path, paint);
                line(c, bx, yy, bx + side * 22, yy - 2, 0x66294635, .6f);
            }
        }
        oval(c, 123, 68, 177, 96, 0x99D7D6C5);
    }

    private void pixel(Canvas c) {
        for (int yy = 4; yy < 100; yy += 14) for (int xx = 4; xx < 300; xx += 14)
            round(c, xx, yy, xx + 1.2f, yy + 1.2f, 0, 0x4440344F);
        polygon(c, 0xFF8B75B1, 36,78, 36,58, 60,58, 60,43, 84,43, 84,54, 108,54, 108,65, 132,65, 132,78);
        polygon(c, 0xFFD1C3E0, 168,84, 168,66, 186,66, 186,51, 210,51, 210,62, 234,62, 234,72, 258,72, 258,84);
        round(c, 30, 78, 270, 86, 0, theme.text);
        round(c, 228, 22, 234, 34, 0, theme.accent);
        round(c, 222, 26, 240, 30, 0, theme.accent);
        round(c, 66, 43, 78, 46, 0, 0xFFB5D6A0);
    }

    private void architecture(Canvas c) {
        grid(c, 24, 0x16282923);
        strokeRound(c, 54, 20, 144, 82, 0, 0xAA686C63, .9f);
        round(c, 84, 35, 117, 82, 0, 0xBBDDDAD0);
        strokeRound(c, 168, 12, 249, 70, 0, 0x997A7E73, .8f);
        line(c, 24, 84, 276, 84, 0xAA4C4F48, 1);
        for (float xx : new float[] {54, 144, 168, 249}) line(c, xx, 8, xx, 91, 0x334B4E46, .5f);
        line(c, 54, 92, 144, 92, 0x88686C63, .6f);
        line(c, 54, 90, 54, 94, 0x88686C63, .6f);
        line(c, 144, 90, 144, 94, 0x88686C63, .6f);
    }

    private void chrome(Canvas c) {
        fill(theme.bg);
        paint.setShader(new LinearGradient(0, 0, 0, 100,
            new int[] {0xFFF8FAFB, 0xFFB8C0C8, 0xFFF9FBFC, 0xFF86919C, 0xFFE8EDF1},
            new float[] {0, .28f, .43f, .72f, 1}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 300, 100, paint); paint.setShader(null);
        for (int i = 0; i < 8; i++) line(c, 0, 14 + i * 10, 300, 14 + i * 10, 0x88FFFFFF, .5f);
        ovalStroke(c, 185, 38, 247, 66, 0xDD4D5761, 1.8f);
        ovalStroke(c, 190, 30, 242, 74, 0xEEFFFFFF, 1.1f);
        circle(c, 216, 52, 2, 0xFF46505A);
        line(c, 25, 22, 47, 22, 0xFF4F6375, 1.6f);
        line(c, 25, 28, 38, 28, 0xAA4F6375, .8f);
        for (int i = 0; i < 6; i++) line(c, 26 + i * 4, 77, 26 + i * 4, 85, 0xCC4F6375, .6f);
    }

    private void grid(Canvas c, int step, int color) {
        for (int x = 0; x <= 300; x += step) line(c, x, 0, x, 100, color, .55f);
        for (int y = 0; y <= 100; y += step) line(c, 0, y, 300, y, color, .55f);
    }
    private void fill(int color) { paint.setShader(null); paint.setStyle(Paint.Style.FILL); paint.setColor(color); }
    private void stroke(int color, float width) { fill(color); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(width); }
    private void round(Canvas c, float l, float t, float r, float b, float radius, int color) {
        fill(color); rect.set(l, t, r, b); c.drawRoundRect(rect, radius, radius, paint);
    }
    private void strokeRound(Canvas c, float l, float t, float r, float b, float radius, int color, float width) {
        stroke(color, width); rect.set(l, t, r, b); c.drawRoundRect(rect, radius, radius, paint);
    }
    private void line(Canvas c, float x1, float y1, float x2, float y2, int color, float width) {
        stroke(color, width); c.drawLine(x1, y1, x2, y2, paint);
    }
    private void circle(Canvas c, float x, float y, float radius, int color) { fill(color); c.drawCircle(x, y, radius, paint); }
    private void oval(Canvas c, float l, float t, float r, float b, int color) {
        fill(color); rect.set(l, t, r, b); c.drawOval(rect, paint);
    }
    private void ovalStroke(Canvas c, float l, float t, float r, float b, int color, float width) {
        stroke(color, width); rect.set(l, t, r, b); c.drawOval(rect, paint);
    }
    private void arc(Canvas c, float l, float t, float r, float b, float start, float sweep, int color, float width) {
        stroke(color, width); rect.set(l, t, r, b); c.drawArc(rect, start, sweep, false, paint);
    }
    private void polygon(Canvas c, int color, float... points) {
        path.reset(); path.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
        path.close(); fill(color); c.drawPath(path, paint);
    }
    private static int alpha(int color, int alpha) { return (color & 0x00FFFFFF) | (alpha << 24); }
}
