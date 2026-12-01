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
import android.os.SystemClock;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;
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
            verifySensorCoordinates();
            verify();
            verifyFraming(Framing.Shape.SQUARE);
            verifyFraming(Framing.Shape.PORTRAIT);
            result.putString("stream", "\nReno chroma GPU checks passed.\n");
            finish(Activity.RESULT_OK, result);
        } catch (Exception | AssertionError failure) {
            result.putString("stream", "\nReno chroma GPU check failed. " + failure + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private static void verifySensorCoordinates() {
        // The same non-square crop appears on a regular producer, a rotated camera and
        // a rotated, mirrored front camera. Framing must receive the same sensor coordinates.
        float[][] transforms = {
                { .8f, 0, 0, 0, 0, -.6f, 0, 0, 0, 0, 1, 0, .1f, .8f, 0, 1 },
                { 0, .6f, 0, 0, .8f, 0, 0, 0, 0, 0, 1, 0, .1f, .2f, 0, 1 },
                { 0, -.6f, 0, 0, .8f, 0, 0, 0, 0, 0, 1, 0, .1f, .8f, 0, 1 },
                { 0, .6f, 0, 0, -.8f, 0, 0, 0, 0, 0, 1, 0, .9f, .2f, 0, 1 }
        };
        for (float[] texture : transforms) {
            float[] result = new float[16];
            ChromaRenderer.sensorCoordinates(texture, result);
            for (int i = 0; i < result.length; i++) {
                if (Math.abs(transforms[0][i] - result[i]) > .0001f) {
                    throw new AssertionError("Camera buffer crop changed at matrix element " + i);
                }
            }
        }
        int[] angles = {0, 3, 3, 1};
        for (int i = 0; i < angles.length; i++) {
            if (ChromaRenderer.naturalTurns(transforms[i]) != angles[i]) {
                throw new AssertionError("Texture orientation changed under mirroring");
            }
        }
    }

    private void verify() throws Exception {
        HandlerThread outputThread = new HandlerThread("chroma-check-output");
        outputThread.start();
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<Surface> source = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();

        try (ImageReader sink = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 4);
             ChromaRenderer renderer = new ChromaRenderer(sink.getSurface(), WIDTH, HEIGHT, WIDTH, HEIGHT,
                     Framing.Shape.LANDSCAPE, options(0, 0, 0, null), Framing.DEFAULT,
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

            renderer.update(new VideoEffects(true, 0));
            int[] mirrored = draw(camera, renderer, options(0, 0, 0, null));
            near("mirror moves the red stripe to the left", mirrored[0], Color.RED);
            near("mirror moves the shaded stripe to the right", mirrored[3], SHADED);

            renderer.update(new VideoEffects(false, 50));
            int[] halfVivid = draw(camera, renderer, options(0, 0, 0, null));
            renderer.update(new VideoEffects(false, 100));
            int[] fullVivid = draw(camera, renderer, options(0, 0, 0, null));
            if (greenContrast(halfVivid[1]) <= greenContrast(original[1])
                    || greenContrast(fullVivid[1]) <= greenContrast(halfVivid[1])) {
                throw new AssertionError("Vivid strength did not increase saturation progressively");
            }
            int[] vividKeyed = draw(camera, renderer, options(56, 0, 0, null));
            near("vivid leaves the replacement background and keying intact", vividKeyed[1], BACKDROP);
            renderer.update(new VideoEffects(false, 100, 3, 50));
            int warm = draw(camera, renderer, options(0, 0, 0, null))[1];
            renderer.update(new VideoEffects(false, 100, 4, 50));
            int cool = draw(camera, renderer, options(0, 0, 0, null))[1];
            if (Color.red(warm) <= Color.red(cool) || Color.blue(cool) <= Color.blue(warm)) {
                throw new AssertionError("Warm and Cool did not bias opposite color channels");
            }
            renderer.update(new VideoEffects(false, 0, 0, 70));
            int brighter = draw(camera, renderer, options(0, 0, 0, null))[1];
            if (Color.green(brighter) <= Color.green(original[1])) {
                throw new AssertionError("Exposure did not brighten Original");
            }
            renderer.update(VideoEffects.OFF);

            int[] gentle = draw(camera, renderer, options(8, 0, 0, null));
            int[] strong = draw(camera, renderer, options(56, 0, 0, null));
            near("keyed green uses backdrop", strong[0], BACKDROP);
            near("high intensity removes shaded green", strong[1], BACKDROP);
            if (distance(gentle[1], BACKDROP) <= 16) throw new AssertionError("Intensity did not expand the key range");
            near("foreground stays red", strong[3], Color.RED);

            ChromaSettings solidGreen = new ChromaSettings(true, ChromaSettings.GREEN, 56, 0, 0,
                    ChromaSettings.SOLID_GREEN_BACKGROUND, null);
            int[] greenBackdrop = draw(camera, renderer, solidGreen);
            near("uneven green becomes a uniform solid green", greenBackdrop[1], Color.GREEN);
            near("solid green keeps the subject", greenBackdrop[3], Color.RED);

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
            verifyGif(camera, renderer);
            verifyDissolve(camera, renderer);
        } finally {
            outputThread.quitSafely();
        }
    }

    private void verifyDissolve(Surface camera, ChromaRenderer renderer) throws Exception {
        File file = File.createTempFile("reno-test-transition", ".mp4", getTargetContext().getCacheDir());
        try {
            try (InputStream input = getTargetContext().getAssets().open("loop-dissolve.mp4");
                 FileOutputStream output = new FileOutputStream(file)) {
                input.transferTo(output);
            }
            BackgroundMedia media = BackgroundMedia.inspect(file);
            if (media.openingFrame() == null) throw new AssertionError("Could not read the MP4 opening frame");
            ChromaSettings loop = new ChromaSettings(true, ChromaSettings.GREEN, 56, 0, 0, BACKDROP, null, media);
            boolean blueSeen = false;
            int blends = 0, transitions = 0;
            long deadline = SystemClock.uptimeMillis() + 5400;
            while (SystemClock.uptimeMillis() < deadline && transitions < 2) {
                int color = draw(camera, renderer, loop)[0];
                int red = Color.red(color), blue = Color.blue(color);
                if (red < 45 && blue > 170) blueSeen = true;
                if (blueSeen && red > 50 && blue > 50) blends++;
                if (blueSeen && red > 170 && blue < 45) {
                    if (blends < 2) throw new AssertionError("MP4 loop cut without a dissolve");
                    transitions++;
                    blueSeen = false;
                    blends = 0;
                }
                Thread.sleep(32);
            }
            if (transitions < 2) throw new AssertionError("Could not verify repeated MP4 transitions");
            draw(camera, renderer, options(56, 0, 0, null));
        } finally {
            file.delete();
        }
    }

    private void verifyGif(Surface camera, ChromaRenderer renderer) throws Exception {
        // A 16x16 red/blue GIF with an encoded repeat count of one.
        byte[] fixture = Base64.getDecoder().decode(
                "R0lGODlhEAAQAIEAAP8AAAAAAAAAAAAAACH/C05FVFNDQVBFMi4wAwEBAAAh+QQADgAAACwAAAAAEAAQAAAIHQABCBxIsKDBgwgTKlzIsKHDhxAjSpxIsaLFgQEBACH5BAEOAAEALAAAAAAQABAAgQAA/wAAAAAAAAAAAAgdAAEIHEiwoMGDCBMqXMiwocOHECNKnEixosWBAQEAOw==");
        File file = File.createTempFile("reno-test-loop", ".gif", getTargetContext().getCacheDir());
        try {
            try (FileOutputStream stream = new FileOutputStream(file)) { stream.write(fixture); }
            ChromaSettings loop = new ChromaSettings(true, ChromaSettings.GREEN, 56, 0, 0, BACKDROP, null,
                    BackgroundMedia.inspect(file));
            int last = 0;
            int changes = 0;
            long deadline = SystemClock.uptimeMillis() + 1800;
            while (SystemClock.uptimeMillis() < deadline && changes < 5) {
                int color = draw(camera, renderer, loop)[0];
                if ((distance(color, Color.RED) < 16 || distance(color, Color.BLUE) < 16)
                        && (last == 0 || distance(color, last) > 60)) {
                    last = color;
                    changes++;
                }
                Thread.sleep(30);
            }
            if (changes < 5) throw new AssertionError("GIF advance or looping failed. Changes: " + changes);
            draw(camera, renderer, options(56, 0, 0, null));
        } finally {
            file.delete();
        }
    }

    private static int greenContrast(int pixel) {
        return Color.green(pixel) - Math.min(Color.red(pixel), Color.blue(pixel));
    }

    private void verifyFraming(Framing.Shape shape) throws Exception {
        boolean square = shape == Framing.Shape.SQUARE;
        int width = square ? 96 : 90;
        int height = square ? 96 : 160;
        HandlerThread outputThread = new HandlerThread("framing-check-output");
        outputThread.start();
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<Surface> source = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        try (ImageReader sink = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4);
             ChromaRenderer renderer = new ChromaRenderer(sink.getSurface(), width, height, 160, 90, shape,
                     options(0, 0, 0, null), Framing.DEFAULT, reason -> { error.set(reason); ready.countDown(); })) {
            sink.setOnImageAvailableListener(reader -> {
                try (Image image = reader.acquireNextImage()) {
                    if (image != null) {
                        Image.Plane plane = image.getPlanes()[0];
                        int left = square ? 30 : 3, right = width - left;
                        samples.offer(new int[]{pixel(plane, 10, 48), pixel(plane, left, 3), pixel(plane, right, 3),
                                pixel(plane, left, height - 4), pixel(plane, right, height - 4)});
                    }
                }
            }, new Handler(outputThread.getLooper()));
            renderer.start(input -> { source.set(input); ready.countDown(); });
            if (!ready.await(5, TimeUnit.SECONDS) || source.get() == null) {
                throw new AssertionError("Framing shader unavailable " + error.get());
            }
            Framing upright = new Framing(1, square, .5f, .5f, 1);
            int[] portrait = drawQuadrants(source.get(), renderer, upright);
            near("clockwise top left", portrait[1], Color.BLUE);
            near("clockwise top right", portrait[2], Color.GREEN);
            near("clockwise bottom left", portrait[3], Color.WHITE);
            near("clockwise bottom right", portrait[4], Color.RED);

            if (square) {
                near("rotated view fits the source into a square", portrait[0], Color.BLACK);
                int[] cropped = drawQuadrants(source.get(), renderer, new Framing(0, false, .22f, .25f, .35f));
                for (int color : cropped) near("off-center square fills the output", color, Color.GREEN);
            } else {
                int[] sideways = drawQuadrants(source.get(), renderer, upright.rotate(1));
                for (int i = 1; i < 5; i++) near("landscape fits inside portrait", sideways[i], Color.BLACK);
                int[] flipped = drawQuadrants(source.get(), renderer, upright.rotate(1).rotate(1));
                near("portrait turn preserves top left", flipped[1], Color.RED);
                near("portrait turn preserves top right", flipped[2], Color.WHITE);
                near("portrait turn preserves bottom left", flipped[3], Color.GREEN);
                near("portrait turn preserves bottom right", flipped[4], Color.BLUE);
                int[] autoPortrait = drawQuadrants(source.get(), renderer, new Framing(0, false, .5f, .5f, 1, false, true));
                near("upright landscape source fills portrait without turning", autoPortrait[1], Color.GREEN);
                near("upright portrait has a top right corner", autoPortrait[2], Color.RED);
                near("upright portrait has a bottom left corner", autoPortrait[3], Color.BLUE);
                near("upright portrait has a bottom right corner", autoPortrait[4], Color.WHITE);
                int[] squareInPortrait = drawQuadrants(source.get(), renderer, new Framing(0, false, .22f, .25f, .35f, true, false));
                near("manual square fills the middle of portrait", squareInPortrait[0], Color.GREEN);
                for (int i = 1; i < 5; i++) near("manual square is centered in portrait", squareInPortrait[i], Color.BLACK);
            }
        } finally {
            outputThread.quitSafely();
        }
    }

    private int[] drawQuadrants(Surface camera, ChromaRenderer renderer, Framing framing) throws Exception {
        renderer.update(framing);
        Canvas canvas = camera.lockCanvas(null);
        try {
            Paint paint = new Paint();
            canvas.drawColor(Color.WHITE);
            paint.setColor(Color.GREEN);
            canvas.drawRect(0, 0, 80, 45, paint);
            paint.setColor(Color.RED);
            canvas.drawRect(80, 0, 160, 45, paint);
            paint.setColor(Color.BLUE);
            canvas.drawRect(0, 45, 80, 90, paint);
        } finally {
            camera.unlockCanvasAndPost(canvas);
        }
        int[] frame = samples.poll(4, TimeUnit.SECONDS);
        if (frame == null) throw new AssertionError("The framing shader did not render a frame");
        return frame;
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
        return pixel(plane, x, HEIGHT / 2);
    }

    private static int pixel(Image.Plane plane, int x, int y) {
        ByteBuffer bytes = plane.getBuffer();
        int offset = y * plane.getRowStride() + x * plane.getPixelStride();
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
