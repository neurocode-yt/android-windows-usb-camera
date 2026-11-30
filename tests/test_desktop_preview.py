import queue
import unittest

import numpy as np

from desktop_preview import DesktopPreview, ObsPreview


class DesktopPreviewTests(unittest.TestCase):
    def test_nv12_thumbnail_is_color_correct_and_replaces_the_previous_image(self):
        preview = DesktopPreview()
        preview.enabled.set()
        y = np.full((2160, 3840), 16, dtype=np.uint8)
        uv = np.full((1080, 3840), 128, dtype=np.uint8)
        header = b"P6\n480 270\n255\n"

        preview.from_nv12(y, uv)
        preview.next_frame = 0
        y.fill(235)
        preview.from_nv12(y, uv)

        image = preview.images.get_nowait()
        self.assertEqual(image, header + bytes([255]) * (480 * 270 * 3))
        self.assertEqual(preview.count, 2)
        with self.assertRaises(queue.Empty):
            preview.images.get_nowait()

    def test_preview_waits_for_a_keyframe_after_falling_behind(self):
        preview = DesktopPreview()
        preview.enabled.set()
        decoder = ObsPreview(preview, lambda: None)
        decoder.offer(b"delta", False)
        self.assertTrue(decoder.pending.empty())
        decoder.offer(b"key", True)
        self.assertEqual(decoder.pending.get_nowait(), (b"key", True))

        for _ in range(decoder.pending.maxsize + 1):
            decoder.offer(b"delta", False)
        self.assertTrue(decoder.pending.empty())
        decoder.offer(b"key2", True)
        self.assertEqual(decoder.pending.get_nowait(), (b"key2", True))

    def test_1080p_webcam_profile_produces_the_same_preview_dimensions(self):
        preview = DesktopPreview()
        preview.enabled.set()
        y = np.full((1080, 1920), 16, dtype=np.uint8)
        uv = np.full((540, 1920), 128, dtype=np.uint8)

        preview.from_nv12(y, uv)

        self.assertEqual(preview.images.get_nowait(), b"P6\n480 270\n255\n" + bytes(480 * 270 * 3))

    def test_portrait_and_square_thumbnails_keep_their_shape(self):
        for width, height, expected_width in ((1080, 1920, 152), (1080, 1080, 270)):
            with self.subTest(width=width, height=height):
                preview = DesktopPreview()
                preview.enabled.set()
                y = np.full((height, width), 16, dtype=np.uint8)
                uv = np.full((height // 2, width), 128, dtype=np.uint8)
                preview.from_nv12(y, uv)
                self.assertTrue(preview.images.get_nowait().startswith(f"P6\n{expected_width} 270\n255\n".encode()))
