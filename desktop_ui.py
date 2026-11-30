import queue
import subprocess
import threading

import av

from cuda_copy import CudaError
from desktop_preview import DesktopPreview
from reno_camera import CameraError, GREEN_SCREEN, NATIVE, OBS_INPUT, PhoneControls, Stopped, run_stream, sleep_pc_display


def run_window():
    import tkinter as tk
    from tkinter import ttk

    window = tk.Tk()
    window.title("Reno USB Camera")
    window.geometry("640x650")
    window.minsize(570, 625)
    window.configure(background="#eef1f5")
    content = tk.Frame(window, bg="#eef1f5", padx=26, pady=23)
    content.pack(fill="both", expand=True)
    tk.Label(content, text="Reno USB Camera", font=("Segoe UI", 22, "bold"), fg="#102538", bg="#eef1f5").pack(anchor="w")
    profile_info = tk.StringVar(value="Front camera · 3840 × 2160 · 60 fps target")
    tk.Label(content, textvariable=profile_info, font=("Segoe UI", 11), fg="#405466", bg="#eef1f5").pack(anchor="w", pady=(3, 8))
    events = queue.SimpleQueue()
    status = tk.StringVar(value="Connect your Reno14 with a USB data cable.")
    tk.Label(content, textvariable=status, wraplength=530, justify="left", anchor="w", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(fill="x")

    capture_row = tk.Frame(content, bg="#eef1f5")
    capture_row.pack(anchor="w", pady=(8, 0))
    tk.Label(capture_row, text="Capture mode", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(side="left", padx=(0, 8))
    profiles = {"Camera · 4K60": NATIVE, "Green screen · 1080p30": GREEN_SCREEN}
    capture_mode = tk.StringVar(value=next(iter(profiles)))
    capture_picker = ttk.Combobox(capture_row, textvariable=capture_mode, state="readonly", width=24, values=tuple(profiles))
    capture_picker.pack(side="left")
    row = tk.Frame(content, bg="#eef1f5")
    row.pack(anchor="w", pady=(8, 8))
    output = tk.StringVar(value="Windows webcam")
    hint = tk.StringVar(value="Select OBS Virtual Camera in your Windows app.")
    outputs = ttk.Combobox(row, textvariable=output, state="readonly", width=18,
                           values=("Windows webcam", "Direct OBS feed"))
    outputs.pack(side="left", padx=(0, 8))

    display = DesktopPreview()
    show_preview = tk.BooleanVar(value=True)
    viewport = tk.Frame(content, height=278, background="#102538")
    viewport.pack(fill="x", pady=(0, 7))
    viewport.pack_propagate(False)
    frame_view = tk.Label(viewport, text="Waiting for the camera", font=("Segoe UI", 11),
                          background="#102538", foreground="#eef1f5")
    frame_view.pack(expand=True)

    crop_amount = tk.DoubleVar(value=100)
    crop_caption = tk.StringVar(value="Center crop · 100%")
    crop_row = tk.Frame(content, bg="#eef1f5")
    crop_row.pack(fill="x", pady=(2, 7))
    tk.Label(crop_row, textvariable=crop_caption, font=("Segoe UI", 10), fg="#102538",
             bg="#eef1f5", width=19, anchor="w").pack(side="left")
    crop_slider = ttk.Scale(crop_row, from_=40, to=100, variable=crop_amount, state="disabled",
                            command=lambda value: crop_caption.set(f"Center crop · {round(float(value))}%"))
    crop_slider.pack(side="left", expand=True, fill="x", padx=(0, 8))
    screen_controls = tk.Frame(content, bg="#eef1f5")
    screen_controls.pack(fill="x", pady=(1, 7))

    stop = threading.Event()
    controls = None
    job = None
    closing = False
    failed = False
    live = False
    dragging_crop = False

    def set_live(value):
        nonlocal live
        live = value
        state = "normal" if value else "disabled"
        for widget in (crop_slider, reset_crop, phone_screen, pc_screen):
            widget.config(state=state)

    def refresh_preview():
        if show_preview.get() and job is not None and job.is_alive():
            display.enabled.set()
            frame_view.config(text="Waiting for the camera", image="")
        else:
            display.enabled.clear()
            display.clear()
            label = "Preview hidden" if not show_preview.get() else "Waiting for the camera"
            frame_view.config(text=label, image="")
        frame_view.image = None

    def apply_crop(_event=None):
        nonlocal dragging_crop
        dragging_crop = False
        if live and controls:
            controls.crop(round(crop_amount.get()))

    def begin_crop(_event):
        nonlocal dragging_crop
        dragging_crop = live

    def restore_crop():
        crop_amount.set(100)
        crop_caption.set("Center crop · 100%")
        apply_crop()

    def turn_off_pc():
        def sleep():
            try:
                sleep_pc_display(window.winfo_id())
            except OSError as error:
                status.set(f"Could not turn off the PC screen. {error}")

        status.set("Turning off the PC screen. Move the mouse or press a key to wake it.")
        window.after(850, sleep)

    def worker(direct_obs, phone_controls, profile):
        try:
            run_stream(stop, lambda message: events.put(("status", message)), direct_obs=direct_obs,
                       controls=phone_controls, display=display, profile=profile)
        except Stopped:
            pass
        except (CameraError, CudaError, OSError, ValueError, subprocess.SubprocessError, av.FFmpegError) as error:
            if not stop.is_set():
                events.put(("error", str(error)))
        finally:
            events.put(("done", ""))

    def start():
        nonlocal job, failed, controls
        if job and job.is_alive():
            return
        failed = False
        stop.clear()
        status.set("Checking USB connection…")
        start_button.config(state="disabled")
        stop_button.config(state="normal")
        outputs.config(state="disabled")
        capture_picker.config(state="disabled")
        display.error = None
        display.next_frame = 0.0
        controls = PhoneControls(lambda kind, value: events.put((kind, value)))
        job = threading.Thread(target=worker, args=(output.get() == "Direct OBS feed", controls, profiles[capture_mode.get()]))
        job.start()
        refresh_preview()

    def request_stop():
        stop.set()
        set_live(False)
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
        nonlocal failed, job
        while not events.empty():
            kind, message = events.get()
            if kind == "error":
                failed = True
                status.set(message)
            elif kind == "status" and not stop.is_set():
                status.set(message)
            elif kind == "notice":
                status.set(message)
            elif kind == "crop" and not stop.is_set():
                set_live(True)
                if not dragging_crop:
                    crop_amount.set(message)
                    crop_caption.set(f"Center crop · {message}%")
            elif kind == "done":
                job = None
                if closing:
                    window.destroy()
                    return
                start_button.config(state="normal")
                stop_button.config(state="disabled")
                outputs.config(state="readonly")
                capture_picker.config(state="readonly")
                set_live(False)
                refresh_preview()
                if not failed:
                    status.set("Camera stopped.")
        if display.enabled.is_set():
            if display.error:
                frame_view.config(text="PC preview unavailable", image="")
            else:
                try:
                    data = display.images.get_nowait()
                except queue.Empty:
                    pass
                else:
                    frame_view.image = tk.PhotoImage(data=data, format="PPM")
                    frame_view.config(image=frame_view.image, text="")
        window.after(60, poll)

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
        if profiles[capture_mode.get()] == GREEN_SCREEN:
            hint.set(hint.get() + " Adjust the key and edges on the phone.")

    def change_profile(event):
        profile = profiles[capture_mode.get()]
        width, height = profile.size
        profile_info.set(f"Front camera · {width} × {height} · {profile.fps} fps target")
        change_output(event)

    outputs.bind("<<ComboboxSelected>>", change_output)
    capture_picker.bind("<<ComboboxSelected>>", change_profile)
    crop_slider.bind("<ButtonPress-1>", begin_crop, add="+")
    crop_slider.bind("<ButtonRelease-1>", apply_crop, add="+")
    crop_slider.bind("<KeyRelease>", apply_crop, add="+")
    reset_crop = ttk.Button(crop_row, text="Reset crop", state="disabled", command=restore_crop)
    reset_crop.pack(side="left")
    tk.Checkbutton(screen_controls, text="Show PC preview", variable=show_preview, command=refresh_preview,
                   background="#eef1f5", activebackground="#eef1f5").pack(side="left", padx=(0, 10))
    phone_screen = ttk.Button(screen_controls, text="Phone screen off", state="disabled",
                              command=lambda: controls.sleep() if live and controls else None)
    phone_screen.pack(side="left", padx=(0, 8))
    pc_screen = ttk.Button(screen_controls, text="PC screen off", state="disabled", command=turn_off_pc)
    pc_screen.pack(side="left")
    tk.Label(content, textvariable=hint, wraplength=530, justify="left", font=("Segoe UI", 10),
             fg="#405466", bg="#eef1f5").pack(anchor="w")
    window.protocol("WM_DELETE_WINDOW", close)
    window.after(80, poll)
    window.mainloop()


if __name__ == "__main__":
    run_window()
