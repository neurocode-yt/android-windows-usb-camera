from dataclasses import dataclass, replace


@dataclass(frozen=True)
class Rect:
    left: float
    top: float
    width: float
    height: float


@dataclass(frozen=True)
class Framing:
    quarter_turns: int = 0
    editing: bool = False
    x: float = .5
    y: float = .5
    size: float = 1

    def __post_init__(self):
        turns = self.quarter_turns % 4
        size = max(.15, min(1, self.size))
        half_width = size * (9 / 16 if turns % 2 == 0 else 1) / 2
        half_height = size * (1 if turns % 2 == 0 else 9 / 16) / 2
        object.__setattr__(self, "quarter_turns", turns)
        object.__setattr__(self, "size", size)
        object.__setattr__(self, "x", max(half_width, min(1 - half_width, self.x)))
        object.__setattr__(self, "y", max(half_height, min(1 - half_height, self.y)))

    def rotate(self, direction):
        x, y = (1 - self.y, self.x) if direction == 1 else (self.y, 1 - self.x)
        return replace(self, quarter_turns=self.quarter_turns + direction, x=x, y=y)

    def for_shape(self, shape):
        if shape == "portrait" and self.quarter_turns % 2 == 0:
            return self.rotate(1)
        if shape == "landscape" and self.quarter_turns % 2 != 0:
            return self.rotate(-1)
        return self

    def matching_shape(self, shape):
        if shape == "square":
            return shape
        return "portrait" if self.quarter_turns % 2 else "landscape"

    def pack(self):
        x, y, size = (int(value * 511 + .5) for value in (self.x, self.y, self.size))
        return size << 21 | y << 12 | x << 3 | int(self.editing) << 2 | self.quarter_turns

    @classmethod
    def unpack(cls, value):
        return cls(value & 3, bool(value & 4), ((value >> 3) & 511) / 511,
                   ((value >> 12) & 511) / 511, ((value >> 21) & 511) / 511)

    def source_rect(self, canvas):
        width, height = (9, 16) if self.quarter_turns % 2 else (16, 9)
        scale = min(canvas.width / width, canvas.height / height)
        width, height = width * scale, height * scale
        return Rect(canvas.left + (canvas.width - width) / 2, canvas.top + (canvas.height - height) / 2,
                    width, height)

    def crop_rect(self, source):
        side = self.size * min(source.width, source.height)
        return Rect(source.left + self.x * source.width - side / 2,
                    source.top + self.y * source.height - side / 2, side, side)


def drag_crop(original, source, start, end, corner):
    dx, dy = end[0] - start[0], end[1] - start[1]
    if corner is None:
        return replace(original, x=original.x + dx / source.width, y=original.y + dy / source.height)
    box = original.crop_rect(source)
    sx, sy = corner
    anchor_x = box.left + (box.width if sx < 0 else 0)
    anchor_y = box.top + (box.height if sy < 0 else 0)
    short = min(source.width, source.height)
    max_x = anchor_x - source.left if sx < 0 else source.left + source.width - anchor_x
    max_y = anchor_y - source.top if sy < 0 else source.top + source.height - anchor_y
    side = min(max_x, max_y, max(.15 * short, box.width + (dx * sx + dy * sy) / 2))
    return replace(original, x=(anchor_x - source.left + sx * side / 2) / source.width,
                   y=(anchor_y - source.top + sy * side / 2) / source.height, size=side / short)
