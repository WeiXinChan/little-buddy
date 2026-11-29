import unittest

from scripts.v2_p15_fixture import fixture, reconcile, union_ms


class ScalarAccounting(unittest.TestCase):
    def test_deterministic_receipt(self):
        r = fixture()
        self.assertEqual(r, fixture())
        self.assertEqual(r['distinct_requests'], 7)
        self.assertEqual(r['roles']['plan'], dict(failed=1, completed=1, retries=1))
        self.assertEqual(r['meters']['plan.prompt_tokens']['observed_sum'], 16)
        self.assertEqual(r['meters']['facts.prompt_tokens']['observed_sum'], 7)
        self.assertEqual(r['meters']['plan.completion_tokens'], dict(observed_sum=3, missing=1))
        for key in ('segment.prompt_tokens','tts.tts_billed_characters','asr.asr_billed_seconds'):
            self.assertEqual(r['meters'][key], dict(observed_sum=None, missing=1))
        self.assertEqual(r['submitted_asr_seconds'], 3.0883125)
        self.assertEqual(r['effective_ms'], 600)
        self.assertEqual(r['fixture_cny_per_effective_hour'], 180)
        self.assertIsNone(r['actual_cny_per_effective_hour'])

    def test_missing_and_mismatched_owner(self):
        with self.assertRaisesRegex(ValueError, 'missing terminal'):
            reconcile([], {'x': {}})
        with self.assertRaisesRegex(ValueError, 'wrong attempt'):
            reconcile([dict(request_id='x', run_id='a', attempt_id=1)], {'x': dict(owner=('b',1))})
        self.assertEqual(union_ms([]), 0)
