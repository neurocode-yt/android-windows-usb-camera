from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock

from framing import Framing
from reno_camera import CONTROL, FRAMING, MIRROR, PHONE_PREVIEW, PHONE_SLEEP, VIVID, PhoneControls
from settings import EXPOSURE, KEY_COLOR, LOOK, MOTION_UPLOAD, PHOTO_UPLOAD, PHONE_PREVIEW_SETTING


class PhoneControlsTests(unittest.TestCase):
    def test_background_file_is_sent_after_its_length_header(self):
        controls = PhoneControls(Mock())
        socket = Mock()
        payload = b"GIF89a" * (64 * 1024)
        with TemporaryDirectory() as directory:
            path = Path(directory) / "loop.gif"
            path.write_bytes(payload)
            controls.motion(path)
            controls.send_pending(socket, "adb.exe")
        chunks = [call.args[0] for call in socket.sendall.call_args_list]
        self.assertEqual(chunks[0], CONTROL.pack(MOTION_UPLOAD, len(payload)))
        self.assertEqual(b"".join(chunks[1:]), payload)
        self.assertTrue(all(len(chunk) <= 256 * 1024 for chunk in chunks[1:]))

    def test_phone_settings_and_photo_payload_round_trip(self):
        changed = Mock()
        controls = PhoneControls(changed)
        socket = Mock()
        values = [(KEY_COLOR, 0x00ff00), (LOOK, 4), (EXPOSURE, 72), (PHONE_PREVIEW_SETTING, 0)]
        for command, value in values:
            controls.setting(command, value)
        controls.photo(b"png")
        controls.send_pending(socket, "adb.exe")
        self.assertEqual([call.args[0] for call in socket.sendall.call_args_list],
                         [CONTROL.pack(*pair) for pair in values] + [CONTROL.pack(PHOTO_UPLOAD, 3) + b"png"])
        for command, value in values + [(KEY_COLOR, 0x1000000), (LOOK, 8), (EXPOSURE, 101)]:
            controls.receive(CONTROL.pack(command, value), "adb.exe")
        self.assertEqual([call.args for call in changed.call_args_list],
                         [("chroma", values[0]), ("look", 4), ("exposure", 72), ("phone_preview_setting", False)])

    def test_mirror_and_vivid_round_trip_without_affecting_framing(self):
        changed = Mock()
        controls = PhoneControls(changed)
        socket = Mock()
        controls.mirror(True)
        controls.vivid(58)
        controls.vivid(120)
        controls.send_pending(socket, "adb.exe")
        expected = [(MIRROR, 1), (VIVID, 58), (VIVID, 100)]
        self.assertEqual([CONTROL.unpack(call.args[0]) for call in socket.sendall.call_args_list], expected)
        for command, value in expected + [(MIRROR, 2), (VIVID, 101)]:
            controls.receive(CONTROL.pack(command, value), "adb.exe")
        self.assertEqual([call.args for call in changed.call_args_list],
                         [("mirror", True), ("vivid", 58), ("vivid", 100)])

    def test_outbound_framing_and_sleep_use_their_respective_channels(self):
        controls = PhoneControls(Mock())
        controls.sleep_phone = Mock()
        socket = Mock()

        values = [Framing(), Framing(3, True, .2, .7, .35)]
        for value in values:
            controls.frame(value)
        controls.sleep()
        controls.send_pending(socket, "adb.exe")

        self.assertEqual([item.args[0] for item in socket.sendall.call_args_list],
                         [CONTROL.pack(FRAMING, value.pack()) for value in values])
        controls.sleep_phone.assert_called_once_with("adb.exe")

    def test_inbound_framing_and_preview_acknowledgements_are_validated(self):
        changed = Mock()
        controls = PhoneControls(changed)
        controls.sleep_phone = Mock()

        packed = Framing(2, True, .65, .38, .53).pack()
        for command, value in ((FRAMING, packed), (FRAMING, 1 << 30), (PHONE_PREVIEW, 1), (PHONE_PREVIEW, 2),
                               (PHONE_SLEEP, 0)):
            controls.receive(CONTROL.pack(command, value), "adb.exe")
        controls.receive(b"\x01", "adb.exe")

        self.assertEqual([item.args for item in changed.call_args_list],
                         [("framing", Framing.unpack(packed)), ("phone_preview", True)])
        controls.sleep_phone.assert_called_once_with("adb.exe")
