import json
import unittest
from datetime import datetime, timezone

from collect import metric_rows, parse_sample


SAMPLE = """\
cpu 100 0 50 800 50 0 0 0 12 0
cpu 130 0 60 850 60 0 0 0 18 0
MemTotal: 512000 kB
MemFree: 64000 kB
MemAvailable: 128000 kB
Buffers: 16000 kB
Cached: 32000 kB
SReclaimable: 4000 kB
Shmem: 2000 kB
Inter-|   Receive                                                | Transmit
 eth4: 2000000 5 0 0 0 0 0 0 400000 6 0 0 0 0 0 0
  br0: 400000 6 0 0 0 0 0 0 2000000 5 0 0 0 0 0 0
"""


class CollectTest(unittest.TestCase):
    def test_emits_canonical_metrics_for_wan_without_counting_lan_again(self):
        timestamp = datetime(2026, 11, 14, 4, 30, 0, 123000, tzinfo=timezone.utc)
        rows = metric_rows(parse_sample(SAMPLE, "eth4"), "192.0.2.1", "eth4", timestamp)
        values = {row["metric_name"]: row["metric_value"] for row in rows}
        self.assertEqual(values, {
            "host.cpu.usage_percent": 40.0,
            "memory.usage": 75.0,
            "host.memory.total_bytes": 524288000,
            "host.memory.available_bytes": 131072000,
            "host.network.rx_bytes": 2000000,
            "host.network.tx_bytes": 400000,
        })
        self.assertTrue(all(row["asset_uid"] == row["source_id"] == "192.0.2.1" for row in rows))
        self.assertTrue(all(row["observed_at"] == "2026-11-14 04:30:00.123" for row in rows))
        self.assertTrue(all(row["source_type"] == "ASUSWRT" for row in rows))
        self.assertEqual(json.loads(rows[-1]["labels_json"])["interface"], "eth4")

    def test_estimates_available_memory_on_kernels_without_memavailable(self):
        legacy = SAMPLE.replace("MemAvailable: 128000 kB\n", "")
        self.assertEqual(parse_sample(legacy, "eth4").memory_available, 116736000)

    def test_rejects_a_missing_wan_interface(self):
        with self.assertRaisesRegex(ValueError, "eth9"):
            parse_sample(SAMPLE, "eth9")

    def test_rejects_a_reset_cpu_counter(self):
        reset = SAMPLE.replace("cpu 130", "cpu 13")
        with self.assertRaisesRegex(ValueError, "CPU counters"):
            parse_sample(reset, "eth4")


if __name__ == "__main__":
    unittest.main()
