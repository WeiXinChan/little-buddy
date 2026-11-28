"""Synthetic response-path fork from bind. No provider network or device."""
import asyncio
from contextlib import asynccontextmanager
import json
import unittest

from backend.v2 import timing
from backend.v2.companion import CompanionPolicy, UnifiedProviders
from backend.v2.failure_observer import FailureWindow
from backend.v2.voice import VoicePeer
from tests.v2.test_m05 import Model, plan


class PartialVoiceFailure(unittest.IsolatedAsyncioTestCase):
    async def exercise(self, fault, *, ack=True, card=False):
        proposal = plan()
        proposal['sentences'] = ['小兔在草地上。', '它轻轻跳了一下。']

        class Reviewer(Model):
            async def complete(self, instruction, data, *, schema=None):
                if '审核下一个' in instruction and fault in ('whole', 'segment'):
                    rejected = fault == 'whole' or data['segment'] == proposal['sentences'][1]
                    return json.dumps(dict(allow=True, quality=not rejected))
                return await super().complete(instruction, data, schema=schema)

        model = Reviewer(proposal)
        if fault == 'facts':
            model.extracted = [dict(key='preference', value='合成的不匹配值')]

        class Speech:
            calls = 0

            @asynccontextmanager
            async def synthesize(self, text, rate):
                self.calls += 1
                if fault == 'second_open' and self.calls == 2:
                    raise RuntimeError('synthetic')
                async def chunks():
                    yield bytes(480)
                    if fault == 'midstream':
                        yield bytes(480)
                        raise RuntimeError('synthetic')
                yield chunks()
                if fault == 'release':
                    raise RuntimeError('synthetic')

        class Wire:
            async def close(self, code, reason):
                kinds.append(code)

            async def send(self, raw):
                event = json.loads(raw)
                kinds.append(event['type'])
                if event['type'] == 'bound':
                    self.identity = event['identity']
                elif event['type'] == 'audio' and ack:
                    await peer.handle(json.dumps(dict(v=2, type='ack', epoch=0, seq=peer.sequence+1,
                        identity=dict(self.identity, sequence=kinds.count('audio')-1),
                        player=event['player'], stream=event['stream'], segment=event['segment'], head=event['end'])))
                elif event['type'] == 'failure':
                    codes.append(event['code'])

        speech = Speech()
        kinds, codes, failures = [], [], []
        peer = VoicePeer(Wire(), UnifiedProviders(speech, model), CompanionPolicy(), animal_cards_enabled=card)
        FailureWindow(failures.append).attach(peer)
        trace = timing.Trace()
        with timing.observe(trace):
            peer.session.begin_turn()
            peer.session.drain_commands()
            peer.generation = asyncio.create_task(peer.respond('我们来猜动物吧' if card else '讲讲小兔', 0))
            await peer.handle(json.dumps(dict(v=2, type='bind', epoch=0, seq=0, player='p')))
            await asyncio.wait_for(peer.generation, 2)
            if peer.quarantined:
                await asyncio.wait_for(peer.monitor(), 1)
        return kinds, codes, failures, [row['stage'] for row in trace.rows], len(peer.session.public), peer.quarantined

    async def test_pre_audio_and_partial_audio_paths(self):
        for fault, stage, detail, code, packets in [
            ('whole','safety','quality_whole','voice',0),
            ('facts','facts','unknown','safety',0),
            ('segment','safety','quality_segment','voice',1),
            ('second_open','synthesis','unknown','voice',1),
        ]:
            for ack in (False, True):
                with self.subTest(fault=fault,ack=ack):
                    kinds,codes,rows,stages,public,quarantined = await self.exercise(fault,ack=ack)
                    self.assertEqual(codes,[code])
                    if fault=='facts':self.assertEqual(rows[0]['contract'],'fact_source_mismatch')
                    self.assertEqual([(r['stage'],r['detail']) for r in rows],[(stage,detail)])
                    self.assertEqual(kinds.count('audio'),packets)
                    self.assertEqual(public,int(ack)*packets)
                    self.assertEqual('effective_ack' in stages,bool(ack and packets))
                    self.assertFalse(quarantined)
                    if fault=='second_open':
                        self.assertEqual(stages.count('tts_open'),2)
                        self.assertEqual(stages.count('tts_ready'),1)

    async def test_card_partial_pcm_and_release(self):
        kinds,codes,rows,stages,public,q = await self.exercise('midstream',card=True)
        self.assertEqual((kinds.count('audio'),codes,public,q),(1,['voice'],0,False))
        self.assertEqual(rows[0]['stage'],'synthesis')
        self.assertIn('effective_ack',stages)
        self.assertNotIn('tts_eof',stages)
        self.assertNotIn('whole_start',stages)
        kinds,codes,rows,stages,public,q = await self.exercise('release',card=True)
        self.assertEqual((kinds.count('audio'),codes,rows,public,q),(1,['voice'],[],1,True))
        self.assertIn(1011,kinds)
        self.assertIn('tts_eof',stages)
        self.assertNotIn('tts_released',stages)
