import unittest

from framing import Framing, Rect, drag_crop
from reno_camera import CAMERA, NATIVE, VirtualCamera


class FramingTests(unittest.TestCase):
    def test_clockwise_rotation_preserves_the_crop_subject(self):
        value = Framing(0, True, .65, .32, .5)
        turned = value.rotate(1)
        self.assertAlmostEqual(turned.x, .68)
        self.assertAlmostEqual(turned.y, .65)
        self.assertEqual(turned.size, value.size)
        self.assertEqual(turned.rotate(-1).pack(), value.pack())
        self.assertEqual(Framing.unpack(turned.pack()).pack(), turned.pack())

    def test_move_and_resize_keep_crop_square_and_within_letterbox(self):
        value = Framing(editing=True)
        source = value.source_rect(Rect(0, 0, 256, 256))
        self.assertEqual(source, Rect(0, 56, 256, 144))
        smaller = drag_crop(value, source, (0, 0), (-54, -54), (1, 1))
        old = value.crop_rect(source)
        box = smaller.crop_rect(source)
        self.assertAlmostEqual(box.left, old.left)
        self.assertAlmostEqual(box.top, old.top)
        self.assertAlmostEqual(box.width, 90)
        self.assertEqual(box.width, box.height)
        moved = drag_crop(smaller, source, (0, 0), (900, 900), None).crop_rect(source)
        self.assertAlmostEqual(moved.left + moved.width, 256)
        self.assertAlmostEqual(moved.top + moved.height, 200)

    def test_virtual_webcam_uses_the_selected_dimensions_and_rate(self):
        portrait = VirtualCamera(CAMERA.with_shape("portrait"))
        square = VirtualCamera(CAMERA.with_shape("square"))
        self.assertEqual(portrait.size, (1080, 1920))
        self.assertEqual(square.size, (1080, 1080))
        self.assertEqual(portrait.interval, 333333)
        self.assertEqual(VirtualCamera(NATIVE).interval, 166667)
