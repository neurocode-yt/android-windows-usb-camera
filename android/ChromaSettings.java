package org.usbcamera.renolink;

import android.graphics.Bitmap;

record ChromaSettings(boolean enabled, int keyColor, int intensity, int cleanup, int feather,
                      int backgroundColor, Bitmap backgroundImage) {
    static final int GREEN = 0xff00ff00;
    static final int BLUE = 0xff0066ff;
    static final int DEFAULT_BACKGROUND = 0xff192431;
    static final int SOLID_GREEN_BACKGROUND = GREEN;
    static final int ENABLED = 6, KEY = 7, INTENSITY = 8, CLEANUP = 9, FEATHER = 10, BACKGROUND = 11;
    static final int PHOTO = 1 << 24;
    static final ChromaSettings DEFAULT = new ChromaSettings(true, GREEN, 44, 16, 24,
            DEFAULT_BACKGROUND, null);

    ChromaSettings disabled() {
        return new ChromaSettings(false, keyColor, intensity, cleanup, feather, backgroundColor, backgroundImage);
    }

    static boolean valid(int command, int value) {
        int max = switch (command) {
            case ENABLED -> 1;
            case KEY -> 0xffffff;
            case INTENSITY, CLEANUP, FEATHER -> 100;
            case BACKGROUND -> 2 * PHOTO - 1;
            default -> -1;
        };
        return value >= 0 && value <= max;
    }

    int value(int command) {
        return switch (command) {
            case ENABLED -> enabled ? 1 : 0;
            case KEY -> keyColor & 0xffffff;
            case INTENSITY -> intensity;
            case CLEANUP -> cleanup;
            case FEATHER -> feather;
            case BACKGROUND -> (backgroundColor & 0xffffff) | (backgroundImage != null ? PHOTO : 0);
            default -> throw new IllegalArgumentException("Unknown green screen setting");
        };
    }

    ChromaSettings withValue(int command, int value, Bitmap savedPhoto) {
        if (!valid(command, value)) return this;
        return new ChromaSettings(command == ENABLED ? value == 1 : enabled,
                command == KEY ? value | 0xff000000 : keyColor,
                command == INTENSITY ? value : intensity,
                command == CLEANUP ? value : cleanup,
                command == FEATHER ? value : feather,
                command == BACKGROUND ? (value & 0xffffff) | 0xff000000 : backgroundColor,
                command == BACKGROUND ? ((value & PHOTO) != 0 ? savedPhoto : null) : backgroundImage);
    }

    static ChromaSettings fromWire(String input, Bitmap photo) {
        if (input == null) return DEFAULT;
        String[] fields = input.split(",", -1);
        if (fields.length != BACKGROUND - ENABLED + 1) return DEFAULT;
        ChromaSettings result = DEFAULT;
        try {
            for (int command = ENABLED; command <= BACKGROUND; command++) {
                result = result.withValue(command, Integer.parseInt(fields[command - ENABLED]), photo);
            }
        } catch (NumberFormatException invalid) {
            return DEFAULT;
        }
        return result;
    }
}
