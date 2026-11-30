package org.usbcamera.renolink;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Plays the encoded feed locally without adding a surface to the capture session. */
final class PhonePreview implements AutoCloseable {
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_HEVC;
    private final int width;
    private final int height;
    private final Runnable rendered;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Surface surface;
    private byte[] config;
    private volatile Player player;

    PhonePreview(int width, int height, Runnable rendered) {
        this.width = width;
        this.height = height;
        this.rendered = rendered;
    }

    void setSurface(Surface target) {
        if (surface == target) return;
        close();
        surface = target;
        start();
    }

    void setConfig(byte[] bytes) {
        config = bytes;
        start();
    }

    void offer(byte[] bytes, int length, long pts, boolean key) {
        if (player != null) player.offer(bytes, length, pts, key);
    }

    private void start() {
        if (player == null && surface != null && surface.isValid() && config != null) {
            player = new Player(surface, config);
            player.thread.start();
        }
    }

    @Override public void close() {
        if (player != null) {
            player.thread.interrupt();
            player = null;
        }
    }

    private record Packet(byte[] bytes, long pts, boolean key) { }

    private final class Player implements Runnable {
        private final Surface target;
        private final byte[] codecConfig;
        private final ArrayBlockingQueue<Packet> pending = new ArrayBlockingQueue<>(6);
        private final Thread thread = new Thread(this, "reno-phone-preview");
        private boolean waitingForKey = true;
        private volatile boolean discontinuity;
        private boolean notified;

        Player(Surface target, byte[] codecConfig) {
            this.target = target;
            this.codecConfig = codecConfig;
        }

        void offer(byte[] bytes, int length, long pts, boolean key) {
            if (!thread.isAlive() || (waitingForKey && !key)) return;
            if (pending.remainingCapacity() == 0) {
                pending.clear();
                discontinuity = true;
                waitingForKey = true;
                if (!key) return;
            }
            waitingForKey = false;
            pending.offer(new Packet(Arrays.copyOf(bytes, length), pts, key));
        }

        @Override public void run() {
            MediaCodec decoder = null;
            try {
                MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
                format.setByteBuffer("csd-0", ByteBuffer.wrap(codecConfig));
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                    if (!info.isEncoder() && info.isHardwareAccelerated()
                            && Arrays.asList(info.getSupportedTypes()).contains(MIME)) {
                        decoder = MediaCodec.createByCodecName(info.getName());
                        break;
                    }
                }
                if (decoder == null) throw new IllegalStateException("HEVC preview decoder unavailable");
                decoder.configure(format, target, null, 0);
                decoder.setOnFrameRenderedListener((codec, pts, renderedAt) -> {
                    if (player == this && !notified) {
                        notified = true;
                        rendered.run();
                    }
                }, main);
                decoder.start();

                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                Packet packet = null;
                long lastRender = Long.MIN_VALUE;
                while (!thread.isInterrupted()) {
                    if (discontinuity) {
                        discontinuity = false;
                        decoder.flush();
                        packet = null;
                    }
                    if (packet == null) packet = pending.poll(8, TimeUnit.MILLISECONDS);
                    if (packet != null) {
                        int input = decoder.dequeueInputBuffer(2000);
                        if (input >= 0) {
                            ByteBuffer buffer = decoder.getInputBuffer(input);
                            if (buffer == null || buffer.remaining() < packet.bytes().length) {
                                throw new IllegalStateException("HEVC preview buffer too small");
                            }
                            buffer.put(packet.bytes());
                            decoder.queueInputBuffer(input, 0, packet.bytes().length, packet.pts(), 0);
                            packet = null;
                        }
                    }
                    for (int output; (output = decoder.dequeueOutputBuffer(info, 0)) >= 0;) {
                        boolean render = lastRender == Long.MIN_VALUE || info.presentationTimeUs - lastRender >= 32_000;
                        decoder.releaseOutputBuffer(output, render);
                        if (render) {
                            if (lastRender == Long.MIN_VALUE) Log.i("RenoUsbCamera", "Phone preview is rendering");
                            lastRender = info.presentationTimeUs;
                        }
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                Log.w("RenoUsbCamera", "Phone preview stopped", error);
            } finally {
                if (decoder != null) decoder.release();
            }
        }
    }
}
