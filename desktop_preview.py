import queue
import threading
import time

import av
import numpy as np


class DesktopPreview:
    WIDTH = 480
    HEIGHT = 270

    def __init__(self):
        self.enabled = threading.Event()
        self.images = queue.Queue(maxsize=1)
        self.next_frame = 0.0
        self.count = 0
        self.error = None
        self.max_height = self.HEIGHT

    def clear(self):
        try:
            self.images.get_nowait()
        except queue.Empty:
            pass

    def is_due(self):
        now = time.monotonic()
        if not self.enabled.is_set() or now < self.next_frame:
            return False
        self.next_frame = now + 1 / 15
        return True

    def fit(self, width, height):
        scale = min(self.WIDTH / width, self.max_height / height)
        return round(width * scale), round(height * scale)

    def image(self, rgb):
        if not self.enabled.is_set():
            return
        height, width = rgb.shape[:2]
        data = f"P6\n{width} {height}\n255\n".encode("ascii") + rgb.tobytes()
        self.clear()
        self.images.put_nowait(data)
        self.count += 1

    def from_nv12(self, y, uv):
        if not self.is_due():
            return
        # Read thumbnail pixels from the same NV12 buffer already published to the webcam.
        height, width = y.shape
        thumb_width, thumb_height = self.fit(width, height)
        cols = np.arange(thumb_width) * width // thumb_width
        rows = (np.arange(thumb_height) * height // thumb_height)[:, None]
        chroma_cols = cols & ~1
        y = 298 * (y[rows, cols].astype(np.int32) - 16)
        u = uv[rows // 2, chroma_cols].astype(np.int32) - 128
        v = uv[rows // 2, chroma_cols + 1].astype(np.int32) - 128
        rgb = np.empty((thumb_height, thumb_width, 3), dtype=np.uint8)
        rgb[..., 0] = np.clip((y + 459 * v + 128) >> 8, 0, 255)
        rgb[..., 1] = np.clip((y - 55 * u - 136 * v + 128) >> 8, 0, 255)
        rgb[..., 2] = np.clip((y + 541 * u + 128) >> 8, 0, 255)
        self.image(rgb)

    def from_frame(self, frame):
        if not self.is_due():
            return
        width, height = self.fit(frame.width, frame.height)
        rgb = frame.reformat(width=width, height=height, format="rgb24", threads=2)
        plane = rgb.planes[0]
        view = np.ndarray((height, width, 3), dtype=np.uint8, buffer=plane,
                          strides=(plane.line_size, 3, 1))
        self.image(view)


class ObsPreview:
    """Decodes the optional desktop preview without holding up the OBS packet stream."""

    def __init__(self, display, create_decoder):
        self.display = display
        self.create_decoder = create_decoder
        self.pending = queue.Queue(maxsize=8)
        self.stopped = threading.Event()
        self.waiting = True
        self.thread = threading.Thread(target=self.play, name="obs-preview")

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *_):
        self.stopped.set()
        self.thread.join()

    def discard(self):
        while True:
            try:
                self.pending.get_nowait()
            except queue.Empty:
                return

    def offer(self, data, key):
        if not self.display.enabled.is_set():
            if not self.waiting:
                self.discard()
                self.waiting = True
            return
        if self.pending.full():
            self.discard()
            self.waiting = True
        if self.waiting and not key:
            return
        restart = self.waiting
        self.waiting = False
        self.pending.put_nowait((data, restart))

    def play(self):
        decoder = None
        try:
            while not self.stopped.is_set():
                if not self.display.enabled.is_set():
                    decoder = None
                    self.stopped.wait(0.1)
                    continue
                try:
                    data, restart = self.pending.get(timeout=0.1)
                except queue.Empty:
                    continue
                if decoder is None:
                    if not restart:
                        continue
                    decoder = self.create_decoder()
                elif restart:
                    decoder.flush_buffers()
                for frame in decoder.decode(av.Packet(data)):
                    self.display.from_frame(frame)
        except (av.FFmpegError, OSError, ValueError) as error:
            self.display.error = str(error)
