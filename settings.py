import json
import os
from dataclasses import asdict, dataclass, replace
from pathlib import Path
from tempfile import NamedTemporaryFile

from framing import Framing


CHROMA_ENABLED, KEY_COLOR, INTENSITY, CLEANUP, FEATHER, BACKGROUND = range(6, 12)
PHOTO_UPLOAD = 12
PHONE_PREVIEW_SETTING = 13
LOOK = 14
EXPOSURE = 15
PHOTO_ERROR = 16
MOTION_UPLOAD = 17
PHOTO_FLAG = 1 << 24
MOTION_FLAG = 1 << 25
MAX_PHOTO_BYTES = 12 * 1024 * 1024
MAX_MOTION_BYTES = 128 * 1024 * 1024
LOOK_NAMES = ("Original", "Vivid", "Soft", "Warm", "Cool")
CHROMA_FIELDS = {
    CHROMA_ENABLED: ("enabled", 1), KEY_COLOR: ("key_color", 0xffffff),
    INTENSITY: ("intensity", 100), CLEANUP: ("cleanup", 100), FEATHER: ("feather", 100),
    BACKGROUND: ("background", 2 * MOTION_FLAG - 1),
}


@dataclass(frozen=True)
class ChromaOptions:
    enabled: int = 1
    key_color: int = 0x00ff00
    intensity: int = 44
    cleanup: int = 16
    feather: int = 24
    background: int = 0x192431

    def with_value(self, command, value):
        name, maximum = CHROMA_FIELDS[command]
        if type(value) is int and 0 <= value <= maximum:
            if command == BACKGROUND and value & (PHOTO_FLAG | MOTION_FLAG) == (PHOTO_FLAG | MOTION_FLAG):
                return self
            return replace(self, **{name: value})
        return self

    def wire(self):
        return ",".join(str(getattr(self, name)) for name, _ in CHROMA_FIELDS.values())


@dataclass(frozen=True)
class Preferences:
    mode: str = "chroma"
    shape: str = "landscape"
    output: str = "webcam"
    lens: str = "front"
    framing: Framing = Framing(automatic=True)
    mirror: bool = False
    look: int = 0
    strength: int = 0
    exposure: int = 50
    pc_preview: bool = True
    phone_preview: bool = True
    chroma: ChromaOptions = ChromaOptions()


class SettingsStore:
    def __init__(self, path=None):
        local = Path(os.environ.get("LOCALAPPDATA") or Path.home() / "AppData" / "Local")
        self.path = Path(path) if path is not None else local / "Reno USB Camera" / "settings.json"

    def load(self):
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return Preferences()
        if not isinstance(data, dict):
            return Preferences()
        defaults = Preferences()
        values = {}
        choices = {"mode": ("native", "camera", "chroma"), "shape": ("landscape", "portrait", "square"),
                   "output": ("webcam", "obs"), "lens": ("front", "rear")}
        for name, allowed in choices.items():
            if data.get(name) in allowed:
                values[name] = data[name]
        if values.get("mode") == "native":
            values["shape"] = "landscape"
        for name in ("mirror", "pc_preview", "phone_preview"):
            if type(data.get(name)) is bool:
                values[name] = data[name]
        for name, maximum in (("look", len(LOOK_NAMES) - 1), ("strength", 100), ("exposure", 100)):
            value = data.get(name)
            if type(value) is int and 0 <= value <= maximum:
                values[name] = value
        packed = data.get("framing")
        if type(packed) is int and 0 <= packed <= 0xffffffff and ((packed >> 21) & 511) >= 77:
            values["framing"] = replace(Framing.unpack(packed), editing=False)
        chroma = data.get("chroma")
        if isinstance(chroma, dict):
            saved = defaults.chroma
            for command, (name, _) in CHROMA_FIELDS.items():
                saved = saved.with_value(command, chroma.get(name))
            values["chroma"] = saved
        return replace(defaults, **values)

    def save(self, prefs):
        payload = asdict(prefs)
        payload["framing"] = replace(prefs.framing, editing=False).pack()
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with NamedTemporaryFile("w", encoding="utf-8", dir=self.path.parent, delete=False) as temporary:
            path = Path(temporary.name)
            try:
                json.dump(payload, temporary, indent=2)
                temporary.close()
                os.replace(path, self.path)
            finally:
                path.unlink(missing_ok=True)
