package org.usbcamera.renolink;

import android.graphics.Bitmap;
import android.graphics.Movie;
import android.media.MediaMetadataRetriever;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

@SuppressWarnings("deprecation")
record BackgroundMedia(File file, boolean gif, int width, int height, Bitmap openingFrame) {
    static final int MAX_BYTES = 128 * 1024 * 1024;

    static BackgroundMedia inspect(File file) throws IOException {
        String signature;
        try (InputStream stream = new FileInputStream(file)) {
            signature = new String(stream.readNBytes(6), StandardCharsets.US_ASCII);
        }
        if ("GIF87a".equals(signature) || "GIF89a".equals(signature)) {
            Movie gif = decodeGif(file);
            float scale = Math.min(1f, 1440f / Math.max(gif.width(), gif.height()));
            return new BackgroundMedia(file, true, Math.max(1, Math.round(gif.width() * scale)),
                    Math.max(1, Math.round(gif.height() * scale)), null);
        }
        try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
            metadata.setDataSource(file.getAbsolutePath());
            if (!"video/mp4".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE))
                    || !"yes".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))) {
                throw new IOException("Choose a GIF or an MP4 with video");
            }
            int width = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int height = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            if (width <= 0 || height <= 0) throw new IOException("Invalid background dimensions");
            String rotation = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            boolean sideways = "90".equals(rotation) || "270".equals(rotation);
            Bitmap opening = null;
            try {
                MediaMetadataRetriever.BitmapParams params = new MediaMetadataRetriever.BitmapParams();
                params.setPreferredConfig(Bitmap.Config.ARGB_8888);
                opening = metadata.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        1440, 1440, params);
            } catch (RuntimeException error) {
                Log.w("RenoUsbCamera", "Could not read the first frame for a loop dissolve", error);
            }
            return new BackgroundMedia(file, false, sideways ? height : width, sideways ? width : height, opening);
        }
    }

    BackgroundMedia atFile(File destination) {
        return new BackgroundMedia(destination, gif, width, height, openingFrame);
    }

    static Movie decodeGif(File file) throws IOException {
        Movie movie = Movie.decodeFile(file.getAbsolutePath());
        if (movie == null || movie.width() <= 0 || movie.height() <= 0) throw new IOException("Invalid GIF");
        return movie;
    }

    static void copy(InputStream input, File destination, int length) throws IOException {
        try (FileOutputStream output = new FileOutputStream(destination)) {
            byte[] buffer = new byte[256 * 1024];
            if (length >= 0) {
                while (length > 0) {
                    int bytes = input.read(buffer, 0, Math.min(buffer.length, length));
                    if (bytes < 0) throw new IOException("Incomplete background transfer");
                    output.write(buffer, 0, bytes);
                    length -= bytes;
                }
                return;
            }
            int total = 0;
            for (int bytes; (bytes = input.read(buffer)) >= 0;) {
                total += bytes;
                if (total > MAX_BYTES) throw new IOException("Choose a GIF or MP4 up to 128 MiB");
                output.write(buffer, 0, bytes);
            }
        }
    }
}
