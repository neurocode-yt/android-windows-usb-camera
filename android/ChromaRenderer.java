package org.usbcamera.renolink;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Draws the camera into the hardware encoder without moving its pixels through the CPU. */
final class ChromaRenderer implements AutoCloseable {
    private static final int RECORDABLE_ANDROID = 0x3142;
    private static final int EXTERNAL = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
    private static final int TEXTURE_2D = GLES20.GL_TEXTURE_2D;
    private static final String VERTEX = """
            attribute vec2 position;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(position, 0.0, 1.0);
                uv = position * 0.5 + 0.5;
            }
            """;
    private static final String FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying vec2 uv;
            uniform samplerExternalOES cameraImage;
            uniform sampler2D backgroundImage;
            uniform samplerExternalOES motionImage;
            uniform mat4 cameraMatrix;
            uniform vec4 outputRect;
            uniform vec4 sourceRect;
            uniform int rotation;
            uniform vec2 pixel;
            uniform vec3 keyColor;
            uniform vec3 backgroundColor;
            uniform vec2 backgroundScale;
            uniform vec2 motionScale;
            uniform mat4 motionMatrix;
            uniform float hasBackgroundImage;
            uniform float hasMotion;
            uniform float loopDissolve;
            uniform vec4 controls;
            uniform vec4 effects;

