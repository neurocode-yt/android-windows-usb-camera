package org.usbcamera.renolink;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

import java.util.function.Consumer;

final class CropOverlay extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Consumer<Framing> changed;
    private final float handle;
    private Framing framing = Framing.DEFAULT;
    private Framing original;
    private float startX, startY;
    private int cornerX, cornerY;
    private float aspect = 1;

    CropOverlay(Context context, Consumer<Framing> changed) {
        super(context);
        this.changed = changed;
        handle = 6 * getResources().getDisplayMetrics().density;
        setContentDescription("Square crop editor. Drag inside to move or drag a corner to resize.");
        setVisibility(GONE);
    }

    void show(Framing value, boolean visible, float outputAspect) {
        aspect = outputAspect;
        if (!visible) original = null;
        if (original == null) framing = value;
        setVisibility(visible ? VISIBLE : GONE);
        invalidate();
    }

    private Framing.Rect source() {
        float width = Math.min(getWidth(), getHeight() * aspect);
        float height = width / aspect;
        Framing.Rect output = new Framing.Rect((getWidth() - width) / 2f, (getHeight() - height) / 2f, width, height);
        return framing.fit(output, 16, 9);
    }

    @Override protected void onDraw(Canvas canvas) {
        Framing.Rect source = source();
        Framing.Rect crop = framing.crop(source);
        float l = crop.left(), t = crop.top(), r = l + crop.width(), b = t + crop.height();
        paint.setColor(0x88000000);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawRect(source.left(), source.top(), source.left() + source.width(), t, paint);
        canvas.drawRect(source.left(), b, source.left() + source.width(), source.top() + source.height(), paint);
        canvas.drawRect(source.left(), t, l, b, paint);
        canvas.drawRect(r, t, source.left() + source.width(), b, paint);
        paint.setColor(0xffa7ffd0);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(handle / 3);
        canvas.drawRect(l, t, r, b, paint);
        paint.setStyle(Paint.Style.FILL);
        for (float x : new float[]{l, r}) {
            for (float y : new float[]{t, b}) canvas.drawRect(x - handle, y - handle, x + handle, y + handle, paint);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        float x = event.getX(), y = event.getY();
        Framing.Rect source = source();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                Framing.Rect box = framing.crop(source);
                float endX = box.left() + box.width(), endY = box.top() + box.height();
                int sx = Math.abs(x - box.left()) < 3 * handle ? -1 : Math.abs(x - endX) < 3 * handle ? 1 : 0;
                int sy = Math.abs(y - box.top()) < 3 * handle ? -1 : Math.abs(y - endY) < 3 * handle ? 1 : 0;
                cornerX = sx != 0 && sy != 0 ? sx : 0;
                cornerY = cornerX != 0 ? sy : 0;
                if (cornerX == 0 && (x < box.left() || x > endX || y < box.top() || y > endY)) return false;
                original = framing;
                startX = x;
                startY = y;
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (original == null) return false;
                framing = drag(original, source, x - startX, y - startY);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP -> {
                if (original == null) return false;
                framing = drag(original, source, x - startX, y - startY);
                original = null;
                invalidate();
                changed.accept(framing);
                performClick();
                return true;
            }
            case MotionEvent.ACTION_CANCEL -> {
                if (original != null) framing = original;
                original = null;
                invalidate();
                return true;
            }
            default -> { return true; }
        }
    }

    @Override public boolean performClick() { return super.performClick(); }

    private Framing drag(Framing initial, Framing.Rect source, float dx, float dy) {
        if (cornerX == 0) return new Framing(initial.quarterTurns(), true, initial.x() + dx / source.width(),
                initial.y() + dy / source.height(), initial.size(), initial.cropped(), initial.automatic());
        Framing.Rect box = initial.crop(source);
        float anchorX = box.left() + (cornerX < 0 ? box.width() : 0);
        float anchorY = box.top() + (cornerY < 0 ? box.height() : 0);
        float shortEdge = Math.min(source.width(), source.height());
        float maxX = cornerX < 0 ? anchorX - source.left() : source.left() + source.width() - anchorX;
        float maxY = cornerY < 0 ? anchorY - source.top() : source.top() + source.height() - anchorY;
        float side = Math.min(Math.min(maxX, maxY), Math.max(.15f * shortEdge,
                box.width() + (dx * cornerX + dy * cornerY) / 2));
        return new Framing(initial.quarterTurns(), true, (anchorX - source.left() + cornerX * side / 2) / source.width(),
                (anchorY - source.top() + cornerY * side / 2) / source.height(), side / shortEdge,
                initial.cropped(), initial.automatic());
    }
}
