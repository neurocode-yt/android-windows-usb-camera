import tempfile
import unittest
from pathlib import Path

from framing import Framing
from settings import BACKGROUND, MOTION_FLAG, PHOTO_FLAG, ChromaOptions, Preferences, SettingsStore


class SettingsTests(unittest.TestCase):
    def test_saved_loop_survives_a_restart_without_replacing_the_photo_flag(self):
        with tempfile.TemporaryDirectory() as directory:
            store = SettingsStore(Path(directory) / "settings.json")
            loop = ChromaOptions().with_value(BACKGROUND, MOTION_FLAG | 0x192431)
            store.save(Preferences(chroma=loop))
            self.assertEqual(store.load().chroma, loop)
        self.assertEqual(loop.with_value(BACKGROUND, MOTION_FLAG | PHOTO_FLAG), loop)

    def test_a_new_instance_restores_the_last_applied_preferences(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "settings.json"
            framing = Framing(3, True, .29, .62, .55, True, False)
            saved = Preferences(mode="chroma", shape="portrait", output="obs", lens="rear", framing=framing,
                                mirror=True, look=3, strength=72, exposure=65, pc_preview=False, phone_preview=False,
                                chroma=ChromaOptions(1, 0x123456, 69, 21, 42, PHOTO_FLAG | 0x00ff00))
            SettingsStore(path).save(saved)
            restored = SettingsStore(path).load()
        self.assertEqual(restored.framing.pack(), framing.pack() & ~4)
        self.assertEqual(restored.chroma, saved.chroma)
        for name in ("mode", "shape", "output", "lens", "mirror", "look", "strength", "exposure",
                     "pc_preview", "phone_preview"):
            self.assertEqual(getattr(restored, name), getattr(saved, name))

    def test_unrecognized_values_fall_back_individually(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "settings.json"
            path.write_text('{"mode":"bad","look":99,"mirror":true,"chroma":{"feather":-1,"cleanup":30}}')
            restored = SettingsStore(path).load()
        self.assertEqual(restored.mode, "chroma")
        self.assertTrue(restored.mirror)
        self.assertEqual(restored.look, 0)
        self.assertEqual(restored.chroma.feather, 24)
        self.assertEqual(restored.chroma.cleanup, 30)
