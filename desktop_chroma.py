import tkinter as tk
from tkinter import colorchooser, filedialog, ttk
from pathlib import Path

import av

from settings import (BACKGROUND, CHROMA_ENABLED, CLEANUP, FEATHER, INTENSITY, KEY_COLOR,
                      MAX_PHOTO_BYTES, MOTION_FLAG, PHOTO_FLAG)


KEYS = {"Green": 0x00ff00, "Blue": 0x0066ff}
BACKGROUNDS = {"Charcoal": 0x192431, "Black": 0x000000, "White": 0xf5f5f2, "Solid green": 0x00ff00}
SAVED_MEDIA = {"Saved photo": PHOTO_FLAG, "Saved loop": MOTION_FLAG}


def is_motion(path):
    return Path(path).suffix.lower() in (".gif", ".mp4")


def prepare_photo(path):
    with av.open(path) as source:
        frame = next(source.decode(video=0))
        scale = min(1, 1440 / max(frame.width, frame.height))
        encoder = av.CodecContext.create("png", "w")
        encoder.width = max(1, round(frame.width * scale))
        encoder.height = max(1, round(frame.height * scale))
        encoder.pix_fmt = "rgba"
        encoder.time_base = frame.time_base
        rgba = frame.reformat(width=encoder.width, height=encoder.height, format="rgba")
        data = b"".join(bytes(packet) for packet in encoder.encode(rgba) + encoder.encode(None))
        if not 0 < len(data) <= MAX_PHOTO_BYTES:
            raise ValueError("The background image is too large.")
        return data


class ChromaDialog:
    def __init__(self, parent, options, changed, upload, live):
        self.window = tk.Toplevel(parent)
        self.window.title("Green screen settings")
        self.window.transient(parent)
        self.window.resizable(False, False)
        self.changed = changed
        self.upload = upload
        self.options = options
        self.dragging = set()
        body = ttk.Frame(self.window, padding=16)
        body.grid(sticky="nsew")
        self.enabled = tk.BooleanVar()
        ttk.Checkbutton(body, text="Enable green screen", variable=self.enabled,
                        command=lambda: changed(CHROMA_ENABLED, int(self.enabled.get()))).grid(
                            row=0, column=0, columnspan=3, sticky="w", pady=(0, 7))
        self.key = tk.StringVar()
        ttk.Label(body, text="Key color").grid(row=1, column=0, sticky="w")
        key_picker = ttk.Combobox(body, textvariable=self.key, state="readonly",
                                  values=(*KEYS, "Custom…"), width=18)
        key_picker.grid(row=1, column=1, sticky="ew", pady=4)
        key_picker.bind("<<ComboboxSelected>>", self.pick_key)
        self.background = tk.StringVar()
        ttk.Label(body, text="Background").grid(row=2, column=0, sticky="w")
        background_picker = ttk.Combobox(body, textvariable=self.background, state="readonly",
                                         values=(*BACKGROUNDS, *SAVED_MEDIA), width=18)
        background_picker.grid(row=2, column=1, sticky="ew", pady=4)
        background_picker.bind("<<ComboboxSelected>>", self.pick_background)
        self.photo = ttk.Button(body, text="Choose media…", command=self.pick_media)
        self.photo.grid(row=2, column=2, padx=(8, 0))
        self.sliders = {}
        for row, (command, title) in enumerate(((INTENSITY, "Intensity"), (CLEANUP, "Clean up edge"),
                                                (FEATHER, "Feather edge")), start=3):
            ttk.Label(body, text=title).grid(row=row, column=0, sticky="w", padx=(0, 8), pady=5)
            value = tk.DoubleVar()
            caption = tk.StringVar()
            slider = ttk.Scale(body, from_=0, to=100, variable=value, length=185,
                               command=lambda n, c=command, label=caption: self.slide(c, n, label))
            slider.grid(row=row, column=1, sticky="ew")
            slider.bind("<ButtonPress-1>", lambda event, c=command: self.dragging.add(c), add=True)
            slider.bind("<ButtonRelease-1>", lambda event, c=command: self.dragging.discard(c), add=True)
            ttk.Label(body, textvariable=caption, width=5).grid(row=row, column=2, sticky="w", padx=(8, 0))
            self.sliders[command] = (value, caption)
        self.load(options, live)

    def load(self, options, live):
        self.options = options
        self.enabled.set(bool(options.enabled))
        self.key.set(next((name for name, color in KEYS.items() if color == options.key_color),
                          f"#{options.key_color:06X}"))
        choice = next((name for name, flag in SAVED_MEDIA.items() if options.background & flag), None)
        self.background.set(choice or next((name for name, color in BACKGROUNDS.items()
                                            if color == options.background), "Charcoal"))
        for command, amount in ((INTENSITY, options.intensity), (CLEANUP, options.cleanup), (FEATHER, options.feather)):
            if command not in self.dragging:
                value, label = self.sliders[command]
                value.set(amount)
                label.set(f"{amount}%")
        self.photo.config(state="normal" if live else "disabled")

    def pick_key(self, _event):
        chosen = self.key.get()
        if chosen in KEYS:
            self.changed(KEY_COLOR, KEYS[chosen])
        else:
            _, color = colorchooser.askcolor(f"#{self.options.key_color:06X}", parent=self.window, title="Key color")
            if color:
                self.changed(KEY_COLOR, int(color[1:], 16))
            else:
                self.key.set(f"#{self.options.key_color:06X}")

    def pick_background(self, _event):
        chosen = self.background.get()
        value = ((self.options.background & 0xffffff) | SAVED_MEDIA[chosen]
                 if chosen in SAVED_MEDIA else BACKGROUNDS[chosen])
        self.changed(BACKGROUND, value)

    def pick_media(self):
        path = filedialog.askopenfilename(parent=self.window, title="Choose background media",
                                          filetypes=[("MP4 videos", "*.mp4"), ("GIF images", "*.gif"),
                                                     ("Photos", "*.jpg *.jpeg *.png *.webp *.bmp"),
                                                     ("All files", "*")])
        if path:
            self.upload(path)

    def slide(self, command, text, label):
        value = round(float(text))
        label.set(f"{value}%")
        self.changed(command, value)
