package org.usbcamera.renolink;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Feeds synthetic colors through the production GPU shader and checks the rendered pixels. */
public final class ChromaGpuSmoke extends Instrumentation {
    private static final int WIDTH = 128;
    private static final int HEIGHT = 64;
    private static final int BACKDROP = 0xff142030;
    private static final int SHADED = 0xff468049;
    private final ArrayBlockingQueue<int[]> samples = new ArrayBlockingQueue<>(2);

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            verify();
            result.putString("stream", "\nReno chroma GPU checks passed.\n");
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError failure) {
            result.putString("stream", "\nReno chroma GPU check failed. " + failure + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void verify() throws Exception {
        HandlerThread outputThread = new HandlerThread("chroma-check-output");
        outputThread.start();
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<Surface> source = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();

        try (ImageReader sink = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 4);
             ChromaRenderer renderer = new ChromaRenderer(sink.getSurface(), WIDTH, HEIGHT, options(0, 0, 0, null),
                     reason -> { error.set(reason); ready.countDown(); })) {
            sink.setOnImageAvailableListener(reader -> {
                try (Image frame = reader.acquireNextImage()) {
                    if (frame != null) {
                        Image.Plane plane = frame.getPlanes()[0];
                        samples.offer(new int[]{pixel(plane, 6), pixel(plane, 27), pixel(plane, 65), pixel(plane, 95)});
                    }
                }
            }, new Handler(outputThread.getLooper()));
            renderer.start(input -> { source.set(input); ready.countDown(); });
            if (!ready.await(5, TimeUnit.SECONDS) || source.get() == null) {
                throw new AssertionError("GPU source unavailable " + error.get());
            }
            Surface camera = source.get();
            int[] original = draw(camera, renderer, options(0, 0, 0, null));
            near("zero intensity preserves green", original[0], Color.GREEN);
            near("untreated red foreground", original[3], Color.RED);

            int[] gentle = draw(camera, renderer, options(8, 0, 0, null));
            int[] strong = draw(camera, renderer, options(56, 0, 0, null));
            near("keyed green uses backdrop", strong[0], BACKDROP);
            near("high intensity removes shaded green", strong[1], BACKDROP);
            if (distance(gentle[1], BACKDROP) <= 16) throw new AssertionError("Intensity did not expand the key range");
            near("foreground stays red", strong[3], Color.RED);

            int[] cleaned = draw(camera, renderer, options(56, 100, 0, null));
            near("cleanup contracts the edge", cleaned[2], BACKDROP);
            near("cleanup preserves foreground interior", cleaned[3], Color.RED);

            int[] feathered = draw(camera, renderer, options(56, 0, 100, null));
            if (!(Color.red(feathered[2]) > Color.red(BACKDROP) + 12 && Color.red(feathered[2]) < 245)) {
                throw new AssertionError("Feather did not blend the edge " + Integer.toHexString(feathered[2]));
            }
            near("feather preserves foreground interior", feathered[3], Color.RED);

            Bitmap replacement = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
            replacement.eraseColor(Color.YELLOW);
            int[] photo = draw(camera, renderer, options(56, 0, 0, replacement));
            near("a photo fills keyed pixels", photo[0], Color.YELLOW);
        } finally {
            outputThread.quitSafely();
        }
    }

    private int[] draw(Surface camera, ChromaRenderer renderer, ChromaSettings settings) throws Exception {
        renderer.update(settings);
        Canvas canvas = camera.lockCanvas(null);
        try {
            canvas.drawColor(Color.RED);
            Paint paint = new Paint();
            paint.setColor(Color.GREEN);
            canvas.drawRect(0, 0, 64, HEIGHT, paint);
            paint.setColor(SHADED);
            canvas.drawRect(18, 0, 37, HEIGHT, paint);
        } finally {
            camera.unlockCanvasAndPost(canvas);
        }
        int[] frame = samples.poll(4, TimeUnit.SECONDS);
        if (frame == null) throw new AssertionError("The shader did not render a frame");
        return frame;
    }

    private static int pixel(Image.Plane plane, int x) {
        ByteBuffer bytes = plane.getBuffer();
        int offset = (HEIGHT / 2) * plane.getRowStride() + x * plane.getPixelStride();
        return Color.rgb(bytes.get(offset) & 0xff, bytes.get(offset + 1) & 0xff, bytes.get(offset + 2) & 0xff);
    }

    private static ChromaSettings options(int intensity, int cleanup, int feather, Bitmap image) {
        return new ChromaSettings(true, ChromaSettings.GREEN, intensity, cleanup, feather, BACKDROP, image);
    }

    private static void near(String label, int actual, int expected) {
        if (distance(actual, expected) > 12) {
            throw new AssertionError(label + " expected " + Integer.toHexString(expected) + " but got "
                    + Integer.toHexString(actual));
        }
    }

    private static int distance(int left, int right) {
        return Arrays.stream(new int[]{Math.abs(Color.red(left) - Color.red(right)),
                Math.abs(Color.green(left) - Color.green(right)), Math.abs(Color.blue(left) - Color.blue(right))}).max().orElse(0);
    }
}
