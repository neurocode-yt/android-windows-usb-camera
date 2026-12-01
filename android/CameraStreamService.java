package org.usbcamera.renolink;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Bundle;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.util.AtomicFile;
import android.util.Range;
import android.view.Surface;
import android.view.OrientationEventListener;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CameraStreamService extends Service {
    private static final String TAG = "RenoUsbCamera";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_HEVC;
    private static final String CHANNEL = "usb-camera";
    private static final String STOP = "org.usbcamera.renolink.STOP";
    private static final int NOTIFICATION_ID = 1;
    private static final int FRAMING = 1;
    private static final int PHONE_SLEEP = 2;
    private static final int PHONE_PREVIEW = 3;
    private static final int MIRROR = 4;
    private static final int VIVID = 5;
    private static final int PHOTO_UPLOAD = 12, PREVIEW_SETTING = 13, LOOK = 14, EXPOSURE = 15, PHOTO_ERROR = 16;
    private static final int MOTION_UPLOAD = 17;
    private static final int MAX_PHOTO_BYTES = 12 * 1024 * 1024;
    private static final long CONTROL = -1L;

    private final HandlerThread worker = new HandlerThread("reno-camera");
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final IBinder binder = new LocalBinder();
    private final ExecutorService photoWorker = Executors.newSingleThreadExecutor();
    private volatile CaptureProfile profile = CaptureProfile.NATIVE;
    private Framing.Shape shape = Framing.Shape.LANDSCAPE;
    private int width;
    private int height;
    private volatile ChromaSettings chroma = ChromaSettings.DEFAULT;
    private String initialChroma;
    private Bitmap savedPhoto;
    private AtomicFile photoFile;
    private File motionFile;
    private BackgroundMedia savedMotion;
    private volatile int backgroundRequest;
    private volatile boolean phonePreview = true;
    private volatile VideoEffects effects = VideoEffects.OFF;
    private PhonePreview preview;
    private volatile ChromaRenderer renderer;
    private Handler handler;
    private volatile LocalServerSocket server;
    private volatile LocalSocket connection;
    private CameraDevice camera;
    private boolean supportsUnrotatedCapture;
    private boolean rearCamera;
    private int naturalSensorAngle;
    private int producerAngle = -1;
    private int deviceAngle;
    private OrientationEventListener orientationListener;
    private CameraCaptureSession session;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private DataOutputStream output;
    private byte[] payload = new byte[256 * 1024];
    private byte[] codecConfig;
    private boolean sentConfig;
    private PowerManager.WakeLock wakeLock;
    private boolean started;
    private boolean foreground;
    private volatile boolean live;
    private volatile Framing framing = Framing.DEFAULT;
    private volatile String message = "Waiting for Windows…";
    private Listener listener;

    interface Listener {
        void changed(String message, boolean live, Framing framing);
    }

    final class LocalBinder extends Binder {
        CameraStreamService service() { return CameraStreamService.this; }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        worker.start();
        handler = new Handler(worker.getLooper());
    }

    @Override
    public IBinder onBind(Intent intent) { return binder; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            requestStop();
            return START_NOT_STICKY;
        }
        if (started) return START_NOT_STICKY;
        String token = intent.getStringExtra("channel");
        if (token == null || !token.matches("[0-9a-f]{32}")) {
            requestStop();
            return START_NOT_STICKY;
        }
        started = true;
        profile = CaptureProfile.fromWire(intent.getStringExtra("profile"));
        rearCamera = "rear".equals(intent.getStringExtra("lens"));
        initialChroma = intent.getStringExtra("chroma");
        phonePreview = intent.getBooleanExtra("phone_preview", true);
        photoFile = new AtomicFile(new File(getFilesDir(), "settings-background.png"));
        motionFile = new File(getFilesDir(), "settings-background-loop");
        shape = canFrame() ? Framing.Shape.fromWire(intent.getStringExtra("shape")) : Framing.Shape.LANDSCAPE;
        width = shape.width(profile);
        height = shape.height(profile);
        framing = canFrame() ? Framing.unpack(intent.getIntExtra("framing", Framing.DEFAULT.pack())).edit(false)
                : Framing.DEFAULT;
        if (canFrame()) {
            effects = new VideoEffects(intent.getBooleanExtra("mirror", false), intent.getIntExtra("vivid", 0),
                    intent.getIntExtra("look", 0), intent.getIntExtra("exposure", 50));
        }
        preview = new PhonePreview(width, height, this::onPreviewRendered);
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            foreground = true;
            wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RenoUsbCamera:stream");
            wakeLock.acquire();
            handler.post(() -> start(token));
        } catch (RuntimeException error) {
            handler.post(() -> close(error.toString()));
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "USB camera", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, CameraActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, CameraStreamService.class)
                .setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setContentTitle("Reno USB Camera")
                .setContentText(cameraName() + " is connected to your PC over USB")
                .setSmallIcon(android.R.drawable.ic_menu_camera).setOngoing(true).setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Stop camera", stop).build()).build();
    }

    void setListener(Listener value) {
        listener = value;
        if (value != null) value.changed(message, live, framing);
    }

    boolean isChromaMode() { return profile.chroma; }
    boolean canFrame() { return profile != CaptureProfile.NATIVE; }
    boolean isSquare() { return shape == Framing.Shape.SQUARE; }
    int videoWidth() { return width; }
    int videoHeight() { return height; }
    String cameraName() { return rearCamera ? "Rear camera" : "Front camera"; }
    VideoEffects effects() { return effects; }

    void setMirror(boolean value) { handler.post(() -> applyMirror(value)); }
    void setVivid(int value) { handler.post(() -> applyVivid(value)); }
    void setLook(int value) { handler.post(() -> applyLook(value)); }
    void setExposure(int value) { handler.post(() -> applyExposure(value)); }
    void setPhonePreview(boolean value) { handler.post(() -> applyPhonePreview(value)); }
    boolean phonePreview() { return phonePreview; }

    ChromaSettings chromaSettings() { return chroma; }

    void setChromaValue(int command, int value) {
        handler.post(() -> applyChromaValue(command, value));
    }

    void setBackgroundPhoto(Bitmap value) {
        handler.post(() -> queuePhoto(() -> value));
    }

    void setBackgroundMotion(Uri uri) {
        handler.post(() -> queueMotion(() -> {
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Could not open background");
                return stageMotion(input, -1);
            }
        }));
    }

    private void updateUi(String text, boolean streaming) {
        message = text;
        live = streaming;
        ui.post(() -> {
            if (listener != null) listener.changed(message, live, framing);
        });
    }

    void setPreviewSurface(Surface value) {
        handler.post(() -> {
            if (closed.get() || preview == null) return;
            preview.setSurface(value);
            if (value == null) {
                control(PHONE_PREVIEW, 0);
            } else if (encoder != null) {
                try {
                    Bundle params = new Bundle();
                    params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    encoder.setParameters(params);
                } catch (IllegalStateException ignored) { }
            }
        });
    }

    private void onPreviewRendered() { handler.post(() -> control(PHONE_PREVIEW, 1)); }

    void setFraming(Framing value) {
        handler.post(() -> applyFraming(value));
    }

    void sleepPhone() {
        handler.post(() -> control(PHONE_SLEEP, 0));
    }

    void requestStop() {
        closeSockets();
        handler.post(() -> close("Camera stopped"));
    }

    @SuppressLint("MissingPermission")
    private void start(String token) {
        try {
            if (profile.chroma) {
                if (photoFile.getBaseFile().isFile()) {
                    try {
                        savedPhoto = BackgroundPhoto.decode(ImageDecoder.createSource(ByteBuffer.wrap(photoFile.readFully())));
                    } catch (IOException | RuntimeException error) {
                        Log.w(TAG, "Saved background could not be loaded", error);
                    }
                }
                if (motionFile.isFile()) {
                    try {
                        savedMotion = BackgroundMedia.inspect(motionFile);
                    } catch (IOException | RuntimeException error) {
                        Log.w(TAG, "Saved loop could not be loaded", error);
                    }
                }
                chroma = ChromaSettings.fromWire(initialChroma, savedPhoto, savedMotion);
            }
            CameraManager manager = getSystemService(CameraManager.class);
            String selectedId = null;
            int facing = rearCamera ? CameraCharacteristics.LENS_FACING_BACK : CameraCharacteristics.LENS_FACING_FRONT;
            boolean realTime = false;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                if (Integer.valueOf(facing).equals(
                        characteristics.get(CameraCharacteristics.LENS_FACING))) {
                    selectedId = id;
                    Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    naturalSensorAngle = orientation == null ? 90 : rearCamera ? orientation : -orientation;
                    realTime = Integer.valueOf(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME).equals(
                            characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE));
                    int[] rotateModes = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
                    supportsUnrotatedCapture = rotateModes != null && Arrays.stream(rotateModes)
                            .anyMatch(mode -> mode == CaptureRequest.SCALER_ROTATE_AND_CROP_NONE);
                    break;
                }
            }
            if (selectedId == null) throw new IOException(cameraName() + " unavailable");
            if (canFrame()) {
                framing = upright(framing);
                orientationListener = new OrientationEventListener(this) {
                    @Override public void onOrientationChanged(int degrees) {
                        if (degrees == ORIENTATION_UNKNOWN) return;
                        int rounded = ((degrees + 45) / 90 * 90) % 360;
                        handler.post(() -> {
                            if (deviceAngle == rounded) return;
                            deviceAngle = rounded;
                            if (framing.automatic() && !framing.editing()) applyFraming(framing);
                        });
                    }
                };
                if (orientationListener.canDetectOrientation()) orientationListener.enable();
            }

            server = new LocalServerSocket("renolink-" + token);
            handler.postDelayed(() -> {
                if (camera == null) close("Camera did not open");
            }, 10000);
            final boolean timestampIsRealTime = realTime;
            final String cameraId = selectedId;
            new Thread(() -> accept(token, timestampIsRealTime, manager, cameraId), "reno-usb").start();
        } catch (Exception error) {
            close(error.toString());
        }
    }

    @SuppressLint("MissingPermission")
    private void accept(String token, boolean realTime, CameraManager manager, String cameraId) {
        try {
            LocalSocket socket = authenticate(token, realTime);
            if (socket == null) return;
            DataOutputStream stream = new DataOutputStream(socket.getOutputStream());
            handler.post(() -> {
                if (closed.get()) return;
                output = stream;
                try {
                    startEncoder();
                    manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                        @Override public void onOpened(CameraDevice device) {
                            if (closed.get()) { device.close(); return; }
                            camera = device;
                            if (renderer == null) configureCamera(encoderSurface);
                            else renderer.start(input -> handler.post(() -> {
                                    if (!closed.get()) configureCamera(input);
                                }));
                        }
                        @Override public void onDisconnected(CameraDevice device) { device.close(); close("Camera disconnected"); }
                        @Override public void onError(CameraDevice device, int error) { device.close(); close("Camera error " + error); }
                    }, handler);
                } catch (Exception error) {
                    close(error.toString());
                }
            });
            DataInputStream input = new DataInputStream(socket.getInputStream());
            while (!closed.get()) {
                int command = input.readUnsignedByte();
                int value = input.readInt();
                if (command == FRAMING && ((value >>> 21) & 511) >= 77) {
                    handler.post(() -> applyFraming(Framing.unpack(value)));
                } else if (command == MIRROR && (value == 0 || value == 1)) {
                    setMirror(value == 1);
                } else if (command == VIVID && value >= 0 && value <= 100) {
                    setVivid(value);
                } else if (ChromaSettings.valid(command, value)) {
                    setChromaValue(command, value);
                } else if (command == PREVIEW_SETTING && (value == 0 || value == 1)) {
                    setPhonePreview(value == 1);
                } else if (command == LOOK && value >= 0 && value < VideoEffects.LOOKS.length) {
                    setLook(value);
                } else if (command == EXPOSURE && value >= 0 && value <= 100) {
                    setExposure(value);
                } else if (command == PHOTO_UPLOAD) {
                    if (value < 1 || value > MAX_PHOTO_BYTES) throw new IOException("Invalid photo size");
                    byte[] image = new byte[value];
                    input.readFully(image);
                    handler.post(() -> queuePhoto(() -> BackgroundPhoto.decode(ImageDecoder.createSource(ByteBuffer.wrap(image)))));
                } else if (command == MOTION_UPLOAD) {
                    if (value < 1 || value > BackgroundMedia.MAX_BYTES) throw new IOException("Invalid background size");
                    int before = backgroundRequest;
                    File staged = stageMotion(input, value);
                    if (!handler.post(() -> {
                        if (closed.get() || !profile.chroma || before != backgroundRequest) {
                            staged.delete();
                        } else {
                            queueMotion(() -> staged);
                        }
                    })) staged.delete();
                }
            }
        } catch (IOException error) {
            handler.post(() -> close("USB camera disconnected"));
        }
    }

    private LocalSocket authenticate(String token, boolean realTime) throws IOException {
        byte[] expected = token.getBytes(StandardCharsets.US_ASCII);
        while (!closed.get()) {
            LocalSocket peer = server.accept();
            connection = peer;
            try {
                peer.setSoTimeout(2000);
                byte[] received = new byte[expected.length];
                new DataInputStream(peer.getInputStream()).readFully(received);
                if (!MessageDigest.isEqual(expected, received)) throw new IOException("Invalid USB session");
                peer.setSoTimeout(0);
                peer.setSendBufferSize(1024 * 1024);
                DataOutputStream stream = new DataOutputStream(peer.getOutputStream());
                stream.writeInt(0x524e4f34); // RNO4
                stream.writeInt(width);
                stream.writeInt(height);
                stream.writeInt(realTime ? 1 : 0);
                stream.writeLong(SystemClock.elapsedRealtimeNanos());
                stream.flush();
                return peer;
            } catch (IOException invalidConnection) {
                try { peer.close(); } catch (IOException ignored) {}
            }
        }
        return null;
    }

    private void startEncoder() throws IOException {
        for (MediaCodecInfo candidate : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (candidate.isEncoder() && candidate.isHardwareAccelerated()
                    && Arrays.asList(candidate.getSupportedTypes()).contains(MIME)
                    && candidate.getCapabilitiesForType(MIME).getVideoCapabilities()
                            .areSizeAndRateSupported(width, height, profile.fps)) {
                encoder = MediaCodec.createByCodecName(candidate.getName());
                break;
            }
        }
        if (encoder == null) throw new IOException("Hardware HEVC is unavailable for the selected capture mode");
        MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps);
        format.setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrate);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        encoder.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec codec, int index) {}
            @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat changed) {
                ByteBuffer config = changed.getByteBuffer("csd-0");
                if (config != null) {
                    codecConfig = new byte[config.remaining()];
                    config.get(codecConfig);
                    preview.setConfig(codecConfig);
                }
            }
            @Override public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                if (closed.get()) return;
                String error = null;
                try {
                    ByteBuffer data = codec.getOutputBuffer(index);
                    if (data != null && info.size != 0) {
                        if (payload.length < info.size) payload = new byte[info.size];
                        data.position(info.offset);
                        data.get(payload, 0, info.size);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            preview.setConfig(Arrays.copyOf(payload, info.size));
                            send(payload, info.size, 0);
                            sentConfig = true;
                        } else {
                            if (!sentConfig && codecConfig != null) {
                                send(codecConfig, codecConfig.length, 0);
                                sentConfig = true;
                            }
                            send(payload, info.size, info.presentationTimeUs);
                            preview.offer(payload, info.size, info.presentationTimeUs,
                                    (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                        }
                    }
                } catch (Exception failure) {
                    error = failure.toString();
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
                if (error != null) close(error);
            }
            @Override public void onError(MediaCodec codec, MediaCodec.CodecException error) { close(error.toString()); }
        }, handler);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoderSurface = encoder.createInputSurface();
        encoder.start();
        if (canFrame()) {
            renderer = new ChromaRenderer(encoderSurface, width, height, profile.width, profile.height, shape,
                    profile.chroma ? chroma : ChromaSettings.DEFAULT.disabled(), framing,
                    reason -> handler.post(() -> close(reason)));
            renderer.onCameraOrientation(turns -> handler.post(() -> {
                int expectedTurns = Math.floorMod(naturalSensorAngle, 360) / 90;
                if (turns != 0 && turns % 2 == expectedTurns % 2) {
                    producerAngle = turns * 90;
                    if (framing.automatic() && !framing.editing()) applyFraming(framing);
                }
            }));
            renderer.update(effects);
            renderer.onBackgroundError(media -> handler.post(() -> {
                if (chroma.backgroundMotion() == media && !closed.get()) {
                    applyChromaValue(ChromaSettings.BACKGROUND, chroma.backgroundColor() & 0xffffff);
                    backgroundError();
                }
            }));
        }
    }

    private void configureCamera(Surface input) {
        try {
            CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            builder.addTarget(input);
            if (renderer != null && supportsUnrotatedCapture) {
                builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE);
            }
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(profile.fps, profile.fps));
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST);
            CaptureRequest request = builder.build();

            OutputConfiguration output = new OutputConfiguration(input);
            output.setStreamUseCase(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD);
            SessionConfiguration configuration = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(output), command -> handler.post(command), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (closed.get()) { configured.close(); return; }
                    session = configured;
                    try {
                        session.setRepeatingRequest(request, null, handler);
                        updateUi(cameraName() + (profile.chroma ? " · Green screen is live" : " is live"), true);
                        control(FRAMING, framing.pack());
                        control(MIRROR, effects.mirrored() ? 1 : 0);
                        control(VIVID, effects.vivid());
                        control(LOOK, effects.look());
                        control(EXPOSURE, effects.exposure());
                        control(PREVIEW_SETTING, phonePreview ? 1 : 0);
                        if (profile.chroma) {
                            for (int command = ChromaSettings.ENABLED; command <= ChromaSettings.BACKGROUND; command++) {
                                control(command, chroma.value(command));
                            }
                        }
                    } catch (Exception error) {
                        close(error.toString());
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession failed) {
                    failed.close();
                    close(cameraName() + " rejected the selected capture mode");
                }
            });
            // On this Reno14, the fixed range must be handed to the HAL before stream setup.
            configuration.setSessionParameters(request);
            camera.createCaptureSession(configuration);
        } catch (Exception error) {
            close(error.toString());
        }
    }

    private void applyFraming(Framing value) {
        if (closed.get() || !canFrame()) return;
        framing = upright(value);
        if (renderer != null) renderer.update(framing);
        updateUi(message, live);
        control(FRAMING, framing.pack());
    }

    private Framing upright(Framing value) {
        int natural = producerAngle >= 0 ? producerAngle : naturalSensorAngle;
        return value.automatic() && !value.editing()
                ? value.atAngle(Math.floorMod(natural - deviceAngle, 360) / 90, effects.mirrored()) : value;
    }

    private void applyMirror(boolean value) {
        if (closed.get() || !canFrame() || effects.mirrored() == value) return;
        effects = new VideoEffects(value, effects.vivid(), effects.look(), effects.exposure());
        if (renderer != null) renderer.update(effects);
        applyFraming(framing.flipHorizontally());
        control(MIRROR, value ? 1 : 0);
    }

    private void applyVivid(int value) {
        applyEffects(new VideoEffects(effects.mirrored(), value, effects.look(), effects.exposure()), VIVID);
    }

    private void applyLook(int value) {
        if (value != 0 && effects.vivid() == 0) applyVivid(55);
        applyEffects(new VideoEffects(effects.mirrored(), effects.vivid(), value, effects.exposure()), LOOK);
    }

    private void applyExposure(int value) {
        applyEffects(new VideoEffects(effects.mirrored(), effects.vivid(), effects.look(), value), EXPOSURE);
    }

    private void applyEffects(VideoEffects next, int command) {
        if (closed.get() || !canFrame() || effects.equals(next)) return;
        effects = next;
        if (renderer != null) renderer.update(effects);
        updateUi(message, live);
        control(command, command == LOOK ? next.look() : command == EXPOSURE ? next.exposure() : next.vivid());
    }

    private void applyPhonePreview(boolean value) {
        if (closed.get() || phonePreview == value) return;
        phonePreview = value;
        updateUi(message, live);
        control(PREVIEW_SETTING, value ? 1 : 0);
    }

    private void applyChromaValue(int command, int value) {
        if (closed.get() || !profile.chroma || !ChromaSettings.valid(command, value)) return;
        if (command == ChromaSettings.BACKGROUND) {
            backgroundRequest++;
            if (((value & ChromaSettings.PHOTO) != 0 && savedPhoto == null)
                    || ((value & ChromaSettings.MOTION) != 0 && savedMotion == null)) control(PHOTO_ERROR, 0);
        }
        chroma = chroma.withValue(command, value, savedPhoto, savedMotion);
        if (renderer != null) renderer.update(chroma);
        updateUi(message, live);
        control(command, chroma.value(command));
    }

    private void queuePhoto(Callable<Bitmap> load) {
        if (closed.get() || !profile.chroma) return;
        int request = ++backgroundRequest;
        photoWorker.execute(() -> {
            FileOutputStream stream = null;
            try {
                Bitmap photo = load.call();
                stream = photoFile.startWrite();
                if (!photo.compress(Bitmap.CompressFormat.PNG, 100, stream)) throw new IOException("Photo encoding failed");
                photoFile.finishWrite(stream);
                handler.post(() -> {
                    savedPhoto = photo;
                    if (request == backgroundRequest) {
                        applyChromaValue(ChromaSettings.BACKGROUND, (chroma.backgroundColor() & 0xffffff) | ChromaSettings.PHOTO);
                    }
                });
            } catch (Exception error) {
                if (stream != null) photoFile.failWrite(stream);
                handler.post(() -> {
                    if (request == backgroundRequest) {
                        updateUi("Could not use that background photo", live);
                        control(PHOTO_ERROR, 0);
                    }
                });
            }
        });
    }

    private File stageMotion(InputStream input, int length) throws IOException {
        File staged = File.createTempFile("reno-loop-", ".tmp", getFilesDir());
        boolean complete = false;
        try {
            BackgroundMedia.copy(input, staged, length);
            complete = true;
            return staged;
        } finally {
            if (!complete) staged.delete();
        }
    }

    private void queueMotion(Callable<File> load) {
        if (closed.get() || !profile.chroma) return;
        int request = ++backgroundRequest;
        photoWorker.execute(() -> {
            File staged = null;
            try {
                staged = load.call();
                BackgroundMedia media = BackgroundMedia.inspect(staged);
                if (handler.post(() -> saveMotion(request, media))) staged = null;
            } catch (Exception error) {
                Log.w(TAG, "Could not open background loop", error);
                handler.post(() -> {
                    if (!closed.get() && request == backgroundRequest) backgroundError();
                });
            } finally {
                if (staged != null) staged.delete();
            }
        });
    }

    private void saveMotion(int request, BackgroundMedia media) {
        try {
            if (closed.get() || request != backgroundRequest) return;
            Files.move(media.file().toPath(), motionFile.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            savedMotion = new BackgroundMedia(motionFile, media.gif(), media.width(), media.height());
            applyChromaValue(ChromaSettings.BACKGROUND, (chroma.backgroundColor() & 0xffffff) | ChromaSettings.MOTION);
        } catch (IOException error) {
            Log.w(TAG, "Could not save background loop", error);
            backgroundError();
        } finally {
            media.file().delete();
        }
    }

    private void backgroundError() {
        updateUi("Could not use that GIF or MP4", live);
        control(PHOTO_ERROR, 0);
    }

    private void control(int command, int value) {
        if (output == null || closed.get()) return;
        try {
            send(new byte[]{(byte) command, (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8),
                    (byte) value}, 5, CONTROL);
        } catch (IOException error) {
            close(error.toString());
        }
    }

    private void send(byte[] data, int length, long ptsUs) throws IOException {
        output.writeInt(length);
        output.writeLong(ptsUs);
        output.writeLong(SystemClock.elapsedRealtimeNanos());
        output.write(data, 0, length);
    }

    private void close(String reason) {
        if (!closed.compareAndSet(false, true)) return;
        photoWorker.shutdown();
        if (orientationListener != null) orientationListener.disable();
        Log.i(TAG, reason);
        closeSockets();
        if (preview != null) preview.close();
        if (session != null) session.close();
        if (camera != null) camera.close();
        if (renderer != null) renderer.close();
        if (encoder != null) encoder.release();
        if (encoderSurface != null) encoderSurface.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        updateUi(reason, false);
        stopSelf();
        worker.quitSafely();
    }

    private void closeSockets() {
        try { if (connection != null) connection.close(); } catch (IOException ignored) {}
        try { if (server != null) server.close(); } catch (IOException ignored) {}
    }

    @Override
    public void onDestroy() {
        requestStop();
        super.onDestroy();
    }
}
