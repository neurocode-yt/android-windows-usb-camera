package org.usbcamera.renolink;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Movie;
import android.graphics.PorterDuff;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;

import java.io.IOException;

/** Feeds GIF frames or a muted looping MP4 to the saved backdrop texture. */
@SuppressWarnings("deprecation")
final class BackgroundLoop implements AutoCloseable {
    private final Handler compositor;
    private final Runnable failed;
    private final SurfaceTexture texture;
    private final Surface surface;
    private final float[] transform = new float[16];
    private MediaPlayer player;
    private HandlerThread gifThread;
    private Handler gifHandler;
    private volatile boolean closed;
    private boolean pending;
    private boolean ready;
    private int durationMs;
    private int positionMs;
    private long positionAt;
    private long nextPositionCheck;
    private long textureTime;

    BackgroundLoop(int textureName, Handler compositor, Runnable failed) {
        this.compositor = compositor;
        this.failed = failed;
        texture = new SurfaceTexture(textureName);
        surface = new Surface(texture);
        texture.setOnFrameAvailableListener(ignored -> pending = true, compositor);
    }

    void start(BackgroundMedia media) throws IOException {
        if (media.gif()) {
            texture.setDefaultBufferSize(media.width(), media.height());
            gifThread = new HandlerThread("reno-gif");
            gifThread.start();
            gifHandler = new Handler(gifThread.getLooper());
            gifHandler.post(() -> startGif(media));
            return;
        }
        player = new MediaPlayer();
        player.setDataSource(media.file().getAbsolutePath());
        player.setSurface(surface);
        player.setOnPreparedListener(prepared -> {
            if (closed) return;
            try {
                prepared.setVolume(0, 0);
                prepared.setLooping(true);
                if (media.openingFrame() != null) durationMs = prepared.getDuration();
                prepared.start();
            } catch (IllegalStateException error) {
                reportFailure();
            }
        });
        player.setOnErrorListener((device, what, detail) -> {
            reportFailure();
            return true;
        });
        player.prepareAsync();
    }

    private void startGif(BackgroundMedia media) {
        if (closed) return;
        try {
            Movie gif = BackgroundMedia.decodeGif(media.file());
            long started = SystemClock.uptimeMillis();
            int duration = gif.duration();
            new Runnable() {
                @Override public void run() {
                    if (closed) return;
                    if (duration > 0) gif.setTime((int) ((SystemClock.uptimeMillis() - started) % duration));
                    try {
                        drawGif(gif, media);
                        if (duration > 0 && !closed) gifHandler.postDelayed(this, 33);
                    } catch (RuntimeException error) {
                        reportFailure();
                    }
                }
            }.run();
        } catch (IOException | RuntimeException error) {
            reportFailure();
        }
    }

    private void drawGif(Movie gif, BackgroundMedia media) {
        Canvas canvas = surface.lockCanvas(null);
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
            canvas.scale(media.width() / (float) gif.width(), media.height() / (float) gif.height());
            gif.draw(canvas, 0, 0);
        } finally {
            surface.unlockCanvasAndPost(canvas);
        }
    }

    private void reportFailure() {
        compositor.post(() -> {
            if (!closed) failed.run();
        });
    }

    boolean sample() {
        if (pending) {
            pending = false;
            texture.updateTexImage();
            texture.getTransformMatrix(transform);
            long timestamp = texture.getTimestamp();
            if (timestamp < textureTime) nextPositionCheck = 0;
            textureTime = timestamp;
            ready = true;
        }
        return ready;
    }

    float[] transform() { return transform; }

    float dissolve() {
        if (durationMs <= 0) return 0;
        long now = SystemClock.uptimeMillis();
        if (now >= nextPositionCheck) {
            positionMs = player.getCurrentPosition();
            positionAt = now;
            int untilDissolve = durationMs - Math.min(400, durationMs / 4) - positionMs;
            nextPositionCheck = now + Math.max(32, Math.min(250, untilDissolve));
        }
        return dissolveAt(durationMs, positionMs + (int) (now - positionAt));
    }

    static float dissolveAt(int duration, int position) {
        int transition = Math.min(400, duration / 4);
        if (transition <= 0) return 0;
        float t = Math.max(0f, Math.min(1f, (position - (duration - transition)) / (float) transition));
        return t * t * (3 - 2 * t);
    }

    @Override public void close() {
        closed = true;
        if (player != null) player.release();
        if (gifThread != null) gifThread.quit();
        surface.release();
        texture.release();
    }
}
