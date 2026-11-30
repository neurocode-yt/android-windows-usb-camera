import unittest
from unittest.mock import Mock

from framing import Framing
from reno_camera import CONTROL, FRAMING, PHONE_PREVIEW, PHONE_SLEEP, PhoneControls


class PhoneControlsTests(unittest.TestCase):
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
