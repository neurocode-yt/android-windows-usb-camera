package org.usbcamera.renolink;

import android.graphics.Bitmap;

record ChromaSettings(boolean enabled, int keyColor, int intensity, int cleanup, int feather,
                      int backgroundColor, Bitmap backgroundImage) {
    static final int GREEN = 0xff00ff00;
    static final int BLUE = 0xff0066ff;
    static final int DEFAULT_BACKGROUND = 0xff192431;
    static final int SOLID_GREEN_BACKGROUND = GREEN;
    static final ChromaSettings DEFAULT = new ChromaSettings(true, GREEN, 44, 16, 24,
            DEFAULT_BACKGROUND, null);

    ChromaSettings disabled() {
        return new ChromaSettings(false, keyColor, intensity, cleanup, feather, backgroundColor, backgroundImage);
    }
}
