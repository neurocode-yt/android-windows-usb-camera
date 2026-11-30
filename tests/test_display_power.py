import unittest
from unittest.mock import patch

from reno_camera import keep_pc_awake, sleep_pc_display


class DisplayPowerTests(unittest.TestCase):
    @patch("reno_camera.ctypes.WinDLL")
    def test_display_command_powers_the_monitor_off(self, win_dll):
        user32 = win_dll.return_value
        user32.GetAncestor.return_value = 1234

        sleep_pc_display(5678)

        user32.GetAncestor.assert_called_once_with(5678, 2)
        user32.DefWindowProcW.assert_called_once_with(1234, 0x0112, 0xF170, 2)

    @patch("reno_camera.ctypes.WinDLL")
    def test_capture_restores_pc_sleep_on_failure(self, win_dll):
        set_state = win_dll.return_value.SetThreadExecutionState
        set_state.return_value = 0x80000000

        with self.assertRaises(RuntimeError), keep_pc_awake():
            raise RuntimeError("capture ended")

        self.assertEqual([item.args for item in set_state.call_args_list], [(0x80000001,), (0x80000000,)])
