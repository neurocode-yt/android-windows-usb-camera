import queue
import subprocess
import threading
from dataclasses import replace

import av

from cuda_copy import CudaError
from desktop_chroma import ChromaDialog, is_motion, prepare_photo
from desktop_crop import PreviewCanvas
from desktop_preview import DesktopPreview
from framing import Framing
from reno_camera import CAMERA, CameraError, GREEN_SCREEN, NATIVE, OBS_INPUT, PhoneControls, Stopped, run_stream, sleep_pc_display
from settings import EXPOSURE, LOOK, LOOK_NAMES, PHONE_PREVIEW_SETTING, Preferences, SettingsStore


def run_window():
    import tkinter as tk
    from tkinter import ttk

    store = SettingsStore()
    saved = store.load()
    window = tk.Tk()
    window.title("Reno USB Camera")
    window.geometry("655x720")
    window.minsize(595, 695)
    window.configure(background="#eef1f5")
    content = tk.Frame(window, bg="#eef1f5", padx=26, pady=23)
    content.pack(fill="both", expand=True)
    tk.Label(content, text="Reno USB Camera", font=("Segoe UI", 22, "bold"), fg="#102538", bg="#eef1f5").pack(anchor="w")
    profile_info = tk.StringVar()
    tk.Label(content, textvariable=profile_info, font=("Segoe UI", 11), fg="#405466", bg="#eef1f5").pack(anchor="w", pady=(3, 8))
    events = queue.SimpleQueue()
    status = tk.StringVar(value="Connect your Reno14 with a USB data cable.")
    tk.Label(content, textvariable=status, wraplength=530, justify="left", anchor="w", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(fill="x")

    capture_row = tk.Frame(content, bg="#eef1f5")
    capture_row.pack(anchor="w", pady=(8, 0))
    tk.Label(capture_row, text="Capture mode", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(side="left", padx=(0, 8))
    native_mode = "Camera · 4K60"
    framed_mode = "Camera · 1080p30"
    green_screen_mode = "Green screen · 1080p30"
    profiles = {native_mode: NATIVE, framed_mode: CAMERA, green_screen_mode: GREEN_SCREEN}
    capture_mode = tk.StringVar(value=next(label for label, profile in profiles.items() if profile.token == saved.mode))
    capture_picker = ttk.Combobox(capture_row, textvariable=capture_mode, state="readonly", width=24, values=tuple(profiles))
    capture_picker.pack(side="left")
    tk.Label(capture_row, text="Frame", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(side="left", padx=(12, 8))
    shapes = {"Landscape 16:9": "landscape", "Portrait 9:16": "portrait", "Square 1:1": "square"}
    shape = tk.StringVar(value=next(label for label, value in shapes.items() if value == saved.shape))
    shape_picker = ttk.Combobox(capture_row, textvariable=shape, state="readonly", width=16, values=tuple(shapes))
    shape_picker.pack(side="left")
    tk.Label(capture_row, text="Lens", font=("Segoe UI", 10), fg="#102538", bg="#eef1f5").pack(side="left", padx=(12, 8))
    lens = tk.StringVar(value=saved.lens.title())
    lens_picker = ttk.Combobox(capture_row, textvariable=lens, state="readonly", width=7, values=("Front", "Rear"))
    lens_picker.pack(side="left")
    row = tk.Frame(content, bg="#eef1f5")
    row.pack(anchor="w", pady=(8, 8))
    output_modes = {"Windows webcam": "webcam", "Direct OBS feed": "obs"}
    output = tk.StringVar(value=next(label for label, value in output_modes.items() if value == saved.output))
    hint = tk.StringVar(value="Select OBS Virtual Camera in your Windows app.")
    outputs = ttk.Combobox(row, textvariable=output, state="readonly", width=18,
                           values=tuple(output_modes))
    outputs.pack(side="left", padx=(0, 8))

    display = DesktopPreview()
    show_preview = tk.BooleanVar(value=saved.pc_preview)
    show_phone = tk.BooleanVar(value=saved.phone_preview)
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
    mirrored = tk.BooleanVar(value=saved.mirror)
    mirror_box = ttk.Checkbutton(effects_row, text="Mirror video", variable=mirrored, command=lambda: change_mirror())
    mirror_box.pack(side="left", padx=(0, 15))
    look = tk.StringVar(value=LOOK_NAMES[saved.look])
    look_picker = ttk.Combobox(effects_row, textvariable=look, state="readonly", width=10, values=LOOK_NAMES)
    look_picker.pack(side="left", padx=(0, 10))
    vivid = tk.DoubleVar(value=saved.strength)
    vivid_text = tk.StringVar(value=f"Strength · {saved.strength}%")
    ttk.Label(effects_row, textvariable=vivid_text, width=15, background="#eef1f5").pack(side="left")
    vivid_scale = ttk.Scale(effects_row, from_=0, to=100, variable=vivid, command=lambda value: change_vivid(value))
    vivid_scale.pack(side="left", fill="x", expand=True)
    lighting = tk.Frame(content, bg="#eef1f5")
    lighting.pack(fill="x", pady=(0, 7))
    exposure = tk.DoubleVar(value=saved.exposure)
    exposure_text = tk.StringVar(value=f"Exposure · {2 * (saved.exposure - 50):+d}" if saved.exposure != 50 else "Exposure · 0")
    ttk.Label(lighting, textvariable=exposure_text, width=15, background="#eef1f5").pack(side="left")
    exposure_scale = ttk.Scale(lighting, from_=0, to=100, variable=exposure,
                               command=lambda value: change_exposure(value))
    exposure_scale.pack(side="left", fill="x", expand=True, padx=(0, 10))
    chroma_button = ttk.Button(lighting, text="Green screen settings…", command=lambda: show_chroma())
    chroma_button.pack(side="right")
    screen_controls = tk.Frame(content, bg="#eef1f5")
    screen_controls.pack(fill="x", pady=(1, 7))

    stop = threading.Event()
    controls = None
    job = None
    closing = False
    failed = False
    live = False
    dragging_vivid = False
    dragging_exposure = False
    framing = saved.framing
    chroma = saved.chroma
    chroma_dialog = None
    save_timer = None

    def selected_profile():
        return profiles[capture_mode.get()].with_shape(shapes[shape.get()])

    def snapshot():
        profile = selected_profile()
        return Preferences(mode=profile.token, shape=profile.shape, output=output_modes[output.get()],
                           lens=lens.get().lower(), framing=framing, mirror=mirrored.get(),
                           look=LOOK_NAMES.index(look.get()), strength=round(vivid.get()), exposure=round(exposure.get()),
                           pc_preview=show_preview.get(), phone_preview=show_phone.get(), chroma=chroma)

    def save_settings():
        nonlocal save_timer
        if save_timer is not None:
            window.after_cancel(save_timer)
            save_timer = None
        try:
            store.save(snapshot())
        except OSError as error:
            status.set(f"Could not save settings · {error}")

    def save_soon():
        nonlocal save_timer
        if closing:
            return
        if save_timer is not None:
            window.after_cancel(save_timer)
        save_timer = window.after(350, save_settings)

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
        effects_ready = can_turn and adjustable
        for widget in (mirror_box, exposure_scale):
            widget.config(state="normal" if effects_ready else "disabled")
        look_picker.config(state="readonly" if effects_ready else "disabled")
        vivid_scale.config(state="normal" if effects_ready and look.get() != LOOK_NAMES[0] else "disabled")
        chroma_button.config(state="normal" if selected_profile().chroma else "disabled")
        if chroma_dialog is not None and chroma_dialog.window.winfo_exists():
            chroma_dialog.load(chroma, live and selected_profile().chroma)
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
        save_soon()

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
        save_soon()

    def mark_vivid_drag(value):
        nonlocal dragging_vivid
        dragging_vivid = value

    def change_vivid(value):
        strength = round(float(value))
        vivid_text.set(f"Strength · {strength}%")
        if live and controls:
            controls.vivid(strength)
        save_soon()

    def change_look(_event):
        choice = LOOK_NAMES.index(look.get())
        if live and controls:
            controls.setting(LOOK, choice)
        if choice and vivid.get() == 0:
            vivid.set(55)
            change_vivid(55)
        refresh_framing()
        save_soon()

    def mark_exposure_drag(value):
        nonlocal dragging_exposure
        dragging_exposure = value

    def show_exposure(value):
        offset = 2 * (value - 50)
        exposure_text.set(f"Exposure · {offset:+d}" if offset else "Exposure · 0")

    def change_exposure(value):
        level = round(float(value))
        show_exposure(level)
        if live and controls:
            controls.setting(EXPOSURE, level)
        save_soon()

    def change_chroma(command, value):
        nonlocal chroma
        chroma = chroma.with_value(command, value)
        if live and controls and selected_profile().chroma:
            controls.setting(command, value)
        if chroma_dialog is not None and chroma_dialog.window.winfo_exists():
            chroma_dialog.load(chroma, live and selected_profile().chroma)
        save_soon()

    def choose_media(path):
        selected_controls = controls
        if is_motion(path):
            if live and selected_controls is not None:
                selected_controls.motion(path)
            return

        def prepare():
            try:
                events.put(("photo", (selected_controls, prepare_photo(path))))
            except (av.FFmpegError, OSError, ValueError, StopIteration, IndexError):
                events.put(("notice", "Could not open that photo. Try a JPEG or PNG image."))

        threading.Thread(target=prepare, daemon=True, name="background-photo").start()

    def show_chroma():
        nonlocal chroma_dialog
        if chroma_dialog is None or not chroma_dialog.window.winfo_exists():
            chroma_dialog = ChromaDialog(window, chroma, change_chroma, choose_media, live and selected_profile().chroma)
        else:
            chroma_dialog.window.lift()

    def toggle_pc_preview():
        refresh_preview()
        save_soon()

    def toggle_phone_preview():
        if live and controls:
            controls.setting(PHONE_PREVIEW_SETTING, show_phone.get())
        save_soon()

    def turn_off_pc():
        def sleep():
            try:
                sleep_pc_display(window.winfo_id())
            except OSError as error:
                status.set(f"Could not turn off the PC screen. {error}")

        status.set("Turning off the PC screen. Move the mouse or press a key to wake it.")
        window.after(850, sleep)

    def worker(phone_controls, profile, prefs):
        try:
            run_stream(stop, lambda message: events.put(("status", message)), direct_obs=prefs.output == "obs",
                       controls=phone_controls, display=display, profile=profile, framing=prefs.framing,
                       lens=prefs.lens, mirror=prefs.mirror, vivid=prefs.strength, look=prefs.look,
                       exposure=prefs.exposure, phone_preview=prefs.phone_preview, chroma=prefs.chroma)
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
        job = threading.Thread(target=worker, args=(controls, selected_profile(), snapshot()))
        job.start()
        refresh_preview()

    def request_stop():
        stop.set()
        set_live(False)
        stop_button.config(state="disabled")
        status.set("Stopping camera…")

    def close():
        nonlocal closing
        save_settings()
        if job and job.is_alive():
            closing = True
            request_stop()
        else:
            window.destroy()

    def poll():
        nonlocal failed, job, framing, chroma
        while not events.empty():
            kind, message = events.get()
            if kind == "error":
                failed = True
                status.set(message)
            elif kind == "status" and not stop.is_set():
                status.set(message)
            elif kind == "notice":
                status.set(message)
            elif kind == "photo":
                selected_controls, data = message
                if live and selected_controls is controls:
                    controls.photo(data)
            elif kind == "framing":
                if capture_mode.get() != native_mode:
                    framing = message
                    save_soon()
                if not stop.is_set():
                    set_live(True)
            elif kind == "mirror" and capture_mode.get() != native_mode:
                mirrored.set(message)
                save_soon()
            elif kind == "vivid" and capture_mode.get() != native_mode and not dragging_vivid:
                vivid.set(message)
                vivid_text.set(f"Strength · {message}%")
                save_soon()
            elif kind == "look" and capture_mode.get() != native_mode:
                look.set(LOOK_NAMES[message])
                refresh_framing()
                save_soon()
            elif kind == "exposure" and capture_mode.get() != native_mode and not dragging_exposure:
                exposure.set(message)
                show_exposure(message)
                save_soon()
            elif kind == "phone_preview_setting":
                show_phone.set(message)
                save_soon()
            elif kind == "chroma":
                chroma = chroma.with_value(*message)
                if chroma_dialog is not None and chroma_dialog.window.winfo_exists():
                    chroma_dialog.load(chroma, live and selected_profile().chroma)
                save_soon()
            elif kind == "done":
                job = None
                framing = replace(framing, editing=False)
                if closing:
                    save_settings()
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
        preview_height = (min(420, max(display.HEIGHT, window.winfo_screenheight() - 520))
                          if profile.shape == "portrait" else display.HEIGHT)
        if display.max_height != preview_height:
            display.max_height = preview_height
            viewport.configure(height=preview_height + 8)
            window.geometry(f"{max(window.winfo_width(), 595)}x{720 + preview_height - display.HEIGHT}")
        refresh_framing()
        if event is not None:
            save_soon()

    def change_shape(event):
        selected = selected_profile().shape
        if selected != "landscape" and capture_mode.get() == native_mode:
            capture_mode.set(framed_mode)
        refresh_framing()
        change_profile(event)

    outputs.bind("<<ComboboxSelected>>", lambda event: (change_output(event), save_soon()))
    capture_picker.bind("<<ComboboxSelected>>", change_profile)
    shape_picker.bind("<<ComboboxSelected>>", change_shape)
    lens_picker.bind("<<ComboboxSelected>>", change_profile)
    look_picker.bind("<<ComboboxSelected>>", change_look)
    vivid_scale.bind("<ButtonPress-1>", lambda event: mark_vivid_drag(True), add=True)
    vivid_scale.bind("<ButtonRelease-1>", lambda event: mark_vivid_drag(False), add=True)
    exposure_scale.bind("<ButtonPress-1>", lambda event: mark_exposure_drag(True), add=True)
    exposure_scale.bind("<ButtonRelease-1>", lambda event: mark_exposure_drag(False), add=True)
    tk.Checkbutton(screen_controls, text="Show PC preview", variable=show_preview, command=toggle_pc_preview,
                   background="#eef1f5", activebackground="#eef1f5").pack(side="left", padx=(0, 10))
    tk.Checkbutton(screen_controls, text="Show phone preview", variable=show_phone, command=toggle_phone_preview,
                   background="#eef1f5", activebackground="#eef1f5").pack(side="left", padx=(0, 10))
    phone_screen = ttk.Button(screen_controls, text="Phone screen off", state="disabled",
                              command=lambda: controls.sleep() if live and controls else None)
    phone_screen.pack(side="left", padx=(0, 8))
    pc_screen = ttk.Button(screen_controls, text="PC screen off", state="disabled", command=turn_off_pc)
    pc_screen.pack(side="left")
    tk.Label(content, textvariable=hint, wraplength=530, justify="left", font=("Segoe UI", 10),
             fg="#405466", bg="#eef1f5").pack(anchor="w")
    window.protocol("WM_DELETE_WINDOW", close)
    change_profile(None)
    window.after(80, poll)
    window.mainloop()


if __name__ == "__main__":
    run_window()
