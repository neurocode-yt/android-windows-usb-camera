package org.usbcamera.renolink;

record VideoEffects(boolean mirrored, int vivid) {
    static final VideoEffects OFF = new VideoEffects(false, 0);

    VideoEffects {
        vivid = Math.max(0, Math.min(100, vivid));
    }
}
