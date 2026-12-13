"""Phone discovery must see every PhoneLane phone on the network, not just the first."""

import unittest
from unittest import mock

import phone_client

HEADER = "Timestamp     A/R    Flags  if Domain  Service Type       Instance Name\n"
ROW = "10:00:00.000  Add        2  14 local.  _phonelane._tcp.   {}\n"


class DiscoveryTest(unittest.TestCase):
    def test_every_phone_is_resolved(self):
        browse = [HEADER, ROW.format("PhoneLane"), ROW.format("PhoneLane (2)")]
        ports = {"PhoneLane": 1111, "PhoneLane (2)": 2222}

        def popen(cmd, **_kwargs):
            proc = mock.MagicMock()
            if cmd[1] == "-B":
                lines = browse
            else:
                lines = [f"x can be reached at localhost.:{ports[cmd[2]]} (interface 14)\n"]
            proc.stdout.__iter__.return_value = iter(lines)
            return proc

        with mock.patch.object(phone_client.platform_support, "IS_WINDOWS", False), \
                mock.patch.object(phone_client.subprocess, "Popen", popen):
            found = phone_client.discover_bonjour_phones(timeout=1.0)
        self.assertEqual([port for _ip, port in found], [1111, 2222])


if __name__ == "__main__":
    unittest.main()
