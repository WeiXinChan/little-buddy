"""Offline only: python3 -m scripts.v2_synthetic_receipts NEW_DIRECTORY."""
import argparse
import asyncio
from contextlib import asynccontextmanager
import hashlib
import json
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
import uuid

from backend.v2.companion import CompanionPolicy, UnifiedProviders
from backend.v2.realtime_text import RealtimeText
from backend.v2.voice import VoicePeer
from scripts.v2_multiturn_probe import Sink
from tests.v2.test_m05 import Speech, plan
from tests.v2.test_realtime_text_probe import Socket

# A complete, literal reply is independently checkable for this narrow task.
CASES = (
    ('complete', '请只说“小船出发。”', '小船出发。'),
    ('wrong_answer', '请只说“小船靠岸。”', '小船靠岸。'),
    ('failed', '请只说“小船向东。”', '小船向东。'),
    ('cancelled', '请只说“小船向西。”', '小船向西。'),
)
FIELDS = ('prompt_tokens', 'completion_tokens', 'asr_billed_seconds',
          'tts_billed_characters', 'tts_unicode_characters', 'image_requests')


def encoded(value):
    return (json.dumps(value, ensure_ascii=False, sort_keys=True) + '\n').encode()


def digest(data):
    return hashlib.sha256(data).hexdigest()


class Attempt:
    def __init__(self, run, number, text):
        self.identity = dict(run_id=run, attempt_id=number)
        self.input_hash = digest(text.encode())
        self.requests = []

    def start(self, kind, model):
        row = dict(self.identity, request_id=str(uuid.uuid4()), kind=kind, model=model,
                   status='started', **dict.fromkeys(FIELDS))
        self.requests.append(row)
        return row


class TextPort:
    """One production RealtimeText instance per call, so overlapping FACTS/PLAN never share counters."""
    def __init__(self, attempt, speech):
        self.attempt = attempt
        self.speech = speech

    async def complete(self, instruction, data, *, schema):
        row = None

        def admission(stage):
            nonlocal row
            if stage == 'create':
                row = self.attempt.start('llm', model.model)

        model = RealtimeText(self.speech, admission=admission)
        try:
            result = await model.complete(instruction, data, schema=schema)
        except asyncio.CancelledError:
            if row is not None:
                row['status'] = 'cancelled'
            raise
        except Exception:
            if row is not None:
                row['status'] = 'failed'
            raise
        else:
            row['status'] = 'completed'
            for field in ('prompt_tokens', 'completion_tokens'):
                if model.missing[field] == 0:
                    row[field] = model.usage[field]
            return result


class FixtureSocket(Socket):
    def __init__(self, case, review_started):
        super().__init__(None)
        self.case = case
        self.review_started = review_started
        self.awaiting_review = False

    async def recv(self):
        if self.awaiting_review:
            self.review_started.set()
            await asyncio.Future()
        return await super().recv()

    async def send(self, raw):
        if json.loads(raw)['type'] != 'response.create':
            return await super().send(raw)
        instruction = self.sent[0]['session']['instructions']
        mode, _, expected = self.case
        if '提取孩子' in instruction:
            self.output = {'facts': []}
        elif '审核下一个' in instruction:
            if mode == 'failed':
                self.queue.append({'type': 'error'})
                return
            if mode == 'cancelled':
                self.awaiting_review = True
                return
            self.output = {'allow': True, 'quality': True}
        else:
            self.output = plan()
            self.output['sentences'] = ['天气晴朗。' if mode == 'wrong_answer' else expected]
        await super().send(raw)
        # Fixture supplier reports input usage only. Omitted completion usage stays unknown.
        self.queue[-1]['response']['usage'] = {'input_tokens': 7}


class FixtureSpeech(Speech):
    def __init__(self, attempt):
        self.attempt = attempt

    @asynccontextmanager
    async def synthesize(self, text, rate):
        row = self.attempt.start('tts', 'synthetic-pcm')
        row['tts_unicode_characters'] = len(text)
        try:
            async with super().synthesize(text, rate) as frames:
                yield frames
        except asyncio.CancelledError:
            row['status'] = 'cancelled'
            raise
        except BaseException:
            row['status'] = 'failed'
            raise
        else:
            row['status'] = 'completed'


async def exercise(run, number, case):
    mode, text, expected = case
    attempt = Attempt(run, number, text)
    review_started = asyncio.Event()
    speech = FixtureSpeech(attempt)
    model = TextPort(attempt, SimpleNamespace(ws_url='wss://fixture.cn-beijing.maas.aliyuncs.com',
                                              headers={}))
    sink = Sink()
    peer = VoicePeer(sink, UnifiedProviders(speech, model), CompanionPolicy())
    sink.peer = peer
    with patch('backend.v2.realtime_text.connect', side_effect=lambda *a, **kw: FixtureSocket(case, review_started)):
        peer.session.begin_turn()
        await peer.commands()
        peer.generation = asyncio.create_task(peer.respond(text, peer.epoch))
        try:
            await peer.handle(json.dumps(dict(v=2, type='bind', epoch=peer.epoch, seq=0, player='fixture')))
            if mode == 'cancelled':
                await asyncio.wait_for(review_started.wait(), 2)
                await peer.cancel_generation()
            else:
                await asyncio.wait_for(peer.generation, 3)
        finally:
            await peer.cancel_generation()
    complete = sink.acks > 0 and any(e['type']=='reply_end' for e in sink.events)
    heard = list(peer.session.public)
    verdict = ('pass' if heard == [expected] else 'fail') if complete else 'unknown'
    answer = dict(attempt.identity, input_sha256=attempt.input_hash, synthetic_input=text,
                  committed_sentences=heard, expected=expected, simulated_acks=sink.acks,
                  reply_complete=complete, verdict=verdict, source='offline_fixture')
    return attempt, answer


async def produce(directory):
    directory.mkdir(mode=0o700)
    run = 'offline-' + uuid.uuid4().hex
    semantic, usage = [], []
    def archive(value):
        blob = encoded(value)
        key = digest(blob)
        (directory / key).write_bytes(blob)
        return key

    for number, case in enumerate(CASES, 1):
        attempt, answer = await exercise(run, number, case)
        key = archive(answer)
        semantic.append(dict(attempt.identity, verdict=answer['verdict'], evidence_sha256=key,
                             reviewer='exact_fixed_sentence', synthetic_only=True))
        for row in attempt.requests:
            evidence = dict(row, input_sha256=attempt.input_hash, source='offline_fixture')
            usage.append(dict(row, evidence_sha256=archive(evidence)))
    for name, rows in [('usage', usage), ('answers', semantic)]:
        (directory / (name+'.jsonl')).write_bytes(b''.join(map(encoded, rows)))
    # Legacy hour audit accepts semantic rows only for completed attempts.
    (directory / 'semantic.jsonl').write_bytes(b''.join(encoded(r) for r in semantic if r['verdict']!='unknown'))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    asyncio.run(produce(parser.parse_args().directory))
