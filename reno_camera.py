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
from contextlib import nullcontext
from fractions import Fraction

import av
import numpy as np
from av.codec.hwaccel import HWAccel
from av.video.reformatter import VideoReformatter

from cuda_copy import CudaCopy, CudaError


SOURCE = Path(__file__).resolve().parent
ROOT = SOURCE.parent if SOURCE.name == "source" else SOURCE
PLUGCAM = Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Plugcam" / "resources"
PACKAGE = "org.usbcamera.renolink"
COMPONENT = f"{PACKAGE}/.CameraActivity"
HANDSHAKE = struct.Struct(">4sIIIQ")
FRAME_HEADER = struct.Struct(">IQQ")
SIZE = (3840, 2160)
US = Fraction(1, 1_000_000)
HEVC_START_CODE = re.compile(b"\x00\x00\x00?\x01(.)", re.DOTALL)
OBS_INPUT = "udp://127.0.0.1:48914"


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


def connect(port, token, stopped):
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
        if magic != b"RNO2" or (width, height) != SIZE:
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
    WIDTH, HEIGHT = SIZE
    PLANE_BYTES = WIDTH * HEIGHT
    SLOT_BYTES = 32 + PLANE_BYTES * 3 // 2
    OFFSETS = (96, 96 + SLOT_BYTES, 96 + SLOT_BYTES * 2)
    MAPPING_BYTES = (96 + SLOT_BYTES * 3 + 4095) & ~4095
    HEADER = struct.Struct("<9I4xQ32x")
    MAPPING_NAME = "OBSVirtualCamVideo"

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
        self.handle = self.win.CreateFileMappingW(-1, None, 4, 0, self.MAPPING_BYTES, self.MAPPING_NAME)
        error_code = ctypes.get_last_error()
        if not self.handle:
            raise ctypes.WinError(error_code)
        if error_code == 183:
            self.win.CloseHandle(self.handle)
            raise CameraError("OBS Virtual Camera is busy. Stop virtual camera output in OBS and close other camera previews before retrying.")
        self.address = self.win.MapViewOfFile(self.handle, 6, 0, 0, self.MAPPING_BYTES)
        if not self.address:
            error_code = ctypes.get_last_error()
            self.win.CloseHandle(self.handle)
            raise ctypes.WinError(error_code)
        self.mapped = (ctypes.c_ubyte * self.MAPPING_BYTES).from_address(self.address)
        self.index = 0
        self.HEADER.pack_into(self.mapped, 0, 0, 0, 1, *self.OFFSETS, 0, *SIZE, 166_667)
        self.planes = [
            (np.ndarray((self.HEIGHT, self.WIDTH), dtype=np.uint8, buffer=self.mapped, offset=offset + 32),
             np.ndarray((self.HEIGHT // 2, self.WIDTH), dtype=np.uint8, buffer=self.mapped,
                        offset=offset + 32 + self.PLANE_BYTES))
            for offset in self.OFFSETS
        ]
        self.convert = VideoReformatter()
        try:
            self.cuda = CudaCopy(self.address, self.MAPPING_BYTES)
        except (OSError, AttributeError, CudaError):
            self.cuda = None
        return self

    def publish(self, frame):
        if (frame.width, frame.height) != SIZE:
            raise CameraError(f"Expected 3840 × 2160, received {frame.width} × {frame.height}.")
        start = time.perf_counter_ns()
        direct = self.cuda is not None and frame.format.name == "cuda" and frame.sw_format.name == "nv12"
        if not direct and frame.format.name != "nv12":
            frame = self.convert.reformat(frame, format="nv12", threads=2)
        converted = time.perf_counter_ns()
        self.index = (self.index + 1) & 0xFFFFFFFF
        slot = self.index % 3
        struct.pack_into("<I", self.mapped, 0, self.index)
        struct.pack_into("<Q", self.mapped, self.OFFSETS[slot], time.perf_counter_ns())
        if direct:
            self.cuda.download(frame, self.address + self.OFFSETS[slot] + 32, *SIZE)
        else:
            for dest, src in zip(self.planes[slot], frame.planes):
                source = np.ndarray(dest.shape, dtype=np.uint8, buffer=src, strides=(src.line_size, 1))
                np.copyto(dest, source)
        struct.pack_into("<II", self.mapped, 4, self.index, 2)
        return converted - start, time.perf_counter_ns() - converted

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


def run_stream(stopped, notify, test_seconds=None, direct_obs=False):
    executable = find_adb()
    port = None
    launched = False
    camera_output = nullcontext() if direct_obs else VirtualCamera()
    with camera_output as virtual:
        try:
            if adb(executable, "get-state") != "device":
                raise CameraError("Connect one unlocked Android phone over USB and allow USB debugging.")
            if not adb(executable, "shell", "pm", "path", PACKAGE, required=False).startswith("package:"):
                notify("Installing the Android camera app…")
                package = ROOT / "Reno USB Camera.apk"
                if not package.is_file():
                    raise CameraError("Keep Reno USB Camera.apk next to the Windows app.")
                adb(executable, "install", "-g", str(package), timeout=60)
            if stopped.is_set():
                raise Stopped()
            if virtual is not None:
                notify("Preparing HEVC decoder…")
                decoder = open_decoder(virtual.cuda is not None)
                if test_seconds:
                    notify("Direct CUDA copy is available." if virtual.cuda is not None else "Using system-memory frames.")
            notify("Opening the front camera…")
            token = secrets.token_hex(16)
            port = int(adb(executable, "forward", "tcp:0", f"localabstract:renolink-{token}").splitlines()[-1])
            response = adb(executable, "shell", "am", "start", "-W", "-S", "-n", COMPONENT, "--es", "channel", token)
            launched = True
            if "Error:" in response or "Exception" in response:
                raise CameraError(response)
            sock, clock_offset, rtt = connect(port, token, stopped)
            with sock:
                if direct_obs:
                    send_to_obs(sock, stopped, notify, clock_offset, test_seconds)
                else:
                    receive_frames(sock, decoder, virtual, stopped, notify, clock_offset, rtt, test_seconds)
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


def send_to_obs(sock, stopped, notify, clock_offset, test_seconds):
    frames = deque(maxlen=120)
    ages = deque(maxlen=120)
    first_pts = None
    last_report = time.monotonic()
    start = None
    config = bytearray()
    with av.open(OBS_INPUT + "?pkt_size=1316", "w", format="mpegts",
                 options={"flush_packets": "1", "mpegts_flags": "resend_headers"}) as output:
        track = output.add_mux_stream("hevc", rate=60, width=SIZE[0], height=SIZE[1], time_base=US)
        while not stopped.is_set():
            data, pts, encoded_ns = receive_packet(sock, stopped)
            if pts == 0:
                config = data
                continue
            key = is_random_access_unit(data)
            if first_pts is None:
                if not key:
                    continue
                first_pts = pts
            packet = av.Packet(config + data if config and key else data)
            packet.pts = packet.dts = pts - first_pts
            packet.time_base = US
            packet.is_keyframe = key
            packet.stream = track
            output.mux(packet)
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


def receive_frames(sock, decoder, virtual, stopped, notify, clock_offset, rtt, test_seconds):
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
                convert_ns, send_ns = virtual.publish(frame)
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
            data, pts, encoded_ns = receive_packet(sock, stopped)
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
                    notify("Live · 3840 × 2160")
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


def run_window():
    import tkinter as tk
    from tkinter import ttk

    window = tk.Tk()
    window.title("Reno USB Camera")
    window.geometry("550x310")
    window.minsize(530, 310)
    window.configure(background="#eef1f5")
    content = tk.Frame(window, bg="#eef1f5", padx=26, pady=23)
    content.pack(fill="both", expand=True)
    tk.Label(content, text="Reno USB Camera", font=("Segoe UI", 22, "bold"), fg="#102538", bg="#eef1f5").pack(anchor="w")
    tk.Label(content, text="Front camera  ·  3840 × 2160  ·  60 fps target", font=("Segoe UI", 11), fg="#405466", bg="#eef1f5").pack(anchor="w", pady=(3, 14))
    events = queue.SimpleQueue()
    status = tk.StringVar(value="Connect your Reno14 with a USB data cable.")
    tk.Label(content, textvariable=status, wraplength=458, justify="left", anchor="w", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(fill="x")
    row = tk.Frame(content, bg="#eef1f5")
    row.pack(anchor="w", pady=(14, 8))
    output = tk.StringVar(value="Windows webcam")
    hint = tk.StringVar(value="Select OBS Virtual Camera in your Windows app.")
    outputs = ttk.Combobox(content, textvariable=output, state="readonly", width=25,
                           values=("Windows webcam", "Direct OBS feed"))
    outputs.pack(anchor="w", pady=(0, 9))
    stop = threading.Event()
    job = None
    closing = False
    failed = False

    def worker(direct_obs):
        try:
            run_stream(stop, lambda message: events.put(("status", message)), direct_obs=direct_obs)
        except Stopped:
            pass
        except (CameraError, CudaError, OSError, ValueError, subprocess.SubprocessError, av.FFmpegError) as error:
            if not stop.is_set():
                events.put(("error", str(error)))
        finally:
            events.put(("done", ""))

    def start():
        nonlocal job, failed
        if job and job.is_alive():
            return
        failed = False
        stop.clear()
        status.set("Checking USB connection…")
        start_button.config(state="disabled")
        stop_button.config(state="normal")
        outputs.config(state="disabled")
        job = threading.Thread(target=worker, args=(output.get() == "Direct OBS feed",))
        job.start()

    def request_stop():
        stop.set()
        stop_button.config(state="disabled")
        status.set("Stopping camera…")

    def close():
        nonlocal closing
        if job and job.is_alive():
            closing = True
            request_stop()
        else:
            window.destroy()

    def poll():
        nonlocal failed
        while not events.empty():
            kind, message = events.get()
            if kind == "error":
                failed = True
                status.set(message)
            elif kind == "status" and not stop.is_set():
                status.set(message)
            elif kind == "done":
                if closing:
                    window.destroy()
                    return
                start_button.config(state="normal")
                stop_button.config(state="disabled")
                outputs.config(state="readonly")
                if not failed:
                    status.set("Camera stopped.")
        window.after(80, poll)

    start_button = ttk.Button(row, text="Start camera", command=start)
    start_button.pack(side="left", padx=(0, 8))
    stop_button = ttk.Button(row, text="Stop", state="disabled", command=request_stop)
    stop_button.pack(side="left")

    def copy_input():
        window.clipboard_clear()
        window.clipboard_append(OBS_INPUT)

    copy_button = ttk.Button(row, text="Copy OBS input", command=copy_input)

    def change_output(_):
        if output.get() == "Direct OBS feed":
            hint.set("Add a Media Source in OBS and paste the copied input.")
            copy_button.pack(side="left", padx=(8, 0))
        else:
            hint.set("Select OBS Virtual Camera in your Windows app.")
            copy_button.pack_forget()

    outputs.bind("<<ComboboxSelected>>", change_output)
    tk.Label(content, textvariable=hint, wraplength=472, justify="left", font=("Segoe UI", 10),
             fg="#405466", bg="#eef1f5").pack(anchor="w")
    window.protocol("WM_DELETE_WINDOW", close)
    window.after(80, poll)
    window.mainloop()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--test-seconds", type=float)
    parser.add_argument("--direct-obs", action="store_true")
    arguments = parser.parse_args()
    if arguments.test_seconds:
        run_stream(threading.Event(), lambda value: print(value, flush=True), arguments.test_seconds, arguments.direct_obs)
    else:
        run_window()
