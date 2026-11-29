"""Production turn orchestration with synthetic ASR, model, TTS and played ACKs."""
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

    async def test_switch_to_story(self):
        self.model.next_plan = dict(action='change', mode='story', rules='轮流讲一句', roles=[], secrets={},
                                    sentences=['我们轮流编故事吧。'], anchors={}, tools=[])
        await self.probe(3, 106); await self.until('endpoint'); await self.send('seal', revision=3)
        await self.finish_reply(); self.assertGreater(self.acks, 0)
        self.assertEqual(self.peer.session.game['mode'], 'story'); self.assertFalse(self.rows)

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
