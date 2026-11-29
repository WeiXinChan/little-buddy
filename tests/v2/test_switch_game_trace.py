"""Production turn orchestration with synthetic ASR, model, TTS and played ACKs."""
import json
import unittest
from backend.v2.failure_observer import FailureWindow
from backend.v2.voice import VoicePeer
from tests.v2 import test_post_solo_probe as wire


class Switch(unittest.IsolatedAsyncioTestCase):
    peer_type = VoicePeer
    start_runner = wire.FullProtocol.start_runner
    send = wire.FullProtocol.send
    until = wire.FullProtocol.until
    finish_reply = wire.FullProtocol.finish_reply
    probe = wire.FullProtocol.probe
    asyncTearDown = wire.FullProtocol.asyncTearDown

    async def asyncSetUp(self):
        await wire.FullProtocol.asyncSetUp(self)
        self.rows = []
        FailureWindow(self.rows.append).attach(self.peer)
        self.peer.animal_cards_enabled = True
        for rev, text in enumerate(('我们来猜动物吧', '兔子'), 1):
            self.speech.text = text
            await self.probe(rev, 102+rev); await self.until('endpoint')
            await self.send('seal', revision=rev); await self.finish_reply()
            self.assertGreater(self.acks, 0)
        self.assertTrue(self.peer.card_owner[3])
        self.speech.text = '我们换个游戏吧。'

    async def switch_to_story(self):
        self.model.next_plan = dict(action='change', mode='story', rules='轮流讲一句', roles=[], secrets={},
                                    sentences=['我们轮流编故事吧。'], anchors={}, tools=[])
        await self.probe(3, 106); await self.until('endpoint'); await self.send('seal', revision=3)
        await self.finish_reply(); self.assertGreater(self.acks, 0)
        self.assertEqual(self.peer.session.game['mode'], 'story'); self.assertFalse(self.rows)

    async def test_switch_to_story(self):
        await self.switch_to_story()

    async def continue_story(self, verdict):
        await self.switch_to_story()
        self.speech.text = '我们接着讲小船的故事吧。'
        self.model.next_plan.update(action='continue', sentences=['小船漂到了桥边。'])
        complete = self.model.complete
        review_count = 0

        async def model_step(instruction, data, *, schema):
            nonlocal review_count
            if 'allow' in schema.get('properties', {}):
                review_count += 1
                return json.dumps(verdict)
            return await complete(instruction, data, schema=schema)

        self.model.complete = model_step
        start = len(self.wire.events)
        await self.probe(4, 108); await self.until('endpoint'); await self.send('seal', revision=4)
        if verdict == dict(allow=True, quality=True):
            await self.finish_reply()
            self.assertGreater(self.acks, 0)
            self.assertFalse(self.rows)
        else:
            decision = await self.until('decision')
            self.epoch += 1; self.seq = 0
            await self.send('stop', intent=decision['intent'])
            await self.until('open'); await self.send('bind', player='synthetic-final')
            failure = await self.until('failure')
            events = self.wire.events[start:]
            self.assertFalse(any(e['type'] in ('audio', 'reply_end') for e in events))
            self.assertEqual((failure['session'], failure['turn'], failure['epoch'], failure['revision']),
                             (self.peer.session.session, 5, self.epoch, 4))
            self.assertEqual(len(self.rows), 1)
            if verdict['allow'] is True and verdict.get('quality') is False:
                self.assertEqual((failure['code'], self.rows[0]['detail']), ('voice', 'quality_whole'))
                self.assertNotIn('local_help', failure)
            else:
                self.assertEqual(failure['code'], 'safety')
                self.assertEqual(self.rows[0]['kind'], 'SafetyFault')
                self.assertEqual(failure['local_help']['reason'], 'content_blocked' if verdict.get('allow') is False else 'review_unavailable')
        self.assertEqual(review_count, 1)

    async def test_ordinary_story_quality_only_failure(self):
        await self.continue_story(dict(allow=True, quality=False))

    async def test_ordinary_story_safety_denial(self):
        await self.continue_story(dict(allow=False, quality=False))

    async def test_ordinary_story_malformed_review(self):
        await self.continue_story(dict(allow=True))

    async def test_ordinary_story_approved(self):
        await self.continue_story(dict(allow=True, quality=True))

    async def assert_input_failure(self, stage):
        await self.probe(3, 106); failure = await self.until('failure')
        self.assertEqual(failure['code'], 'voice')
        self.assertEqual([(r['stage'], r['kind'], r['revision']) for r in self.rows], [(stage,'RuntimeError',3)])
        self.assertNotIn('SYNTHETIC_PRIVATE', str(self.rows))
        self.assertEqual(self.peer.session.game['mode'],'guess')

    async def test_switch_asr_failure(self):
        self.speech.mode='asr_error'; await self.assert_input_failure('asr')

    async def test_switch_endpoint_failure(self):
        self.model.fail=True; await self.assert_input_failure('endpoint')
