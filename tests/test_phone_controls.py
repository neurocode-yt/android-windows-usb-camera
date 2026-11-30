import unittest
from unittest.mock import Mock

from reno_camera import CONTROL, CROP, PHONE_PREVIEW, PHONE_SLEEP, PhoneControls


class PhoneControlsTests(unittest.TestCase):
    def test_outbound_crop_is_bounded_and_sleep_stays_on_the_host(self):
        controls = PhoneControls(Mock())
        controls.sleep_phone = Mock()
        socket = Mock()

        controls.crop(25)
        controls.crop(120)
        controls.sleep()
        controls.send_pending(socket, "adb.exe")

        self.assertEqual([item.args[0] for item in socket.sendall.call_args_list],
                         [CONTROL.pack(CROP, 40), CONTROL.pack(CROP, 100)])
        controls.sleep_phone.assert_called_once_with("adb.exe")

    def test_inbound_crop_and_preview_acknowledgements_are_validated(self):
        changed = Mock()
        controls = PhoneControls(changed)
        controls.sleep_phone = Mock()

        for command, value in ((CROP, 70), (CROP, 0), (PHONE_PREVIEW, 1), (PHONE_PREVIEW, 2), (PHONE_SLEEP, 0)):
            controls.receive(CONTROL.pack(command, value), "adb.exe")
        controls.receive(b"\x01", "adb.exe")

        self.assertEqual([item.args for item in changed.call_args_list], [("crop", 70), ("phone_preview", True)])
        controls.sleep_phone.assert_called_once_with("adb.exe")
