package org.usbcamera.renolink;

/** Crop coordinates are relative to the rotated image. Size is a fraction of its short edge. */
record Framing(int quarterTurns, boolean editing, float x, float y, float size, boolean cropped, boolean automatic) {
    private static final int SCALE = 511;
    static final Framing DEFAULT = new Framing(0, false, .5f, .5f, 1);

    Framing(int quarterTurns, boolean editing, float x, float y, float size) {
        this(quarterTurns, editing, x, y, size, false, false);
    }

    Framing {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(size)) {
            throw new IllegalArgumentException("Invalid crop coordinates");
        }
        quarterTurns = Math.floorMod(quarterTurns, 4);
        size = limit(size, .15f, 1);
        float halfWidth = size * (quarterTurns % 2 == 0 ? 9f / 16 : 1) / 2;
        float halfHeight = size * (quarterTurns % 2 == 0 ? 1 : 9f / 16) / 2;
        x = limit(x, halfWidth, 1 - halfWidth);
        y = limit(y, halfHeight, 1 - halfHeight);
    }

    enum Shape {
        LANDSCAPE, PORTRAIT, SQUARE;

        int width(CaptureProfile profile) { return this == LANDSCAPE ? profile.width : profile.height; }
        int height(CaptureProfile profile) { return this == PORTRAIT ? profile.width : profile.height; }

        static Shape fromWire(String value) {
            if ("portrait".equals(value)) return PORTRAIT;
            if ("square".equals(value)) return SQUARE;
            return LANDSCAPE;
        }
    }

    Framing rotate(int direction) {
        return direction == 1 ? new Framing(quarterTurns + 1, editing, 1 - y, x, size, cropped, automatic)
                : new Framing(quarterTurns - 1, editing, y, 1 - x, size, cropped, automatic);
    }

    Framing rotate(int direction, boolean mirrored) {
        return mirrored ? flipHorizontally().rotate(direction).flipHorizontally() : rotate(direction);
    }

    Framing edit(boolean value) { return new Framing(quarterTurns, value, x, y, size, cropped, automatic); }
    Framing crop(boolean value) { return new Framing(quarterTurns, editing, x, y, size, value, automatic); }
    Framing auto(boolean value) { return new Framing(quarterTurns, editing, x, y, size, cropped, value); }
    Framing flipHorizontally() { return new Framing(quarterTurns, editing, 1 - x, y, size, cropped, automatic); }

    Framing atAngle(int angle, boolean mirrored) {
        Framing turned = this;
        while (turned.quarterTurns != angle) turned = turned.rotate(1, mirrored);
        return turned;
    }

    int pack() {
        return (automatic ? 1 << 31 : 0) | (cropped ? 1 << 30 : 0)
                | (Math.round(size * SCALE) << 21) | (Math.round(y * SCALE) << 12)
                | (Math.round(x * SCALE) << 3) | (editing ? 4 : 0) | quarterTurns;
    }

    static Framing unpack(int packed) {
        return new Framing(packed & 3, (packed & 4) != 0, ((packed >>> 3) & SCALE) / (float) SCALE,
                ((packed >>> 12) & SCALE) / (float) SCALE, ((packed >>> 21) & SCALE) / (float) SCALE,
                (packed & (1 << 30)) != 0, packed < 0);
    }

    Rect fit(Rect canvas, float sourceWidth, float sourceHeight) {
        if (quarterTurns % 2 != 0) {
            float swap = sourceWidth;
            sourceWidth = sourceHeight;
            sourceHeight = swap;
        }
        float scale = Math.min(canvas.width / sourceWidth, canvas.height / sourceHeight);
        float width = sourceWidth * scale;
        float height = sourceHeight * scale;
        return new Rect(canvas.left + (canvas.width - width) / 2, canvas.top + (canvas.height - height) / 2,
                width, height);
    }

    Rect crop(Rect source) {
        float side = size * Math.min(source.width, source.height);
        return new Rect(source.left + x * source.width - side / 2, source.top + y * source.height - side / 2,
                side, side);
    }

    record Rect(float left, float top, float width, float height) { }

    private static float limit(float value, float min, float max) { return Math.max(min, Math.min(max, value)); }
}
