import tkinter as tk

from framing import Framing, Rect, drag_crop


class PreviewCanvas(tk.Canvas):
    HANDLE = 5
    ACCENT = "#a7ffd0"

    def __init__(self, parent, changed):
        super().__init__(parent, background="#102538", highlightthickness=0)
        self.changed = changed
        self.framing = Framing()
        self.image = None
        self.drag = None
        self.picture = self.create_image(0, 0)
        self.message = self.create_text(0, 0, fill="#eef1f5", font=("Segoe UI", 11))
        self.bind("<Configure>", self.layout)
        self.bind("<ButtonPress-1>", self.press)
        self.bind("<B1-Motion>", self.move)
        self.bind("<ButtonRelease-1>", self.release)
        self.show_message("Waiting for the camera")

    def show_message(self, text):
        self.image = None
        self.drag = None
        self.itemconfigure(self.picture, image="")
        self.itemconfigure(self.message, text=text)
        self.draw_box()

    def show_frame(self, data):
        self.image = tk.PhotoImage(data=data, format="PPM")
        self.itemconfigure(self.picture, image=self.image)
        self.itemconfigure(self.message, text="")
        self.draw_box()

    def set_framing(self, value):
        if not value.editing:
            self.drag = None
        if self.drag is None:
            self.framing = value
        self.draw_box()

    def layout(self, _event):
        for item in (self.picture, self.message):
            self.coords(item, self.winfo_width() // 2, self.winfo_height() // 2)
        self.draw_box()

    def source(self):
        width, height = self.image.width(), self.image.height()
        return self.framing.source_rect(Rect((self.winfo_width() - width) / 2, (self.winfo_height() - height) / 2,
                                             width, height))

    def draw_box(self):
        self.delete("crop")
        if self.image is None or not self.framing.editing:
            return
        source = self.source()
        box = self.framing.crop_rect(source)
        l, t = box.left, box.top
        r, b = l + box.width, t + box.height
        for x0, y0, x1, y1 in ((source.left, source.top, source.left + source.width, t),
                               (source.left, b, source.left + source.width, source.top + source.height),
                               (source.left, t, l, b), (r, t, source.left + source.width, b)):
            self.create_rectangle(x0, y0, x1, y1, tags="crop", fill="#000000", stipple="gray50", outline="")
        self.create_rectangle(l, t, r, b, tags="crop", outline=self.ACCENT, width=2)
        for x in (l, r):
            for y in (t, b):
                s = self.HANDLE
                self.create_rectangle(x - s, y - s, x + s, y + s, tags="crop", fill=self.ACCENT, outline="")

    def press(self, event):
        if self.image is None or not self.framing.editing:
            return
        source = self.source()
        box = self.framing.crop_rect(source)
        l, t = box.left, box.top
        r, b = l + box.width, t + box.height
        for x, sx in ((l, -1), (r, 1)):
            for y, sy in ((t, -1), (b, 1)):
                if abs(event.x - x) <= 2 * self.HANDLE and abs(event.y - y) <= 2 * self.HANDLE:
                    self.drag = (self.framing, source, (event.x, event.y), (sx, sy))
                    return
        if l <= event.x <= r and t <= event.y <= b:
            self.drag = (self.framing, source, (event.x, event.y), None)

    def move(self, event):
        if self.drag is None:
            return
        original, source, start, corner = self.drag
        self.framing = drag_crop(original, source, start, (event.x, event.y), corner)
        self.draw_box()

    def release(self, event):
        if self.drag is None:
            return
        self.move(event)
        self.drag = None
        self.changed(self.framing)
