package org.usbcamera.renolink;

import android.annotation.SuppressLint;
import android.app.Activity;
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
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CameraActivity extends Activity {
    private static final String TAG = "RenoUsbCamera";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_HEVC;
    private static final int WIDTH = 3840;
    private static final int HEIGHT = 2160;
    private static final int FPS = 60;

    private final HandlerThread worker = new HandlerThread("reno-camera");
    private final AtomicBoolean closed = new AtomicBoolean();
    private Handler handler;
    private TextView status;
    private LocalServerSocket server;
    private volatile LocalSocket connection;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private MediaCodec encoder;
    private Surface surface;
    private DataOutputStream output;
    private byte[] payload = new byte[256 * 1024];
    private byte[] codecConfig;
    private boolean sentConfig;

    @Override
    public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status = new TextView(this);
        status.setPadding(48, 96, 48, 48);
        status.setTextSize(22);
        status.setText("Reno USB Camera\n\nWaiting for the Windows app…");
        setContentView(status);
        String token = getIntent().getStringExtra("channel");
        if (token == null || !token.matches("[0-9a-f]{32}")) {
            finish();
            return;
        }
        worker.start();
        handler = new Handler(worker.getLooper());
        handler.post(() -> start(token));
    }

    @SuppressLint("MissingPermission")
    private void start(String token) {
        try {
            CameraManager manager = getSystemService(CameraManager.class);
            String frontId = null;
            boolean realTime = false;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                if (Integer.valueOf(CameraCharacteristics.LENS_FACING_FRONT).equals(
                        characteristics.get(CameraCharacteristics.LENS_FACING))) {
                    frontId = id;
                    realTime = Integer.valueOf(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME).equals(
                            characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE));
                    break;
                }
            }
            if (frontId == null) throw new IOException("Front camera unavailable");

            server = new LocalServerSocket("renolink-" + token);
            handler.postDelayed(() -> {
                if (camera == null) close("Camera did not open");
            }, 10000);
            final boolean timestampIsRealTime = realTime;
            final String cameraId = frontId;
            new Thread(() -> accept(token, timestampIsRealTime, manager, cameraId), "reno-usb").start();
        } catch (Exception error) {
            close(error.toString());
        }
    }

    @SuppressLint("MissingPermission")
    private void accept(String token, boolean realTime, CameraManager manager, String cameraId) {
        try {
            DataOutputStream stream = authenticate(token, realTime);
            if (stream == null) return;
            handler.post(() -> {
                if (closed.get()) return;
                output = stream;
                try {
                    startEncoder();
                    manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                        @Override public void onOpened(CameraDevice device) {
                            if (closed.get()) { device.close(); return; }
                            camera = device;
                            configureCamera();
                        }
                        @Override public void onDisconnected(CameraDevice device) { device.close(); close("Camera disconnected"); }
                        @Override public void onError(CameraDevice device, int error) { device.close(); close("Camera error " + error); }
                    }, handler);
                } catch (Exception error) {
                    close(error.toString());
                }
            });
        } catch (IOException error) {
            handler.post(() -> close(error.toString()));
        }
    }

    private DataOutputStream authenticate(String token, boolean realTime) throws IOException {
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
                stream.writeInt(0x524e4f32); // RNO2
                stream.writeInt(WIDTH);
                stream.writeInt(HEIGHT);
                stream.writeInt(realTime ? 1 : 0);
                stream.writeLong(SystemClock.elapsedRealtimeNanos());
                stream.flush();
                return stream;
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
                    && candidate.getCapabilitiesForType(MIME).getVideoCapabilities().areSizeAndRateSupported(WIDTH, HEIGHT, FPS)) {
                encoder = MediaCodec.createByCodecName(candidate.getName());
                break;
            }
        }
        if (encoder == null) throw new IOException("4K60 hardware HEVC encoder unavailable");
        MediaFormat format = MediaFormat.createVideoFormat(MIME, WIDTH, HEIGHT);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 36_000_000);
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
                            send(payload, info.size, 0);
                            sentConfig = true;
                        } else {
                            if (!sentConfig && codecConfig != null) {
                                send(codecConfig, codecConfig.length, 0);
                                sentConfig = true;
                            }
                            send(payload, info.size, info.presentationTimeUs);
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
        surface = encoder.createInputSurface();
        encoder.start();
    }

    private void configureCamera() {
        try {
            CaptureRequest.Builder builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            builder.addTarget(surface);
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(FPS, FPS));
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST);
            CaptureRequest request = builder.build();

            OutputConfiguration output = new OutputConfiguration(surface);
            output.setStreamUseCase(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD);
            SessionConfiguration configuration = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    Collections.singletonList(output), command -> handler.post(command), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (closed.get()) { configured.close(); return; }
                    session = configured;
                    try {
                        session.setRepeatingRequest(request, null, handler);
                        runOnUiThread(() -> status.setText("Reno USB Camera\n\nFront camera · 4K\n\nLeave this screen open while streaming."));
                    } catch (Exception error) {
                        close(error.toString());
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession failed) {
                    failed.close();
                    close("Front camera rejected the 4K60 recording session");
                }
            });
            // On this Reno14, the fixed range must be handed to the HAL before stream setup.
            configuration.setSessionParameters(request);
            camera.createCaptureSession(configuration);
        } catch (Exception error) {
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
        Log.i(TAG, reason);
        closeSockets();
        if (session != null) session.close();
        if (camera != null) camera.close();
        if (encoder != null) encoder.release();
        if (surface != null) surface.release();
        worker.quitSafely();
        runOnUiThread(this::finish);
    }

    private void closeSockets() {
        try { if (connection != null) connection.close(); } catch (IOException ignored) {}
        try { if (server != null) server.close(); } catch (IOException ignored) {}
    }

    @Override
    protected void onStop() {
        super.onStop();
        closeSockets();
        if (handler != null) handler.post(() -> close("Camera screen closed"));
    }
}
