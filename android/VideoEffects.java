package org.usbcamera.renolink;

record VideoEffects(boolean mirrored, int vivid, int look, int exposure) {
    static final String[] LOOKS = {"Original", "Vivid", "Soft", "Warm", "Cool"};
    static final VideoEffects OFF = new VideoEffects(false, 0, 0, 50);

    VideoEffects(boolean mirrored, int vivid) { this(mirrored, vivid, vivid == 0 ? 0 : 1, 50); }

    VideoEffects {
        vivid = Math.max(0, Math.min(100, vivid));
        look = Math.max(0, Math.min(LOOKS.length - 1, look));
        exposure = Math.max(0, Math.min(100, exposure));
    }
}
