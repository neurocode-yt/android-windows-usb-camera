import queue
import subprocess
import threading
from dataclasses import replace

import av

from cuda_copy import CudaError
from desktop_crop import PreviewCanvas
from desktop_preview import DesktopPreview
from framing import Framing
from reno_camera import CAMERA, CameraError, GREEN_SCREEN, NATIVE, OBS_INPUT, PhoneControls, Stopped, run_stream, sleep_pc_display


def run_window():
    import tkinter as tk
    from tkinter import ttk

    window = tk.Tk()
    window.title("Reno USB Camera")
    window.geometry("655x690")
    window.minsize(595, 665)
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
    native_mode = "Camera · 4K60"
    framed_mode = "Camera · 1080p30"
    profiles = {native_mode: NATIVE, framed_mode: CAMERA, "Green screen · 1080p30": GREEN_SCREEN}
    capture_mode = tk.StringVar(value=next(iter(profiles)))
    capture_picker = ttk.Combobox(capture_row, textvariable=capture_mode, state="readonly", width=24, values=tuple(profiles))
    capture_picker.pack(side="left")
    tk.Label(capture_row, text="Frame", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(side="left", padx=(12, 8))
    shapes = {"Landscape 16:9": "landscape", "Portrait 9:16": "portrait", "Square 1:1": "square"}
    shape = tk.StringVar(value=next(iter(shapes)))
    shape_picker = ttk.Combobox(capture_row, textvariable=shape, state="readonly", width=16, values=tuple(shapes))
    shape_picker.pack(side="left")
    tk.Label(capture_row, text="Lens", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(side="left", padx=(12, 8))
    lens = tk.StringVar(value="Front")
    lens_picker = ttk.Combobox(capture_row, textvariable=lens, state="readonly", width=7, values=("Front", "Rear"))
    lens_picker.pack(side="left")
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
    frame_view = PreviewCanvas(viewport, lambda value: set_framing(value))
    frame_view.pack(expand=True, fill="both")

    crop_row = tk.Frame(content, bg="#eef1f5")
    crop_row.pack(fill="x", pady=(2, 7))
    angle = tk.StringVar(value="0°")
    turn_left = ttk.Button(crop_row, text="Rotate left", command=lambda: rotate(-1))
    turn_left.pack(side="left")
    tk.Label(crop_row, textvariable=angle, font=("Segoe UI", 10), fg="#102538",
             bg="#eef1f5", width=5).pack(side="left")
    turn_right = ttk.Button(crop_row, text="Rotate right", command=lambda: rotate(1))
    turn_right.pack(side="left", padx=(0, 6))
    auto = ttk.Button(crop_row, text="Auto upright", command=lambda: set_framing(replace(framing, automatic=True)))
    auto.pack(side="left", padx=(0, 10))
    edit_crop = ttk.Button(crop_row, text="Edit square crop",
                           command=lambda: set_framing(replace(framing, editing=not framing.editing,
                                                               cropped=framing.editing or framing.cropped)))
    reset_crop = ttk.Button(crop_row, text="Reset square",
                            command=lambda: set_framing(replace(framing, x=.5, y=.5, size=1) if framing.editing
                                                        else replace(framing, cropped=False)))
    effects_row = tk.Frame(content, bg="#eef1f5")
    effects_row.pack(fill="x", pady=(0, 7))
    mirrored = tk.BooleanVar(value=False)
    mirror_box = ttk.Checkbutton(effects_row, text="Mirror video", variable=mirrored, command=lambda: change_mirror())
    mirror_box.pack(side="left", padx=(0, 15))
    vivid = tk.DoubleVar(value=0)
    vivid_text = tk.StringVar(value="Vivid · 0%")
    ttk.Label(effects_row, textvariable=vivid_text, width=14, background="#eef1f5").pack(side="left")
    vivid_scale = ttk.Scale(effects_row, from_=0, to=100, variable=vivid, command=lambda value: change_vivid(value))
    vivid_scale.pack(side="left", fill="x", expand=True)
    screen_controls = tk.Frame(content, bg="#eef1f5")
    screen_controls.pack(fill="x", pady=(1, 7))

    stop = threading.Event()
    controls = None
    job = None
    closing = False
    failed = False
    live = False
    dragging_vivid = False
    framing = Framing(automatic=True)

    def selected_profile():
        return profiles[capture_mode.get()].with_shape(shapes[shape.get()])

    def set_live(value):
        nonlocal live
        live = value
        state = "normal" if value else "disabled"
        for widget in (phone_screen, pc_screen):
            widget.config(state=state)
        refresh_framing()

    def refresh_preview():
        if show_preview.get() and job is not None and job.is_alive():
            display.enabled.set()
            frame_view.show_message("Waiting for the camera")
        else:
            display.enabled.clear()
            display.clear()
            label = "Preview hidden" if not show_preview.get() else "Waiting for the camera"
            frame_view.show_message(label)
        refresh_framing()

    def refresh_framing():
        angle.set(f"{framing.quarter_turns * 90}°")
        frame_view.set_framing(framing)
        square = selected_profile().shape == "square"
        adjustable = capture_mode.get() != native_mode
        can_turn = job is None or (live and adjustable)
        for button in (turn_left, turn_right):
            button.config(state="normal" if can_turn else "disabled")
        auto.config(state="normal" if can_turn and adjustable and not framing.automatic else "disabled")
        for widget in (mirror_box, vivid_scale):
            widget.config(state="normal" if can_turn and adjustable else "disabled")
        if adjustable:
            if not edit_crop.winfo_manager():
                edit_crop.pack(side="left", padx=(0, 8))
            edit_crop.config(text="Apply crop" if framing.editing else "Edit square crop",
                             state="normal" if live and (show_preview.get() or framing.editing) else "disabled")
        else:
            edit_crop.pack_forget()
        if live and (framing.editing or (framing.cropped and not square)):
            reset_crop.config(text="Reset square" if framing.editing else "Clear crop")
            if not reset_crop.winfo_manager():
                reset_crop.pack(side="left")
        else:
            reset_crop.pack_forget()
        change_output(None)

    def set_framing(value):
        nonlocal framing
        framing = value
        refresh_framing()
        if live and controls:
            controls.frame(framing)

    def rotate(direction):
        if capture_mode.get() == native_mode:
            capture_mode.set(framed_mode)
            change_profile(None)
        set_framing(replace(framing.rotate(direction, mirrored.get()), automatic=False))

    def change_mirror():
        if live and controls:
            controls.mirror(mirrored.get())
        else:
            set_framing(replace(framing, x=1 - framing.x))

    def mark_vivid_drag(value):
        nonlocal dragging_vivid
        dragging_vivid = value

    def change_vivid(value):
        strength = round(float(value))
        vivid_text.set(f"Vivid · {strength}%")
        if live and controls:
            controls.vivid(strength)

    def turn_off_pc():
        def sleep():
            try:
                sleep_pc_display(window.winfo_id())
            except OSError as error:
                status.set(f"Could not turn off the PC screen. {error}")

        status.set("Turning off the PC screen. Move the mouse or press a key to wake it.")
        window.after(850, sleep)

    def worker(direct_obs, phone_controls, profile, initial, selected_lens, initial_mirror, initial_vivid):
        try:
            run_stream(stop, lambda message: events.put(("status", message)), direct_obs=direct_obs,
                       controls=phone_controls, display=display, profile=profile, framing=initial,
                       lens=selected_lens, mirror=initial_mirror, vivid=initial_vivid)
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
        shape_picker.config(state="disabled")
        lens_picker.config(state="disabled")
        display.error = None
        display.next_frame = 0.0
        controls = PhoneControls(lambda kind, value: events.put((kind, value)))
        job = threading.Thread(target=worker, args=(output.get() == "Direct OBS feed", controls, selected_profile(),
                                                   framing, lens.get().lower(), mirrored.get(), round(vivid.get())))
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
        nonlocal failed, job, framing
        while not events.empty():
            kind, message = events.get()
            if kind == "error":
                failed = True
                status.set(message)
            elif kind == "status" and not stop.is_set():
                status.set(message)
            elif kind == "notice":
                status.set(message)
            elif kind == "framing" and not stop.is_set():
                if capture_mode.get() != native_mode:
                    framing = message
                set_live(True)
            elif kind == "mirror" and live and capture_mode.get() != native_mode:
                mirrored.set(message)
            elif kind == "vivid" and live and capture_mode.get() != native_mode and not dragging_vivid:
                vivid.set(message)
                vivid_text.set(f"Vivid · {message}%")
            elif kind == "done":
                job = None
                framing = replace(framing, editing=False)
                if closing:
                    window.destroy()
                    return
                start_button.config(state="normal")
                stop_button.config(state="disabled")
                outputs.config(state="readonly")
                capture_picker.config(state="readonly")
                shape_picker.config(state="readonly")
                lens_picker.config(state="readonly")
                set_live(False)
                refresh_preview()
                if not failed:
                    status.set("Camera stopped.")
        if display.enabled.is_set():
            if display.error:
                frame_view.show_message("PC preview unavailable")
            else:
                try:
                    data = display.images.get_nowait()
                except queue.Empty:
                    pass
                else:
                    frame_view.show_frame(data)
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
            if selected_profile().shape == "portrait":
                hint.set("Open OBS Virtual Camera after the portrait feed goes live.")
        if profiles[capture_mode.get()] == GREEN_SCREEN:
            hint.set(hint.get() + " Adjust the key and edges on the phone.")
        elif capture_mode.get() == native_mode:
            hint.set(hint.get() + " Choose a 1080p30 mode for framing and effects.")
        if framing.editing:
            hint.set("Drag inside the square to move it or drag a corner to resize. Apply crop to finish.")

    def change_profile(event):
        if capture_mode.get() == native_mode:
            shape.set(next(iter(shapes)))
        profile = selected_profile()
        width, height = profile.size
        profile_info.set(f"{lens.get()} camera · {width} × {height} · {profile.fps} fps target")
        preview_height = (min(420, max(display.HEIGHT, window.winfo_screenheight() - 490))
                          if profile.shape == "portrait" else display.HEIGHT)
        if display.max_height != preview_height:
            display.max_height = preview_height
            viewport.configure(height=preview_height + 8)
            window.geometry(f"{max(window.winfo_width(), 595)}x{690 + preview_height - display.HEIGHT}")
        refresh_framing()

    def change_shape(event):
        selected = selected_profile().shape
        if selected != "landscape" and capture_mode.get() == native_mode:
            capture_mode.set(framed_mode)
        refresh_framing()
        change_profile(event)

    outputs.bind("<<ComboboxSelected>>", change_output)
    capture_picker.bind("<<ComboboxSelected>>", change_profile)
    shape_picker.bind("<<ComboboxSelected>>", change_shape)
    lens_picker.bind("<<ComboboxSelected>>", change_profile)
    vivid_scale.bind("<ButtonPress-1>", lambda event: mark_vivid_drag(True), add=True)
    vivid_scale.bind("<ButtonRelease-1>", lambda event: mark_vivid_drag(False), add=True)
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
    refresh_framing()
    window.after(80, poll)
    window.mainloop()


if __name__ == "__main__":
    run_window()