            vec3 cameraAt(vec2 p) {
                vec2 topLeft = vec2(p.x, 1.0 - p.y);
                vec2 point = sourceRect.xy + clamp((topLeft - outputRect.xy) / outputRect.zw, 0.0, 1.0) * sourceRect.zw;
                if (effects.x > 0.5) point.x = 1.0 - point.x;
                if (rotation == 1) point = vec2(point.y, 1.0 - point.x);
                else if (rotation == 2) point = 1.0 - point;
                else if (rotation == 3) point = vec2(1.0 - point.y, point.x);
                vec2 sampleUv = (cameraMatrix * vec4(point.x, 1.0 - point.y, 0.0, 1.0)).xy;
                return texture2D(cameraImage, sampleUv).rgb;
            }
            vec3 grade(vec3 color) {
                if (effects.w != 0.0) color = clamp(color * exp2(effects.w), 0.0, 1.0);
                if (effects.y <= 0.0 || effects.z < 0.5) return color;
                float luma = dot(color, vec3(0.2126, 0.7152, 0.0722));
                if (effects.z > 1.5 && effects.z < 2.5) {
                    vec3 soft = 0.5 + (mix(vec3(luma), color, 0.86) - 0.5) * 0.82;
                    return mix(color, soft, effects.y);
                }
                if (effects.z > 2.5) {
                    vec3 tint = effects.z < 3.5 ? vec3(1.14, 1.025, 0.89) : vec3(0.90, 1.008, 1.15);
                    return clamp(color * mix(vec3(1.0), tint, effects.y), 0.0, 1.0);
                }
                float spread = max(max(color.r, color.g), color.b) - min(min(color.r, color.g), color.b);
                float saturation = 1.0 + effects.y * mix(0.44, 0.22, spread);
                vec3 saturated = mix(vec3(luma), color, saturation);
                return clamp(0.5 + (saturated - 0.5) * (1.0 + 0.12 * effects.y), 0.0, 1.0);
            }
            vec2 chroma(vec3 c) {
                return vec2(dot(c, vec3(-0.169, -0.331, 0.5)), dot(c, vec3(0.5, -0.419, -0.081)));
            }
            float matte(vec3 c, vec2 key, float threshold, float transition) {
                vec2 v = chroma(c);
                // Accept darker and brighter shades of the key while keeping neutral areas opaque.
                float shade = clamp(dot(v, key) / max(dot(key, key), 0.001), 0.48, 1.40);
                float difference = length(v - key * shade);
                return smoothstep(max(0.0, threshold - transition * 0.5), threshold + transition * 0.5, difference);
            }
            void main() {
                vec2 position = vec2(uv.x, 1.0 - uv.y);
                if (any(lessThan(position, outputRect.xy)) || any(greaterThan(position, outputRect.xy + outputRect.zw))) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                vec3 foreground = cameraAt(uv);
                if (controls.x < 0.5 || controls.y <= 0.0) {
                    gl_FragColor = vec4(grade(foreground), 1.0);
                    return;
                }
                vec2 key = chroma(keyColor);
                float threshold = mix(0.014, 0.31, controls.y);
                float transition = mix(0.006, 0.116, controls.w);
                float center = matte(foreground, key, threshold, transition);
                float alpha = center;
                if (controls.z > 0.0 && center > 0.0) {
                    vec2 r = pixel * mix(0.35, 6.0, controls.z);
                    float nearest = min(min(
                        matte(cameraAt(uv - vec2(r.x, 0.0)), key, threshold, transition),
                        matte(cameraAt(uv + vec2(r.x, 0.0)), key, threshold, transition)), min(
                        matte(cameraAt(uv - vec2(0.0, r.y)), key, threshold, transition),
                        matte(cameraAt(uv + vec2(0.0, r.y)), key, threshold, transition)));
                    alpha = mix(center, min(center, nearest), min(1.0, controls.z * 2.0));
                }
                if (controls.w > 0.0) {
                    vec2 r = pixel * mix(0.35, 4.0, controls.w);
                    float average = (matte(cameraAt(uv - vec2(r.x, 0.0)), key, threshold, transition)
                        + matte(cameraAt(uv + vec2(r.x, 0.0)), key, threshold, transition)
                        + matte(cameraAt(uv - vec2(0.0, r.y)), key, threshold, transition)
                        + matte(cameraAt(uv + vec2(0.0, r.y)), key, threshold, transition)) * 0.25;
                    alpha = clamp(alpha + (average - center) * controls.w * 0.6, 0.0, 1.0);
                }
                vec3 backdrop = backgroundColor;
                if (hasMotion > 0.5) {
                    vec2 point = vec2(0.5) + (uv - vec2(0.5)) * motionScale;
                    vec4 frame = texture2D(motionImage, (motionMatrix * vec4(point, 0.0, 1.0)).xy);
                    if (loopDissolve > 0.0) {
                        vec4 opening = texture2D(backgroundImage, vec2(point.x, 1.0 - point.y));
                        frame = mix(frame, opening, loopDissolve);
                    }
                    backdrop = frame.rgb + (1.0 - frame.a) * backdrop;
                } else if (hasBackgroundImage > 0.5) {
                    vec2 photoUv = vec2(0.5) + (vec2(uv.x, 1.0 - uv.y) - vec2(0.5)) * backgroundScale;
                    vec4 photo = texture2D(backgroundImage, photoUv);
                    backdrop = photo.rgb + (1.0 - photo.a) * backdrop;
                }
                gl_FragColor = vec4(mix(backdrop, grade(foreground), alpha), 1.0);
            }
            """;

    private final int width;
    private final int height;
    private final int sourceWidth;
    private final int sourceHeight;
    private final Framing.Shape shape;
    private final Surface output;
    private final Consumer<String> failed;
    private final HandlerThread thread = new HandlerThread("reno-chroma");
    private final AtomicBoolean closed = new AtomicBoolean();
    private final int[] textures = new int[2];
    private final float[] transform = new float[16];
    private final float[] sensorTransform = new float[16];
    private final FloatBuffer quad = ByteBuffer.allocateDirect(8 * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private volatile ChromaSettings settings;
    private volatile VideoEffects effects = VideoEffects.OFF;
    private volatile Framing framing;
    private Handler handler;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture cameraTexture;
    private Surface cameraSurface;
    private int program;
    private int matrixLocation;
    private int outputRectLocation;
    private int sourceRectLocation;
    private int rotationLocation;
    private int keyLocation;
    private int backgroundLocation;
    private int backgroundScaleLocation;
    private int hasImageLocation;
    private int motionSamplerLocation;
    private int hasMotionLocation;
    private int loopDissolveLocation;
    private int motionScaleLocation;
    private int motionMatrixLocation;
    private int controlsLocation;
    private int effectsLocation;
    private ChromaSettings applied;
    private VideoEffects appliedEffects;
    private Framing positioned;
    private Bitmap uploadedImage;
    private int producerTurns = -1;
    private IntConsumer orientationChanged;
    private Consumer<BackgroundMedia> backgroundFailed = media -> { };
    private BackgroundMedia activeMedia;
    private BackgroundLoop backgroundLoop;
    private final int[] motionTexture = new int[1];

    ChromaRenderer(Surface output, int width, int height, int sourceWidth, int sourceHeight, Framing.Shape shape,
                   ChromaSettings settings, Framing framing, Consumer<String> failed) {
        this.output = output;
        this.width = width;
        this.height = height;
        this.sourceWidth = sourceWidth;
        this.sourceHeight = sourceHeight;
        this.shape = shape;
        this.settings = settings;
        this.framing = framing;
        this.failed = failed;
        quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
    }

    void start(Consumer<Surface> ready) {
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> {
            if (closed.get()) return;
            try {
                setup();
                cameraTexture.setOnFrameAvailableListener(texture -> draw(), handler);
                ready.accept(cameraSurface);
            } catch (RuntimeException error) {
                fail(error);
            }
        });
    }

    void update(ChromaSettings value) { settings = value; }

    void update(Framing value) { framing = value; }

    void update(VideoEffects value) { effects = value; }

    void onCameraOrientation(IntConsumer callback) { orientationChanged = callback; }
    void onBackgroundError(Consumer<BackgroundMedia> callback) { backgroundFailed = callback; }

    private void setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        require(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, null, 0, null, 0), "initialize EGL");
        require(EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API), "select OpenGL ES");
        int[] attributes = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
        EGLConfig[] candidates = new EGLConfig[1];
        int[] count = new int[1];
        require(EGL14.eglChooseConfig(display, attributes, 0, candidates, 0, 1, count, 0) && count[0] > 0,
                "find encoder EGL format");
        context = EGL14.eglCreateContext(display, candidates[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        require(context != EGL14.EGL_NO_CONTEXT, "create GL context");
        surface = EGL14.eglCreateWindowSurface(display, candidates[0], output, new int[]{EGL14.EGL_NONE}, 0);
        require(surface != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, surface, surface, context),
                "connect GL to the encoder");
        program = linkProgram();
        GLES20.glUseProgram(program);
        GLES20.glViewport(0, 0, width, height);
        int position = GLES20.glGetAttribLocation(program, "position");
        GLES20.glEnableVertexAttribArray(position);
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, quad);
        matrixLocation = uniform("cameraMatrix");
        outputRectLocation = uniform("outputRect");
        sourceRectLocation = uniform("sourceRect");
        rotationLocation = uniform("rotation");
        keyLocation = uniform("keyColor");
        backgroundLocation = uniform("backgroundColor");
        backgroundScaleLocation = uniform("backgroundScale");
        hasImageLocation = uniform("hasBackgroundImage");
        motionSamplerLocation = uniform("motionImage");
        hasMotionLocation = uniform("hasMotion");
        loopDissolveLocation = uniform("loopDissolve");
        motionScaleLocation = uniform("motionScale");
        motionMatrixLocation = uniform("motionMatrix");
        controlsLocation = uniform("controls");
        effectsLocation = uniform("effects");
        GLES20.glUniform2f(uniform("pixel"), 1f / width, 1f / height);
        GLES20.glUniform1i(uniform("cameraImage"), 0);
        GLES20.glUniform1i(uniform("backgroundImage"), 1);
        GLES20.glUniform1i(motionSamplerLocation, 0);
        GLES20.glGenTextures(2, textures, 0);
        bindTexture(0, EXTERNAL, textures[0]);
        cameraTexture = new SurfaceTexture(textures[0]);
        cameraTexture.setDefaultBufferSize(sourceWidth, sourceHeight);
        cameraSurface = new Surface(cameraTexture);
        bindTexture(1, TEXTURE_2D, textures[1]);
        // A complete texture is required even when the shader uses a solid background.
        GLES20.glTexImage2D(TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(4));
    }

    private static void bindTexture(int unit, int target, int texture) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
        GLES20.glBindTexture(target, texture);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private void draw() {
        if (closed.get()) return;
        try {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            cameraTexture.updateTexImage();
            cameraTexture.getTransformMatrix(transform);
            sensorCoordinates(transform, sensorTransform);
            int orientation = naturalTurns(transform);
            if (orientation != producerTurns) {
                producerTurns = orientation;
                Log.i("RenoUsbCamera", "Camera texture orientation: " + orientation * 90 + "°");
                if (orientationChanged != null) orientationChanged.accept(orientation);
            }
            GLES20.glUniformMatrix4fv(matrixLocation, 1, false, sensorTransform, 0);
            Framing next = framing;
            if (next != positioned) {
                position(next);
                positioned = next;
            }
            ChromaSettings value = settings;
            if (value != applied) {
                apply(value);
                applied = value;
            }
            sampleMotion();
            VideoEffects current = effects;
            if (current != appliedEffects) {
                GLES20.glUniform4f(effectsLocation, current.mirrored() ? 1 : 0, current.vivid() / 100f,
                        current.look(), (current.exposure() - 50) / 50f);
                appliedEffects = current;
            }
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            require(EGLExt.eglPresentationTimeANDROID(display, surface, cameraTexture.getTimestamp())
                    && EGL14.eglSwapBuffers(display, surface), "submit chroma frame");
        } catch (RuntimeException error) {
            fail(error);
        }
    }

    // SurfaceTexture includes the producer's rotation and mirroring. Keep the crop in
    // buffer coordinates and the GL/image vertical flip. Framing then rotates the sensor once.
    static void sensorCoordinates(float[] texture, float[] result) {
        float xx = texture[0], xy = texture[4];
        float yx = texture[1], yy = texture[5];
        result[0] = Math.abs(xx) + Math.abs(xy);
        result[5] = -(Math.abs(yx) + Math.abs(yy));
        result[10] = 1;
        result[12] = texture[12] + Math.min(0, xx) + Math.min(0, xy);
        result[13] = texture[13] + Math.max(0, yx) + Math.max(0, yy);
        result[15] = 1;
    }

    // The input's vertical axis is unaffected by the producer's horizontal mirror.
    static int naturalTurns(float[] texture) {
        if (Math.abs(texture[4]) > Math.abs(texture[5])) return texture[4] < 0 ? 1 : 3;
        return texture[5] < 0 ? 0 : 2;
    }

    private void position(Framing value) {
        Framing.Rect canvas = new Framing.Rect(0, 0, width, height);
        if ((shape == Framing.Shape.SQUARE || value.cropped()) && !value.editing()) {
            Framing.Rect source = value.fit(canvas, sourceWidth, sourceHeight);
            Framing.Rect crop = value.crop(source);
            float side = Math.min(width, height);
            GLES20.glUniform4f(outputRectLocation, (width - side) / (2 * width), (height - side) / (2 * height),
                    side / width, side / height);
            GLES20.glUniform4f(sourceRectLocation, (crop.left() - source.left()) / source.width(),
                    (crop.top() - source.top()) / source.height(), crop.width() / source.width(),
                    crop.height() / source.height());
        } else if (shape == Framing.Shape.PORTRAIT && value.automatic() && !value.editing()) {
            Framing.Rect source = value.fit(canvas, sourceWidth, sourceHeight);
            float scale = Math.max(width / source.width(), height / source.height());
            float visibleWidth = width / (source.width() * scale), visibleHeight = height / (source.height() * scale);
            GLES20.glUniform4f(outputRectLocation, 0, 0, 1, 1);
            GLES20.glUniform4f(sourceRectLocation, (1 - visibleWidth) / 2, (1 - visibleHeight) / 2,
                    visibleWidth, visibleHeight);
        } else {
            Framing.Rect fit = value.fit(canvas, sourceWidth, sourceHeight);
            GLES20.glUniform4f(outputRectLocation, fit.left() / width, fit.top() / height, fit.width() / width,
                    fit.height() / height);
            GLES20.glUniform4f(sourceRectLocation, 0, 0, 1, 1);
        }
        GLES20.glUniform1i(rotationLocation, value.quarterTurns());
    }

    private void apply(ChromaSettings value) {
        color(keyLocation, value.keyColor());
        color(backgroundLocation, value.backgroundColor());
        BackgroundMedia media = value.enabled() ? value.backgroundMotion() : null;
        if (media != activeMedia) openMotion(media);
        GLES20.glUniform4f(controlsLocation, value.enabled() ? 1 : 0, value.intensity() / 100f,
                value.cleanup() / 100f, value.feather() / 100f);
        Bitmap photo = value.backgroundImage();
        GLES20.glUniform1f(hasImageLocation, photo == null ? 0 : 1);
        if (media != null) photo = media.openingFrame();
        if (photo != null && photo != uploadedImage) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLUtils.texImage2D(TEXTURE_2D, 0, photo, 0);
            int error = GLES20.glGetError();
            if (error != GLES20.GL_NO_ERROR) throw new IllegalStateException("Background image GL error " + error);
            float relativeAspect = (photo.getWidth() / (float) photo.getHeight()) / (width / (float) height);
            GLES20.glUniform2f(backgroundScaleLocation, Math.min(1, 1 / relativeAspect), Math.min(1, relativeAspect));
        }
        uploadedImage = photo;
    }

    private void openMotion(BackgroundMedia media) {
        releaseMotion();
        activeMedia = media;
        if (media == null) return;
        try {
            GLES20.glGenTextures(1, motionTexture, 0);
            bindTexture(2, EXTERNAL, motionTexture[0]);
            backgroundLoop = new BackgroundLoop(motionTexture[0], handler, () -> motionError(media));
            backgroundLoop.start(media);
            float relativeAspect = (media.width() / (float) media.height()) / (width / (float) height);
            GLES20.glUniform2f(motionScaleLocation, Math.min(1, 1 / relativeAspect), Math.min(1, relativeAspect));
            GLES20.glUniform1i(motionSamplerLocation, 2);
        } catch (IOException | RuntimeException error) {
            motionError(media);
        }
    }

    private void sampleMotion() {
        if (backgroundLoop == null) return;
        try {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
            if (backgroundLoop.sample()) {
                GLES20.glUniform1f(hasMotionLocation, 1);
                GLES20.glUniformMatrix4fv(motionMatrixLocation, 1, false, backgroundLoop.transform(), 0);
                GLES20.glUniform1f(loopDissolveLocation, backgroundLoop.dissolve());
            }
        } catch (RuntimeException error) {
            motionError(activeMedia);
        }
    }

    private void motionError(BackgroundMedia media) {
        if (activeMedia != media) return;
        releaseMotion();
        backgroundFailed.accept(media);
    }

    private void releaseMotion() {
        if (backgroundLoop != null) {
            backgroundLoop.close();
            backgroundLoop = null;
        }
        if (motionTexture[0] != 0) {
            GLES20.glDeleteTextures(1, motionTexture, 0);
            motionTexture[0] = 0;
        }
        if (program != 0) {
            GLES20.glUniform1i(motionSamplerLocation, 0);
            GLES20.glUniform1f(hasMotionLocation, 0);
            GLES20.glUniform1f(loopDissolveLocation, 0);
        }
    }

    private int uniform(String name) { return GLES20.glGetUniformLocation(program, name); }

    private static void color(int location, int value) {
        GLES20.glUniform3f(location, Color.red(value) / 255f, Color.green(value) / 255f, Color.blue(value) / 255f);
    }

    private static int linkProgram() {
        int program = GLES20.glCreateProgram();
        int vertex = 0;
        int fragment = 0;
        try {
            vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX);
            fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
            GLES20.glAttachShader(program, vertex);
            GLES20.glAttachShader(program, fragment);
            GLES20.glLinkProgram(program);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(program));
            return program;
        } catch (RuntimeException error) {
            GLES20.glDeleteProgram(program);
            throw error;
        } finally {
            if (vertex != 0) GLES20.glDeleteShader(vertex);
            if (fragment != 0) GLES20.glDeleteShader(fragment);
        }
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] != 0) return shader;
        String error = GLES20.glGetShaderInfoLog(shader);
        GLES20.glDeleteShader(shader);
        throw new IllegalStateException(error);
    }

    private static void require(boolean result, String operation) {
        if (!result) throw new IllegalStateException("Could not " + operation + " (EGL " + EGL14.eglGetError() + ")");
    }

    private void fail(RuntimeException error) {
        if (closed.compareAndSet(false, true)) {
            release();
            failed.accept("Green screen stopped. " + error.getMessage());
        }
    }

    @Override public void close() {
        if (closed.compareAndSet(false, true) && handler != null) handler.post(this::release);
    }

    private void release() {
        releaseMotion();
        if (cameraSurface != null) cameraSurface.release();
        if (cameraTexture != null) cameraTexture.release();
        if (surface != EGL14.EGL_NO_SURFACE && context != EGL14.EGL_NO_CONTEXT) {
            GLES20.glDeleteTextures(2, textures, 0);
            if (program != 0) GLES20.glDeleteProgram(program);
        }
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(display);
        }
        thread.quitSafely();
    }
}
