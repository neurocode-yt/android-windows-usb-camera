import argparse
import ctypes
import os
from pathlib import Path
import queue
import re
import secrets
import shutil
import socket
import statistics
import struct
import subprocess
import threading
import time
import winreg
from collections import deque
from contextlib import contextmanager, nullcontext
from dataclasses import dataclass, replace
from fractions import Fraction

import av
import numpy as np
from av.codec.hwaccel import HWAccel
from av.video.reformatter import VideoReformatter

from cuda_copy import CudaCopy, CudaError
from desktop_preview import ObsPreview
from framing import Framing
from settings import (CHROMA_FIELDS, EXPOSURE, LOOK, LOOK_NAMES, MAX_MOTION_BYTES, MAX_PHOTO_BYTES, MOTION_UPLOAD,
                      PHOTO_ERROR, PHOTO_UPLOAD, PHONE_PREVIEW_SETTING, ChromaOptions)


SOURCE = Path(__file__).resolve().parent
ROOT = SOURCE.parent if SOURCE.name == "source" else SOURCE
PLUGCAM = Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Plugcam" / "resources"
PACKAGE = "org.usbcamera.renolink"
COMPONENT = f"{PACKAGE}/.CameraActivity"
HANDSHAKE = struct.Struct(">4sIIIQ")
FRAME_HEADER = struct.Struct(">IQQ")
CONTROL = struct.Struct(">BI")
CONTROL_PTS = (1 << 64) - 1
FRAMING = 1
PHONE_SLEEP = 2
PHONE_PREVIEW = 3
MIRROR = 4
VIVID = 5
US = Fraction(1, 1_000_000)
HEVC_START_CODE = re.compile(b"\x00\x00\x00?\x01(.)", re.DOTALL)
OBS_INPUT = "udp://127.0.0.1:48914"


@dataclass(frozen=True)
class CaptureProfile:
    token: str
    size: tuple[int, int]
    fps: int
    shape: str = "landscape"

    @property
    def chroma(self):
        return self.token == "chroma"

    def with_shape(self, shape):
        long_edge, short_edge = max(self.size), min(self.size)
        sizes = {"landscape": (long_edge, short_edge), "portrait": (short_edge, long_edge),
                 "square": (short_edge, short_edge)}
        return replace(self, size=sizes[shape], shape=shape)


NATIVE = CaptureProfile("native", (3840, 2160), 60)
CAMERA = CaptureProfile("camera", (1920, 1080), 30)
GREEN_SCREEN = CaptureProfile("chroma", (1920, 1080), 30)


class CameraError(RuntimeError):
    pass


class Stopped(Exception):
    pass


def find_adb():
    adb_path = shutil.which("adb.exe")
    if adb_path:
        return adb_path
    bundled = PLUGCAM / "adb.exe"
    if bundled.is_file():
        return str(bundled)
    raise CameraError("ADB is missing. Install Android Platform-Tools or Plugcam.")


def adb(executable, *args, timeout=12, required=True):
    result = subprocess.run(
        [executable, "-d", *args], capture_output=True, text=True,
        errors="replace", timeout=timeout, creationflags=subprocess.CREATE_NO_WINDOW,
    )
    message = (result.stdout + "\n" + result.stderr).strip()
    if required and result.returncode:
        raise CameraError(message or f"ADB exited with code {result.returncode}")
    return message


@contextmanager
def keep_pc_awake():
    set_state = ctypes.WinDLL("kernel32").SetThreadExecutionState
    set_state.argtypes = (ctypes.c_uint32,)
    set_state.restype = ctypes.c_uint32
    active = set_state(0x80000001)  # ES_CONTINUOUS | ES_SYSTEM_REQUIRED
    try:
        yield
    finally:
        if active:
            set_state(0x80000000)


def sleep_pc_display(window_handle):
    user32 = ctypes.WinDLL("user32")
    ancestor = user32.GetAncestor
    ancestor.argtypes = (ctypes.c_void_p, ctypes.c_uint)
    ancestor.restype = ctypes.c_void_p
    window = ancestor(window_handle, 2) or window_handle  # GA_ROOT
    default_window_proc = user32.DefWindowProcW
    default_window_proc.argtypes = (ctypes.c_void_p, ctypes.c_uint, ctypes.c_size_t, ctypes.c_ssize_t)
    default_window_proc.restype = ctypes.c_ssize_t
    default_window_proc(window, 0x0112, 0xF170, 2)  # WM_SYSCOMMAND / SC_MONITORPOWER


