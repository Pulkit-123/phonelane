import unittest
from types import SimpleNamespace

from pacing import BUSY_SECONDS, QUIET_SECONDS, PollPacer


class PollPacerTest(unittest.TestCase):
    def test_slows_when_no_data_moves_and_speeds_up_again(self):
        state = {"total_bytes_today": 10}
        pacer = PollPacer(SimpleNamespace(traffic=SimpleNamespace(state=state)))
        self.assertEqual(pacer.seconds(), BUSY_SECONDS)
        self.assertEqual(pacer.seconds(), QUIET_SECONDS)
        state["total_bytes_today"] = 25
        self.assertEqual(pacer.seconds(), BUSY_SECONDS)


if __name__ == "__main__":
    unittest.main()
