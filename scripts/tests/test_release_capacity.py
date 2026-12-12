"""根盘趋势只能由跨日实测计算。"""
from pathlib import Path
from datetime import datetime, timedelta
import runpy
import unittest

module = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'deploy/production/capacity-observe.py'))
summarize = module['summarize']
GIB = module['GIB']


def records(days, start=40, growth=1):
    origin = datetime(2026, 1, 1, 15, tzinfo=module['ZONE'])
    for i in range(days * 288 + 1):
        used = (start + growth * (i // 288)) * GIB
        yield dict(time=(origin + timedelta(minutes=5*i)).isoformat(),
                   total=105 * GIB, used=used, available=100 * GIB-used)


class CapacityTest(unittest.TestCase):
    def test_two_weeks_with_peak_and_independent_medians(self):
        rows = list(records(14))
        rows[17].update(used=91*GIB, available=9*GIB)
        rows[-1].update(used=63*GIB, available=37*GIB)
        result = summarize(rows)
        for key in ('7', '14'):
            self.assertTrue(result['windows'][key]['ready'])
            self.assertEqual(result['windows'][key]['medianGrowthBytes'], GIB)
        self.assertTrue(result['review'])
        self.assertFalse(result['alert'])
        self.assertEqual(result['daily'][0]['peakUsed'], 91*GIB)
        self.assertEqual(result['windows']['14']['intervals'][0]['peakAt'], rows[17]['time'])

    def test_no_manufactured_days_or_missing_coverage(self):
        rows = list(records(14))
        for broken in (rows[:30]*1, rows[::288], rows[:288] + rows[289:], rows[:6] + rows[25:]):
            self.assertFalse(summarize(broken)['windows']['14']['ready'])
        self.assertEqual(summarize([rows[0]]*15)['samples'], 1)
        with self.assertRaises(ValueError):
            summarize(rows[::-1])

    def test_flat_decreasing_and_thresholds(self):
        for growth in (0, -1):
            result = summarize(list(records(7, growth=growth)))
            self.assertFalse(result['review'])
            self.assertIsNone(result['windows']['7']['daysToLimit'])
        self.assertTrue(summarize(list(records(0, start=85)))['alert'])
        rows = list(records(2, start=81, growth=0))
        for row in rows:
            row.update(total=200*GIB, used=162*GIB, available=38*GIB)
        self.assertTrue(summarize(rows)['review'])
        self.assertFalse(summarize(rows)['alert'])