def receive(sock, length, stopped):
    data = bytearray(length)
    remaining = memoryview(data)
    while remaining:
        if stopped.is_set():
            raise Stopped()
        count = sock.recv_into(remaining)
        if not count:
            raise CameraError("The phone stopped the camera. Keep the camera screen open.")
        remaining = remaining[count:]
    return data


def connect(port, token, stopped, profile):
    deadline = time.monotonic() + 8
    while not stopped.is_set() and time.monotonic() < deadline:
        sock = None
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=0.6)
            sock.settimeout(1.8)
            before = time.perf_counter_ns()
            sock.sendall(token.encode("ascii"))
            packet = receive(sock, HANDSHAKE.size, stopped)
            after = time.perf_counter_ns()
        except (OSError, CameraError):
            if sock is not None:
                sock.close()
            stopped.wait(0.15)
            continue
        except Stopped:
            if sock is not None:
                sock.close()
            raise
        magic, width, height, _flags, phone_clock = HANDSHAKE.unpack(packet)
        if magic != b"RNO4" or (width, height) != profile.size:
            sock.close()
            raise CameraError("Unexpected camera stream. Reinstall the supplied Android APK.")
        offset = (before + after) // 2 - phone_clock
        sock.settimeout(3)
        return sock, offset, (after - before) / 1e6
    if stopped.is_set():
        raise Stopped()
    raise CameraError("The phone app did not connect. Unlock the phone and close other camera apps.")


