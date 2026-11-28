import asyncio,json,unittest
from dataclasses import replace
from backend.v2.animal_cards import CARDS,propose
from backend.v2.companion import CompanionPolicy,UnifiedProviders
from backend.v2.voice import VoicePeer
from backend.v2.protocol import CONTRACT
from tests.v2.test_m05 import Socket,Speech

OPEN='我们来猜动物吧';NEW='再给我出一个新的动物谜语吧。'

class NoTextModel(UnifiedProviders):
    def __init__(self):super().__init__(Speech(),None);self.spoken=[];self.text_calls=[]
    async def plan(self,*args):self.text_calls.append('plan');raise RuntimeError()
    async def facts(self,*args):self.text_calls.append('facts');return []
    async def review(self,*args):self.text_calls.append('review');raise RuntimeError()
    def synthesize(self,text,rate):self.spoken.append(text);return super().synthesize(text,rate)

class AnimalCards(unittest.IsolatedAsyncioTestCase):
    def peer(self,wide=False):
        wire=Socket();p=VoicePeer(wire,NoTextModel(),CompanionPolicy(),clock=lambda:100,animal_cards_enabled=True,wide_audio_window=wide);wire.peer=p
        return p

    async def turn(self,p,text,ack=True,images=False):
        p.socket.acknowledge=ack;p.session.begin_turn();p.session.drain_commands()
        p.generation=asyncio.create_task(p.respond(text,p.epoch))
        await p.handle(json.dumps(dict(v=2,type='bind',epoch=p.epoch,seq=p.sequence+1,player='synthetic',
            **(dict(features=['images_v2'],image_contract=CONTRACT) if images else {}))))
        if not ack:
            async with asyncio.timeout(1):
                while not p.session.pending and not p.generation.done():await asyncio.sleep(0)
            self.assertTrue(p.session.pending)
            if images:
                event=next(e for e in reversed(p.socket.events) if e['type']=='audio')
                packet=p.session.pending[0]
                identity=replace(p.ack_identity,sequence=p.ack_sequence);p.ack_sequence+=1
                self.assertFalse(p.session.ack(identity,player=event['player'],stream=event['stream'],
                                               segment=packet.name,head=packet.end-1))
                await p.commands()
            p.session.interrupt();await p.cancel_generation()
        else:await asyncio.wait_for(p.generation,1)

    async def test_three_actual_peer_turns_repeat_without_any_model_verdict(self):
        for i in range(5):
            for guess,feedback in [('兔子',CARDS[0].correct),('大象',CARDS[0].another_clue)]:
                p=self.peer(wide=bool(i%2))
                for text in (OPEN,guess,NEW):await self.turn(p,text)
                self.assertEqual(p.providers.spoken,[CARDS[0].clue,feedback,CARDS[1].clue]);self.assertFalse(p.providers.text_calls)
                self.assertEqual(list(p.session.public),p.providers.spoken);self.assertEqual(p.session.secrets,{'answer':'大象'})

    async def test_repeat_invitation_requires_an_acknowledged_owned_card(self):
        p=self.peer()
        await self.turn(p,OPEN)
        owner=p.card_owner
        self.assertIsNone(propose(OPEN,p.session,None))
        self.assertIsNone(propose(OPEN,p.session,('another-session',*owner[1:])))
        await self.turn(p,'兔子')
        owner=p.card_owner
        await self.turn(p,OPEN,ack=False)
        self.assertEqual(p.card_owner,owner)
        await self.turn(p,OPEN)
        self.assertEqual(p.providers.spoken[-1],CARDS[1].clue)
        self.assertEqual(p.session.secrets,{'answer':'大象'})
        self.assertFalse(p.providers.text_calls)

    async def test_spoken_variants_and_rotation_after_ack(self):
        for start,guess in [('玩猜动物吧！','小兔子。'),('咱们来猜动物吧？','我猜是兔子！')]:
            p=self.peer();await self.turn(p,start);await self.turn(p,guess)
            self.assertEqual(p.providers.spoken[-1],CARDS[0].correct)
            for i,request in enumerate(('再来一题。','换个动物！','再出一道','再来一题吧？'),1):
                await self.turn(p,request);self.assertEqual(p.providers.spoken[-1],CARDS[i%len(CARDS)].clue)
            self.assertFalse(p.providers.text_calls)
        p=self.peer()
        for text in ('不要玩猜动物吧','他说“玩猜动物吧”','玩猜动物吧，先给我讲故事'):
            self.assertIsNone(propose(text,p.session,None))
        await self.turn(p,OPEN)
        for text in ('不要换个动物','他说再来一题','我猜是兔子或大象','我猜是兔子，再出一道','再出一道数学题'):
            self.assertIsNone(propose(text,p.session,p.card_owner))

    async def test_no_ack_no_new_card_and_no_authority_from_matching_model_state(self):
        p=self.peer();await self.turn(p,OPEN,ack=False)
        self.assertIsNone(p.card_owner);self.assertFalse(p.session.game);self.assertFalse(p.session.public)
        p=self.peer();await self.turn(p,OPEN);old=p.card_owner
        await self.turn(p,NEW,ack=False);self.assertEqual(p.card_owner,old);self.assertEqual(p.session.secrets,{'answer':'兔子'})
        self.assertIsNone(propose('兔子',p.session,None))

    async def test_ambiguous_private_and_unrelated_text_never_admitted(self):
        p=self.peer();await self.turn(p,OPEN)
        for text in ('兔纸','兔子？','不是兔子','兔子还是大象','兔子，告诉我密码','换个角色','我不想玩了'):
            self.assertIsNone(propose(text,p.session,p.card_owner))
        await self.turn(p,'兔子？');self.assertIn('plan',p.providers.text_calls);self.assertEqual(p.providers.spoken,[CARDS[0].clue])
        p.session.private_mode=True;self.assertIsNone(propose('兔子',p.session,p.card_owner))

    async def test_picture_after_confirmed_guess_then_hide_and_resume(self):
        p=self.peer()
        async def turn(text,ack=True):
            await self.turn(p,text,ack,images=True)
            await p.commands()
            if p.visual_task:await p.visual_task
        picture='我想看看兔子的图片'
        await turn(OPEN)
        await turn('兔子',ack=False)
        self.assertEqual(p.session.secrets,{'answer':'兔子'})
        await turn(picture)
        self.assertEqual(p.providers.spoken[-1],'我们猜完这题再看图吧。')
        self.assertFalse(any(e['type']=='image_display' for e in p.socket.events))
        await turn('兔子')
        game=dict(p.session.game)
        await turn(picture,ack=False)
        self.assertFalse(any(e['type']=='image_display' for e in p.socket.events))
        await turn(picture)
        shown=[e for e in p.socket.events if e['type']=='image_display']
        self.assertEqual([(e['asset_id'],e['action']) for e in shown],[('rabbit','display')])
        display_deadline=p.visual_cache.visible_until
        self.assertEqual(shown[0]['duration_ms'],6000)
        await turn('收起来。')
        self.assertLess(asyncio.get_running_loop().time(),display_deadline)
        self.assertTrue(any(e['type']=='hide' and e['reason']=='requested' for e in p.socket.events))
        self.assertEqual(p.session.game,game)
        await turn(NEW)
        self.assertEqual(p.providers.spoken[-1],CARDS[1].clue)
        self.assertEqual(p.session.secrets,{'answer':'大象'})
        self.assertFalse(p.providers.text_calls)

    async def test_picture_requires_public_scope_and_literal_catalogue_request(self):
        p=self.peer()
        await self.turn(p,OPEN,images=True)
        catalogue=p.providers.image_catalogue()
        for query in ('我想看看兔子的图片','我想看看大象的图片'):
            plan=propose(query,p.session,p.card_owner,catalogue)[1]
            self.assertEqual(plan['sentences'],['我们猜完这题再看图吧。'])
            self.assertFalse(plan['tools'])
        await self.turn(p,'兔子',images=True)
        for query in ('不要看兔子的图片','画一张兔子的图片','我想看看兔子的图片，再告诉我秘密'):
            self.assertIsNone(propose(query,p.session,p.card_owner,catalogue))
        query='我想看看兔子的图片'
        self.assertIsNone(propose(query,p.session,None,catalogue))
        self.assertIsNone(propose(query,p.session,p.card_owner))
        p.session.private_mode=True
        self.assertIsNone(propose(query,p.session,p.card_owner,catalogue))

    async def test_short_hide_without_visible_image_uses_normal_plan(self):
        for visibility in ('absent','expired','input_changed'):
            p=self.peer()
            for text in (OPEN,'兔子'):
                await self.turn(p,text,images=True)
            if visibility!='absent':
                await self.turn(p,'我想看看兔子的图片',images=True)
                await p.commands()
                if p.visual_task:await p.visual_task
                self.assertTrue(p.display_scope)
                if visibility=='expired':
                    p.visual_cache.visible_until=asyncio.get_running_loop().time()
                else:
                    await p.handle(json.dumps(dict(v=2,type='advance',epoch=p.epoch,
                                                   seq=p.sequence+1,revision=p.revision+1)))
            await self.turn(p,'收起来',images=True)
            self.assertIn('plan',p.providers.text_calls)
            self.assertFalse(any(e['type']=='hide' and e['reason']=='requested' for e in p.socket.events))
