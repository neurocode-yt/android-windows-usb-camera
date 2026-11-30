package org.usbcamera.renolink;

enum CaptureProfile {
    NATIVE(3840, 2160, 60, 36_000_000, false),
    CAMERA(1920, 1080, 30, 12_000_000, false),
    GREEN_SCREEN(1920, 1080, 30, 12_000_000, true);

    final int width;
    final int height;
    final int fps;
    final int bitrate;
    final boolean chroma;

    CaptureProfile(int width, int height, int fps, int bitrate, boolean chroma) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.bitrate = bitrate;
        this.chroma = chroma;
    }

    static CaptureProfile fromWire(String value) {
        if ("chroma".equals(value)) return GREEN_SCREEN;
        if ("camera".equals(value)) return CAMERA;
        return NATIVE;
    }
}