# OBS's Windows virtual camera consumes an NV12 frame queue in a named mapping.
# Layout: OBS Studio 32.1.2, shared/obs-shared-memory-queue/shared-memory-queue.c.
class VirtualCamera:
    HEADER = struct.Struct("<9I4xQ32x")
    MAPPING_NAME = "OBSVirtualCamVideo"

    def __init__(self, profile=NATIVE):
        self.size = profile.size
        self.width, self.height = profile.size
        self.interval = round(10_000_000 / profile.fps)
        self.plane_bytes = self.width * self.height
        slot_size = (32 + self.plane_bytes * 3 // 2 + 31) & ~31
        self.offsets = tuple(96 + slot * slot_size for slot in range(3))
        self.mapping_bytes = (96 + slot_size * 3 + 4095) & ~4095

    def __enter__(self):
        try:
            with winreg.OpenKey(winreg.HKEY_CLASSES_ROOT,
                               r"CLSID\{A3FCE0F5-3493-419F-958A-ABA1250EC20B}\InprocServer32"):
                pass
        except FileNotFoundError as error:
            raise CameraError("The OBS Virtual Camera driver is missing. Install OBS Studio to add it.") from error
        self.win = ctypes.WinDLL("kernel32", use_last_error=True)
        self.win.CreateFileMappingW.argtypes = (ctypes.c_void_p, ctypes.c_void_p, ctypes.c_uint32,
                                               ctypes.c_uint32, ctypes.c_uint32, ctypes.c_wchar_p)
        self.win.CreateFileMappingW.restype = ctypes.c_void_p
        self.win.MapViewOfFile.argtypes = (ctypes.c_void_p, ctypes.c_uint32, ctypes.c_uint32,
                                          ctypes.c_uint32, ctypes.c_size_t)
        self.win.MapViewOfFile.restype = ctypes.c_void_p
        self.win.CloseHandle.argtypes = (ctypes.c_void_p,)
        self.win.UnmapViewOfFile.argtypes = (ctypes.c_void_p,)
        ctypes.set_last_error(0)
        self.handle = self.win.CreateFileMappingW(-1, None, 4, 0, self.mapping_bytes, self.MAPPING_NAME)
        error_code = ctypes.get_last_error()
        if not self.handle:
            raise ctypes.WinError(error_code)
        if error_code == 183:
            self.win.CloseHandle(self.handle)
            raise CameraError("OBS Virtual Camera is busy. Stop virtual camera output in OBS and close other camera previews before retrying.")
        self.address = self.win.MapViewOfFile(self.handle, 6, 0, 0, self.mapping_bytes)
        if not self.address:
            error_code = ctypes.get_last_error()
            self.win.CloseHandle(self.handle)
            raise ctypes.WinError(error_code)
        self.mapped = (ctypes.c_ubyte * self.mapping_bytes).from_address(self.address)
        self.index = 0
        self.HEADER.pack_into(self.mapped, 0, 0, 0, 1, *self.offsets, 0, *self.size, self.interval)
        self.planes = [
            (np.ndarray((self.height, self.width), dtype=np.uint8, buffer=self.mapped, offset=offset + 32),
             np.ndarray((self.height // 2, self.width), dtype=np.uint8, buffer=self.mapped,
                        offset=offset + 32 + self.plane_bytes))
            for offset in self.offsets
        ]
        self.convert = VideoReformatter()
        try:
            self.cuda = CudaCopy(self.address, self.mapping_bytes)
        except (OSError, AttributeError, CudaError):
            self.cuda = None
        return self

    def publish(self, frame, display):
        if (frame.width, frame.height) != self.size:
            raise CameraError(f"Expected {self.width} × {self.height}, received {frame.width} × {frame.height}.")
        start = time.perf_counter_ns()
        direct = self.cuda is not None and frame.format.name == "cuda" and frame.sw_format.name == "nv12"
        if not direct and frame.format.name != "nv12":
            frame = self.convert.reformat(frame, format="nv12", threads=2)
        converted = time.perf_counter_ns()
        self.index = (self.index + 1) & 0xFFFFFFFF
        slot = self.index % 3
        struct.pack_into("<I", self.mapped, 0, self.index)
        struct.pack_into("<Q", self.mapped, self.offsets[slot], time.perf_counter_ns())
        if direct:
            self.cuda.download(frame, self.address + self.offsets[slot] + 32, *self.size)
        else:
            for dest, src in zip(self.planes[slot], frame.planes):
                source = np.ndarray(dest.shape, dtype=np.uint8, buffer=src, strides=(src.line_size, 1))
                np.copyto(dest, source)
        struct.pack_into("<II", self.mapped, 4, self.index, 2)
        sent = time.perf_counter_ns() - converted
        if display is not None:
            display.from_nv12(*self.planes[slot])
        return converted - start, sent

    def __exit__(self, *_):
        struct.pack_into("<I", self.mapped, 8, 3)
        self.planes.clear()
        try:
            if self.cuda is not None:
                self.cuda.close()
        finally:
            self.win.UnmapViewOfFile(self.address)
            self.win.CloseHandle(self.handle)


def open_decoder(direct_cuda):
    for backend in ("cuda", "d3d11va", None):
        try:
            accelerator = HWAccel(backend, allow_software_fallback=False,
                                  is_hw_owned=direct_cuda and backend == "cuda") if backend else None
            decoder = av.CodecContext.create("hevc", "r", hwaccel=accelerator)
            decoder.thread_count = 4
            decoder.open()
            return decoder
        except (ValueError, av.FFmpegError):
            if backend is None:
                raise


def is_random_access_unit(packet):
    return any(16 <= ((match[1][0] >> 1) & 0x3F) <= 21 for match in HEVC_START_CODE.finditer(packet))


class PhoneControls:
    def __init__(self, state_changed):
        self.state_changed = state_changed
        self.pending = queue.SimpleQueue()
        self.sleeping = threading.Event()

    def frame(self, value):
        self.pending.put((FRAMING, value.pack()))

    def mirror(self, value):
        self.pending.put((MIRROR, int(bool(value))))

    def vivid(self, value):
        self.pending.put((VIVID, max(0, min(100, int(value)))))

    def setting(self, command, value):
        self.pending.put((command, int(value)))

    def photo(self, data):
        if not 0 < len(data) <= MAX_PHOTO_BYTES:
            raise ValueError("The background image is too large.")
        self.pending.put((PHOTO_UPLOAD, data))

    def motion(self, path):
        self.pending.put((MOTION_UPLOAD, Path(path)))

    def sleep(self):
        self.pending.put((PHONE_SLEEP, 0))

    def sleep_phone(self, executable):
        if self.sleeping.is_set():
            return
        self.sleeping.set()

        def send_sleep():
            try:
                adb(executable, "shell", "input", "keyevent", "KEYCODE_SLEEP", timeout=5)
            except (CameraError, OSError, subprocess.SubprocessError) as error:
                self.state_changed("notice", f"Could not turn off the phone screen. {error}")
            finally:
                self.sleeping.clear()

        threading.Thread(target=send_sleep, daemon=True, name="phone-display").start()

    def send_pending(self, sock, executable):
        while True:
            try:
                command, value = self.pending.get_nowait()
            except queue.Empty:
                return
            self.send_command(sock, executable, command, value)

    def send_command(self, sock, executable, command, value):
        if command == PHONE_SLEEP:
            self.sleep_phone(executable)
        elif command == PHOTO_UPLOAD:
            sock.sendall(CONTROL.pack(command, len(value)) + value)
        elif command == MOTION_UPLOAD:
            self.send_motion(sock, value)
        else:
            sock.sendall(CONTROL.pack(command, value))

    def send_motion(self, sock, path):
        try:
            source = path.open("rb")
        except OSError:
            self.state_changed("notice", "Could not open that GIF or MP4.")
            return
        with source:
            size = os.fstat(source.fileno()).st_size
            if not 0 < size <= MAX_MOTION_BYTES:
                self.state_changed("notice", "Choose a GIF or MP4 up to 128 MiB.")
                return
            self.state_changed("notice", "Sending background to the phone…")
            sock.sendall(CONTROL.pack(MOTION_UPLOAD, size))
            while size:
                chunk = source.read(min(size, 256 * 1024))
                if not chunk:
                    raise CameraError("The background file changed during transfer.")
                sock.sendall(chunk)
                size -= len(chunk)

    def receive(self, data, executable):
        if len(data) != CONTROL.size:
            return
        command, value = CONTROL.unpack(data)
        if command == PHONE_SLEEP:
            self.sleep_phone(executable)
        elif command == FRAMING and ((value >> 21) & 511) >= 77:
            self.state_changed("framing", Framing.unpack(value))
        elif command == PHONE_PREVIEW and value in (0, 1):
            self.state_changed("phone_preview", bool(value))
        elif command == MIRROR and value in (0, 1):
            self.state_changed("mirror", bool(value))
        elif command == VIVID and 0 <= value <= 100:
            self.state_changed("vivid", value)
        elif command in CHROMA_FIELDS and value <= CHROMA_FIELDS[command][1]:
            self.state_changed("chroma", (command, value))
        elif command == PHONE_PREVIEW_SETTING and value in (0, 1):
            self.state_changed("phone_preview_setting", bool(value))
        elif command == LOOK and value < len(LOOK_NAMES):
            self.state_changed("look", value)
        elif command == EXPOSURE and value <= 100:
            self.state_changed("exposure", value)
        elif command == PHOTO_ERROR:
            self.state_changed("notice", "Could not use that background on the phone.")


def run_stream(stopped, notify, test_seconds=None, direct_obs=False, *, controls=None, display=None,
               profile=NATIVE, framing=Framing(), lens="front", mirror=False, vivid=0,
               look=None, exposure=50, phone_preview=True, chroma=ChromaOptions()):
    if profile.token == NATIVE.token and profile.shape != "landscape":
        raise CameraError("Choose a 1080p30 mode for crop, portrait, or rotation.")
    if lens not in ("front", "rear"):
        raise ValueError("Choose the front or rear camera.")
    packed = replace(framing, editing=False).pack()
    if packed >= 1 << 31:
        packed -= 1 << 32
    if look is None:
        look = int(bool(vivid))
    executable = find_adb()
    port = None
    launched = False
    camera_output = nullcontext() if direct_obs else VirtualCamera(profile)
    with keep_pc_awake(), camera_output as virtual:
        try:
            if adb(executable, "get-state") != "device":
                raise CameraError("Connect one unlocked Android phone over USB and allow USB debugging.")
            installed = adb(executable, "shell", "dumpsys", "package", PACKAGE, required=False)
            version = re.search(r"\bversionCode=(\d+)", installed)
            if not version or int(version[1]) < 15:
                notify("Updating the Android camera app…" if version else "Installing the Android camera app…")
                package = ROOT / "Reno USB Camera.apk"
                if not package.is_file():
                    raise CameraError("Keep Reno USB Camera.apk next to the Windows app.")
                adb(executable, "install", "-r", "-g", str(package), timeout=60)
            if stopped.is_set():
                raise Stopped()
            if virtual is not None:
                notify("Preparing HEVC decoder…")
                decoder = open_decoder(virtual.cuda is not None)
                if test_seconds:
                    notify("Direct CUDA copy is available." if virtual.cuda is not None else "Using system-memory frames.")
            notify(f"Opening the {lens} camera…")
            token = secrets.token_hex(16)
            port = int(adb(executable, "forward", "tcp:0", f"localabstract:renolink-{token}").splitlines()[-1])
            response = adb(executable, "shell", "am", "start", "-W", "-S", "-n", COMPONENT,
                           "--es", "channel", token, "--es", "profile", profile.token, "--es", "shape", profile.shape,
                           "--ei", "framing", str(packed), "--es", "lens", lens, "--ez", "mirror",
                           "true" if mirror else "false", "--ei", "vivid", str(max(0, min(100, int(vivid)))),
                           "--ei", "look", str(look), "--ei", "exposure", str(exposure),
                           "--ez", "phone_preview", "true" if phone_preview else "false",
                           "--es", "chroma", chroma.wire())
            launched = True
            if "Error:" in response or "Exception" in response:
                raise CameraError(response)
            sock, clock_offset, rtt = connect(port, token, stopped, profile)
            controls = controls or PhoneControls(lambda *_: None)
            finished = threading.Event()
            send_errors = []

            def packets():
                while not stopped.is_set():
                    data, pts, encoded_ns = receive_packet(sock, stopped)
                    if pts != CONTROL_PTS:
                        return data, pts, encoded_ns
                    controls.receive(data, executable)
                raise Stopped()

            def send_controls():
                try:
                    while not (finished.is_set() or stopped.is_set()):
                        try:
                            command, value = controls.pending.get(timeout=.1)
                        except queue.Empty:
                            continue
                        controls.send_command(sock, executable, command, value)
                        controls.send_pending(sock, executable)
                except (OSError, CameraError) as error:
                    if not (finished.is_set() or stopped.is_set()):
                        send_errors.append(error)
                        try:
                            sock.shutdown(socket.SHUT_RDWR)
                        except OSError:
                            pass

            with sock:
                writer = threading.Thread(target=send_controls, name="phone-controls")
                writer.start()
                try:
                    if direct_obs:
                        send_to_obs(packets, stopped, notify, clock_offset, test_seconds, display, profile)
                    else:
                        receive_frames(packets, decoder, virtual, stopped, notify, clock_offset, rtt, test_seconds, display)
                except (OSError, CameraError):
                    if send_errors:
                        raise send_errors[0]
                    raise
                finally:
                    finished.set()
                    try:
                        sock.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    writer.join()
        finally:
            if launched:
                adb(executable, "shell", "am", "force-stop", PACKAGE, timeout=4, required=False)
            if port is not None:
                adb(executable, "forward", "--remove", f"tcp:{port}", timeout=4, required=False)


def receive_packet(sock, stopped):
    length, pts, encoded_ns = FRAME_HEADER.unpack(receive(sock, FRAME_HEADER.size, stopped))
    if not 0 < length <= 8 * 1024 * 1024:
        raise CameraError("Received an invalid HEVC packet.")
    return receive(sock, length, stopped), pts, encoded_ns


def send_to_obs(packets, stopped, notify, clock_offset, test_seconds, display, profile):
    frames = deque(maxlen=120)
    ages = deque(maxlen=120)
    first_pts = None
    last_report = time.monotonic()
    start = None
    config = bytearray()
    preview = ObsPreview(display, lambda: open_decoder(False)) if display is not None else nullcontext()
    with preview as viewer, av.open(OBS_INPUT + "?pkt_size=1316", "w", format="mpegts",
                                     options={"flush_packets": "1", "mpegts_flags": "resend_headers"}) as output:
        width, height = profile.size
        track = output.add_mux_stream("hevc", rate=profile.fps, width=width, height=height, time_base=US)
        while not stopped.is_set():
            data, pts, encoded_ns = packets()
            if pts == 0:
                config = data
                continue
            key = is_random_access_unit(data)
            if first_pts is None:
                if not key:
                    continue
                first_pts = pts
            coded = config + data if config and key else data
            packet = av.Packet(coded)
            packet.pts = packet.dts = pts - first_pts
            packet.time_base = US
            packet.is_keyframe = key
            packet.stream = track
            output.mux(packet)
            if viewer is not None:
                viewer.offer(coded, key)
            frames.append(pts)
            ages.append((time.perf_counter_ns() - encoded_ns - clock_offset) / 1e6)
            now = time.monotonic()
            if start is None:
                start = now
                notify("Live · OBS Media Source")
            if len(frames) > 1 and now - last_report > 1:
                fps = (len(frames) - 1) * 1e6 / (frames[-1] - frames[0])
                notify(f"{fps:.1f} fps sent · {statistics.median(ages):.0f} ms to OBS input")
                last_report = now
            if test_seconds and now - start >= test_seconds:
                return


def receive_frames(packets, decoder, virtual, stopped, notify, clock_offset, rtt, test_seconds, display):
    # Decode every access unit. Bound the queue after decoding so the virtual camera stays live
    # if a Windows consumer temporarily delays the frame copy.
    ready = queue.Queue(maxsize=2)
    finished = threading.Event()
    lock = threading.Lock()
    published = deque(maxlen=120)
    errors = queue.SimpleQueue()

    def publish_frames():
        try:
            while not finished.is_set():
                try:
                    frame, encoded_ns = ready.get(timeout=0.1)
                except queue.Empty:
                    continue
                convert_ns, send_ns = virtual.publish(frame, display)
                publish_ns = time.perf_counter_ns()
                age = (publish_ns - encoded_ns - clock_offset) / 1e6
                with lock:
                    published.append((publish_ns, age, convert_ns, send_ns))
        except Exception as error:
            errors.put(error)

    publisher = threading.Thread(target=publish_frames)
    publisher.start()
    config = bytearray()
    latest_config = bytearray()
    seeking_keyframe = False
    source_times = deque(maxlen=120)
    encoded_times = {}
    last_report = time.monotonic()
    first_output = None
    decode_costs = deque(maxlen=120)
    try:
        while not stopped.is_set():
            if not errors.empty():
                raise errors.get()
            data, pts, encoded_ns = packets()
            if pts == 0:
                config = data
                latest_config = data.copy()
                continue
            source_times.append(pts)
            age_ns = time.perf_counter_ns() - encoded_ns - clock_offset
            if first_output is not None and age_ns > 115_000_000 and not seeking_keyframe:
                decoder.flush_buffers()
                encoded_times.clear()
                seeking_keyframe = True
            if seeking_keyframe:
                if age_ns > 80_000_000 or not is_random_access_unit(data):
                    continue
                config = latest_config.copy()
                seeking_keyframe = False
            encoded_times[pts] = encoded_ns
            if len(encoded_times) > 120:
                del encoded_times[next(iter(encoded_times))]
            packet = av.Packet(config + data if config else data)
            config.clear()
            packet.pts = pts
            packet.time_base = US
            decode_start = time.perf_counter_ns()
            decoded = decoder.decode(packet)
            decode_costs.append(time.perf_counter_ns() - decode_start)
            for frame in decoded:
                timestamp = encoded_times.pop(frame.pts, encoded_ns)
                if ready.full():
                    try:
                        ready.get_nowait()
                    except queue.Empty:
                        pass
                ready.put_nowait((frame, timestamp))

            now = time.monotonic()
            if first_output is None or now - last_report >= 1:
                with lock:
                    samples = list(published)
                if samples and first_output is None:
                    first_output = now
                    notify(f"Live · {virtual.width} × {virtual.height}")
                if (len(samples) >= 2 and len(source_times) >= 2 and first_output is not None
                        and now - first_output >= 2 and now - last_report >= 1):
                    capture_fps = (len(source_times) - 1) * 1e6 / (source_times[-1] - source_times[0])
                    output_fps = (len(samples) - 1) * 1e9 / (samples[-1][0] - samples[0][0])
                    mode = "GPU" if decoder.is_hwaccel else "CPU"
                    ages = [sample[1] for sample in samples if 0 <= sample[1] < 5_000]
                    latency = f" · {statistics.median(ages):.0f} ms to webcam" if ages else ""
                    notify(f"{output_fps:.1f} fps delivered · {capture_fps:.1f} fps captured · {mode}{latency}")
                    if test_seconds:
                        timing = [statistics.mean(values) / 1e6 for values in (
                            decode_costs, [sample[2] for sample in samples], [sample[3] for sample in samples]
                        )]
                        notify("Stage avg ms, decode/convert/camera: " + "/".join(f"{value:.1f}" for value in timing))
                        if ages:
                            notify(f"Camera latency median: {statistics.median(ages):.1f} ms "
                                   f"(encoder output to Windows, RTT {rtt:.1f} ms)")
                    last_report = now
            if test_seconds and first_output and now - first_output >= test_seconds:
                return
    finally:
        finished.set()
        publisher.join()



if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--test-seconds", type=float)
    parser.add_argument("--direct-obs", action="store_true")
    arguments = parser.parse_args()
    if arguments.test_seconds:
        run_stream(threading.Event(), lambda value: print(value, flush=True), arguments.test_seconds, arguments.direct_obs)
    else:
        from desktop_ui import run_window

        run_window()
