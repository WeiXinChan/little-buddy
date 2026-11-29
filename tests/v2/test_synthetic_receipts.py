import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from scripts.v2_synthetic_receipts import CASES, produce


class Receipts(unittest.IsolatedAsyncioTestCase):
    async def test_export_and_verify_actual_attempts(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp) / 'run'
            await produce(directory)

            def rows(name):
                return [json.loads(line) for line in (directory / (name+'.jsonl')).read_bytes().splitlines()]

            def verified(row):
                key = row['evidence_sha256']
                raw = (directory / key).read_bytes()
                self.assertEqual(hashlib.sha256(raw).hexdigest(), key)
                value = json.loads(raw)
                for field in ('run_id', 'attempt_id'):
                    self.assertEqual(value[field], row[field])
                text = CASES[row['attempt_id']-1][1]
                self.assertEqual(value['input_sha256'], hashlib.sha256(text.encode()).hexdigest())
                return value

            answers = rows('answers')
            self.assertEqual([r['verdict'] for r in answers], ['pass','fail','unknown','unknown'])
            self.assertEqual(rows('semantic'), answers[:2])
            for row in answers:
                answer = verified(row)
                if row['verdict'] == 'unknown':
                    self.assertEqual(answer['simulated_acks'], 0)
                    self.assertEqual(answer['committed_sentences'], [])
                else:
                    self.assertGreater(answer['simulated_acks'], 0)
                    self.assertEqual(answer['committed_sentences'] == [answer['expected']], row['verdict']=='pass')
            usage = rows('usage')
            self.assertEqual(len({r['request_id'] for r in usage}), len(usage))
            self.assertEqual({r['run_id'] for r in usage}, {answers[0]['run_id']})
            for row in usage:
                receipt = verified(row)
                self.assertEqual(receipt['request_id'], row['request_id'])
                self.assertIsNone(row['completion_tokens'])
                self.assertIsNone(row['tts_billed_characters'])
                if row['kind']=='llm':
                    self.assertEqual(row['prompt_tokens'], 7 if row['status']=='completed' else None)
            for attempt, terminal in [(1,'completed'),(2,'completed'),(3,'failed'),(4,'cancelled')]:
                calls = [r for r in usage if r['attempt_id']==attempt]
                self.assertEqual(sum(r['kind']=='llm' for r in calls), 3)
                self.assertEqual(sum(r['kind']=='tts' for r in calls), int(attempt<=2))
                self.assertIn(terminal, [r['status'] for r in calls])
            with self.assertRaises(FileExistsError):
                await produce(directory)
