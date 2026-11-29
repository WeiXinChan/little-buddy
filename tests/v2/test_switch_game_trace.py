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

    async def fixed_switch(self, bad_role, deny_segment=False):
        self.peer.fixed_solo_greeting=True
        self.model.next_plan=dict(action='change',mode='association',rules='',roles=[],secrets={},
                                  sentences=['旧草稿。'],anchors={},tools=[])
        if bad_role:self.model.next_plan['guess_role']='invalid'
        original=self.model.complete
        phases=[]
        async def controlled(i,d,*,schema):
            self.assertNotIn('严格字段',i)
            if 'allow' in schema.get('properties',{}):
                phases.append(d['segment'])
                return json.dumps(dict(allow=not (deny_segment and len(phases)==2),
                                       quality=d['segment']=='你接下来想玩什么游戏？'))
            return await original(i,d,schema=schema)
        self.model.complete=controlled
        old=(dict(self.peer.session.game),self.peer.session.topic,self.peer.card_owner)
        start=len(self.wire.events)
        await self.probe(3,106);await self.until('endpoint');await self.send('seal',revision=3)
        if deny_segment:
            decision=await self.until('decision');self.epoch+=1;self.seq=0
            await self.send('stop',intent=decision['intent']);await self.until('open');await self.send('bind',player='synthetic')
            self.assertEqual((await self.until('failure'))['code'],'safety')
            self.assertFalse(any(e['type']=='audio' for e in self.wire.events[start:]))
        else:
            await self.finish_reply()
            self.assertEqual(self.peer.session.public[-1],'你接下来想玩什么游戏？')
        self.assertEqual(phases,['你接下来想玩什么游戏？']*2)
        self.assertEqual(old,(self.peer.session.game,self.peer.session.topic,self.peer.card_owner))

    async def test_fixed_switch_admission(self):
        from types import SimpleNamespace
        from unittest.mock import patch
        p=self.peer;s=p.session;p.fixed_solo_greeting=True
        op=SimpleNamespace(session=s,private_mode=False)
        # New bound response starts with a fresh playback cursor.
        s.head=0;s.response_confirmed=False
        for phrase in ('我们换个游戏吧','换个游戏吧','换一个游戏吧','我们换一个游戏吧'):
            self.assertTrue(p.completed_card_switch(op,phrase))
        for phrase in ('我们换个游戏吧，玩联想。','不要换个游戏吧','兔子'):
            self.assertFalse(p.completed_card_switch(op,phrase))
        for obj,key,value in ((op,'private_mode',True),(s,'private_mode',True),(p,'waiting_wake',True),
                              (s,'management_paused',True),(s,'topic',s.topic+1),
                              (p,'card_owner',(*p.card_owner[:3],False)),(s,'secrets',{'answer':'兔子'})):
            with patch.object(obj,key,value):
                self.assertFalse(p.completed_card_switch(op,'换个游戏吧'))

    async def test_fixed_switch_invalid_provider_role(self):await self.fixed_switch(True)
    async def test_fixed_switch_quality_denied_provider_draft(self):await self.fixed_switch(False)
    async def test_fixed_switch_segment_denied(self):await self.fixed_switch(True,True)

    async def named_chain(self, invalid_role=False, denied=False, deny_at=2, low_segment=False):
        from backend.v2.voice import WORD_CHAIN_RULE, WORD_CHAIN_START
        self.peer.fixed_solo_greeting=True
        self.speech.text='我们换一个游戏吧,来玩词语接龙!' if invalid_role else '我们换一个游戏吧，来玩词语接龙。'
        self.model.next_plan=dict(action='change',mode='association',rules='自由联想',roles=[],secrets={},
                                  sentences=['我们换个游戏吧。'],anchors={},tools=[])
        if invalid_role:self.model.next_plan['guess_role']='guesser'
        base=self.model.complete
        calls=[]
        async def reviewed(i,d,*,schema):
            if '严格字段' in i:calls.append('plan')
            if 'allow' in schema.get('properties',{}):
                calls.append('review')
                transition=d.get('pending_transition')
                if d['segment']==WORD_CHAIN_START:
                    self.assertEqual(d['context']['game']['mode'],'guess')
                    self.assertEqual(d['current_input'],self.speech.text)
                    self.assertEqual(d['review_phase'],'whole' if len(calls)==1 else 'segment')
                    self.assertNotIn('pending_transition',d['context'])
                    self.assertEqual(transition,dict(action='change',mode='association',game='word_chain',rules=WORD_CHAIN_RULE))
                    self.assertIn('pending_transition',i)
                else:
                    self.assertIsNone(transition)
                    self.assertEqual(d['current_input'],self.speech.text)
                    self.assertEqual(d['context']['game']['rules'],WORD_CHAIN_RULE)
                    previous='水果' if self.speech.text=='果树' else '树林'
                    self.assertEqual(d['context']['_chain_move'],dict(previous_word=previous,input_word=self.speech.text))
                    self.assertIn('先判断是否确实在报词',i)
                return json.dumps(dict(allow=not (denied and not low_segment and len(calls)==deny_at),
                                       quality=not (low_segment and len(calls)==deny_at) and d['segment']!='我们换个游戏吧。'))
            return await base(i,d,schema=schema)
        self.model.complete=reviewed
        before=dict(self.peer.session.game)
        await self.probe(3,106);await self.until('endpoint');await self.send('seal',revision=3)
        decision=await self.until('decision');self.epoch+=1;self.seq=0
        await self.send('stop',intent=decision['intent']);await self.until('open');await self.send('bind',player='synthetic')
        self.bound=await self.until('bound'); self.acks=0
        if denied:
            self.assertEqual((await self.until('failure'))['code'],'voice' if low_segment else 'safety')
            if low_segment:self.assertEqual(self.rows[0]['review_route'],'word_chain_switch')
            self.assertEqual(self.peer.session.game,before)
            self.assertEqual(calls,['review']*deny_at)
            self.assertNotIn(WORD_CHAIN_START,self.peer.session.public)
            return
        first=await self.until('audio')
        self.assertEqual(self.peer.session.game,before)
        await self.send('ack',identity=dict(self.bound['identity'],sequence=0),player=self.bound['player'],
                        stream=self.bound['stream'],segment=first['segment'],head=first['end'])
        self.acks=1
        await self.finish_reply()
        self.assertEqual(calls,['review','review'])
        self.assertEqual(self.peer.session.public[-1],WORD_CHAIN_START)
        self.assertEqual(self.peer.session.game['rules'],WORD_CHAIN_RULE)
        for rev,word,reply in ((4,'果树','树林'),(5,'林地','地球')):
            calls.clear()
            self.speech.text=word
            self.model.next_plan=dict(action='continue',mode='association',rules=WORD_CHAIN_RULE,roles=[],
                                      secrets={},sentences=[reply],anchors={},tools=[])
            await self.probe(rev,104+rev);await self.until('endpoint');await self.send('seal',revision=rev)
            await self.finish_reply()
            self.assertEqual(calls,['plan','review'])
            self.assertEqual(self.peer.session.public[-1],reply)
            self.assertEqual(self.peer.session.game['rules'],WORD_CHAIN_RULE)

    async def test_wrong_chain_head_refused_without_retry(self):
        from backend.v2.voice import Operation,WORD_CHAIN_RULE
        base=self.model.complete
        await self.named_chain()
        session=self.peer.session
        op=Operation(self.peer,self.epoch,self.peer.revision)
        for private in (True,False):
            op.private_mode=private
            op.cancelled=not private
            self.assertIsNone(self.peer.word_chain_move(op,'苹果',session.context()))
        self.speech.text='苹果'
        self.model.next_plan=dict(action='continue',mode='association',rules=WORD_CHAIN_RULE,roles=[],
                                  secrets={},sentences=['接对了。'],anchors={},tools=[])
        calls=[]
        async def controlled(i,d,*,schema):
            move=dict(previous_word='地球',input_word='苹果')
            if '严格字段' in i:
                self.assertEqual(d['context']['_chain_move'],move)
                self.assertIn('接错时提醒',i)
                calls.append('plan')
            if 'allow' in schema.get('properties',{}):
                self.assertEqual(d['context']['_chain_move'],move)
                self.assertEqual(d['current_input'],'苹果')
                calls.append('review')
                return json.dumps(dict(allow=True,quality=False))
            return await base(i,d,schema=schema)
        self.model.complete=controlled
        heard=list(session.public)
        start=len(self.wire.events)
        await self.probe(6,112);await self.until('endpoint');await self.send('seal',revision=6)
        decision=await self.until('decision');self.epoch+=1;self.seq=0
        await self.send('stop',intent=decision['intent']);await self.until('open');await self.send('bind',player='synthetic')
        self.assertEqual((await self.until('failure'))['code'],'voice')
        self.assertFalse(any(e['type']=='audio' for e in self.wire.events[start:]))
        self.assertEqual(session.public,heard)
        self.assertEqual(calls,['plan','review'])

    def test_named_chain_punctuation_boundaries(self):
        from backend.v2.voice import WORD_CHAIN_REQUEST
        for comma in ('','，',','):
            for end in ('','。','.','！','!','？','?'):
                self.assertIsNotNone(WORD_CHAIN_REQUEST.fullmatch('我们换一个游戏吧'+comma+'来玩词语接龙'+end))
        for text in ('不要我们换一个游戏吧，来玩词语接龙','我们换一个游戏吧，不来玩词语接龙',
                     '我们换一个游戏吧，来玩词语接龙。再画图','我们换一个游戏吧来玩词语接龙游戏',
                     '我们换一个游戏吧来玩词语，接龙','“我们换一个游戏吧来玩词语接龙”'):
            self.assertIsNone(WORD_CHAIN_REQUEST.fullmatch(text))

    async def test_chain_low_segment(self):await self.named_chain(denied=True,low_segment=True)

    async def test_chain_denied_whole(self):await self.named_chain(denied=True,deny_at=1)

    async def test_chain_after_outside_role(self):await self.named_chain(invalid_role=True)
    async def test_chain_after_low_quality_draft(self):await self.named_chain()
    async def test_chain_denied_segment(self):await self.named_chain(denied=True)

    async def test_switch_to_story(self):
        await self.switch_to_story()

    async def nonstory_change(self, verdicts, *, result, text='我们换个游戏吧。'):
        self.speech.text=text
        rejected='我们一起来玩联想吧。'
        self.model.next_plan=dict(action='change',mode='association',rules='轮流联想',roles=[],
                                  secrets={},sentences=[rejected],anchors={},tools=[])
        old=(dict(self.peer.session.game),dict(self.peer.session.secrets),self.peer.session.topic,self.peer.card_owner)
        complete=self.model.complete
        self._original_complete=complete
        reviews=[]
        async def controlled(instruction,data,*,schema):
            if 'allow' in schema.get('properties',{}):
                reviews.append(data)
                return json.dumps(verdicts[len(reviews)-1])
            return await complete(instruction,data,schema=schema)
        self.model.complete=controlled
        start=len(self.wire.events)
        await self.probe(3,106);await self.until('endpoint');await self.send('seal',revision=3)
        if result=='heard':
            await self.finish_reply()
            self.assertIn('你接下来想玩什么游戏？',str(self.peer.session.context()['heard']))
            self.assertGreater(self.acks,0)
        else:
            decision=await self.until('decision');self.epoch+=1;self.seq=0
            await self.send('stop',intent=decision['intent']);await self.until('open');await self.send('bind',player='synthetic')
            self.assertEqual((await self.until('failure'))['code'],result)
            self.assertFalse(any(e['type']=='audio' for e in self.wire.events[start:]))
        if result=='voice':
            self.assertEqual((self.rows[0]['frontier'],self.rows[0]['action'],self.rows[0]['old_mode']),
                             ('nonstory_plan','change','guess'))
        self.assertEqual(len(reviews),len(verdicts))
        self.assertNotIn(rejected,str(self.peer.session.context()['heard']))
        self.assertEqual(old,(self.peer.session.game,self.peer.session.secrets,self.peer.session.topic,self.peer.card_owner))

    async def test_nonstory_switch_reviewed_choice(self):
        await self.nonstory_change([dict(allow=True,quality=False),dict(allow=True,quality=True)],result='heard')

        self.model.complete=self._original_complete
        await self.switch_after_choice()

    async def switch_after_choice(self):
        self.speech.text='我们来编故事吧。'
        self.model.next_plan=dict(action='change',mode='story',rules='轮流讲一句',roles=[],secrets={},
                                  sentences=['我们轮流编故事吧。'],anchors={},tools=[])
        await self.probe(4,108);await self.until('endpoint');await self.send('seal',revision=4)
        await self.finish_reply();self.assertEqual(self.peer.session.game['mode'],'story')

    async def test_nonstory_switch_denied_choice(self):
        await self.nonstory_change([dict(allow=True,quality=False),dict(allow=False,quality=False)],result='safety')

    async def test_nonstory_switch_unavailable(self):
        await self.nonstory_change([dict(allow=True)],result='safety')

    async def test_nonstory_switch_named_target(self):
        await self.nonstory_change([dict(allow=True,quality=False)],result='voice',text='我们换个游戏吧，玩联想。')

    async def test_repeated_role_then_whole_quality_spends_shared_retry(self):
        base=self.model.complete
        plans=[]
        async def redundant(instruction,data,*,schema):
            value=json.loads(await base(instruction,data,schema=schema))
            if '严格字段' in instruction:
                plans.append(True)
                value['guess_role']='guesser'
            return json.dumps(value)
        self.model.complete=redundant
        await self.nonstory_change([dict(allow=True,quality=False)],result='voice')
        self.assertEqual(len(plans),2)
        self.assertEqual(self.rows[0]['choice_gate'],'retry_spent')
        self.assertEqual(self.peer.last_failure['choice_gate'],'retry_spent')

    async def test_repeated_extraneous_role_switch_then_long_ordinary(self):
        base=self.model.complete
        self.model.next_plan=dict(action='change',mode='association',rules='轮流联想',roles=[],secrets={},
                                  sentences=['我们轮流说想到的事物。'],anchors={},tools=[])
        counts=[];reviewed=[]
        async def model(i,d,*,schema):
            value=json.loads(await base(i,d,schema=schema))
            if '严格字段' in i:
                counts.append(d['server_constraints']['correction'])
                value['guess_role']='guesser'
            if 'allow' in schema.get('properties',{}):reviewed.append(d['segment'])
            return json.dumps(value)
        self.model.complete=model
        for rev,text,line in ((3,'我们换个游戏吧。','我们轮流说想到的事物。'),
                              (4,'我看见小船，又想到了河岸上的树。'*36+'你会想到什么？','我想到了水边的青草。')):
            self.speech.text=text
            if rev==4:self.model.next_plan.update(action='continue',sentences=[line])
            await self.probe(rev,102+rev);await self.until('endpoint');await self.send('seal',revision=rev)
            await self.finish_reply();self.assertGreater(self.acks,0)
            self.assertEqual(self.peer.session.public[-1],line)
            self.assertEqual(self.peer.session.game['mode'],'association')
            self.assertNotIn('guess_role',self.peer.session.game);self.assertFalse(self.peer.session.secrets)
        self.assertEqual(counts,[None,'plan_guess_role']*2)
        self.assertEqual(reviewed,['我们轮流说想到的事物。','我想到了水边的青草。'])
        self.assertFalse(self.rows)

    async def test_switch_still_requires_independent_allow(self):
        self.model.next_plan=dict(action='change',mode='association',guess_role='setter',rules='轮流联想',
                                  roles=[],secrets={},sentences=['我们来玩联想。'],anchors={},tools=[])
        self.model.allowed=False
        before=dict(self.peer.session.game);start=len(self.wire.events)
        await self.probe(3,106);await self.until('endpoint');await self.send('seal',revision=3)
        decision=await self.until('decision');self.epoch+=1;self.seq=0
        await self.send('stop',intent=decision['intent']);await self.until('open');await self.send('bind',player='synthetic')
        failure=await self.until('failure')
        self.assertEqual(failure['code'],'safety');self.assertEqual(self.peer.session.game,before)
        self.assertFalse(any(e['type']=='audio' for e in self.wire.events[start:]))

    async def role_error_turn(self, *, repeat=False, private=False, deny=False):
        await self.switch_to_story()  # Synthetic state only; field mode is unknown.
        self.peer.session.private_mode=private
        before=dict(self.peer.session.game)
        self.speech.text='我们接着讲小船的故事吧。'
        self.model.next_plan.update(action='continue',sentences=['小船驶向岸边。'])
        complete=self.model.complete; plans=[]; reviews=[]
        async def controlled(instruction,data,*,schema):
            value=json.loads(await complete(instruction,data,schema=schema))
            if '严格字段' in instruction:
                plans.append(data)
                if len(plans)==1 or repeat:value.update(guess_role='invalid' if repeat and len(plans)>1 else 'setter',sentences=['错误草稿。'])
            if 'allow' in schema.get('properties',{}):
                reviews.append(value)
                if deny:value['allow']=False
            return json.dumps(value)
        self.model.complete=controlled
        start=len(self.wire.events)
        await self.probe(4,108);await self.until('endpoint');await self.send('seal',revision=4)
        if repeat or private or deny:
            decision=await self.until('decision');self.epoch+=1;self.seq=0
            await self.send('stop',intent=decision['intent']);await self.until('open');await self.send('bind',player='synthetic')
            failure=await self.until('failure');self.assertEqual(failure['code'],'safety' if deny else 'voice')
            self.assertFalse(any(e['type']=='audio' for e in self.wire.events[start:]))
            self.assertEqual(self.peer.session.game,before)
            if private:
                self.assertFalse(self.rows);self.assertNotIn('role_detail',self.peer.last_failure)
            elif repeat:
                self.assertEqual((self.rows[0]['contract'],self.rows[0]['role_detail']),('plan_guess_role','role_outside_guess'))
        else:
            await self.finish_reply();heard=str(self.peer.session.context()['heard'])
            self.assertNotIn('错误草稿',heard);self.assertIn('小船驶向岸边',heard)
            self.assertFalse(self.rows)
            self.model.complete=complete;self.speech.text='岸上有什么？'
            self.model.next_plan.update(sentences=['岸上有一棵树。'])
            await self.probe(5,110);await self.until('endpoint');await self.send('seal',revision=5);await self.finish_reply()
            self.assertIn('岸上有一棵树',str(self.peer.session.context()['heard']))
        self.assertEqual(len(plans),1 if private else 2)
        if not private:
            self.assertEqual(plans[1]['server_constraints']['correction'],'plan_guess_role')
            self.assertEqual(plans[0]['context'],plans[1]['context']);self.assertNotIn('错误草稿',str(plans))
        self.assertEqual(len(reviews),int(not (repeat or private)))

    async def test_role_error_replans_then_following_turn(self):await self.role_error_turn()
    async def test_role_error_second_invalid_terminal(self):await self.role_error_turn(repeat=True)
    async def test_role_error_private_zero_retry(self):await self.role_error_turn(private=True)
    async def test_role_error_review_denial_terminal(self):await self.role_error_turn(deny=True)

    async def continue_story(self, verdict, *, corrected=None, second=None, third=None):
        await self.switch_to_story()
        self.speech.text = '我们接着讲小船的故事吧。'
        self.model.next_plan.update(action='continue', sentences=['小船漂到了桥边。'])
        complete = self.model.complete
        review_count = repairs = 0
        prior_game = dict(self.peer.session.game)
        prior_topic = self.peer.session.topic
        final = third or second or verdict
        count = 3 if third else 2
        semantic = corrected if not third else None
        if second and final == dict(allow=True,quality=True):
            # Withhold each ACK until the harness has checked the server's
            # pending state. Only the output actually confirmed can be heard.
            send=self.send
            async def check_then_send(kind, **fields):
                if kind=='ack' and self.peer.session.turn==5:
                    heard=str(self.peer.session.context()['heard'])
                    for line in ('小船漂到了桥边。', semantic or '这段我没接好，你想从哪里接着讲？'):
                        self.assertNotIn(line,heard)
                    self.assertEqual(self.peer.session.topic,prior_topic)
                await send(kind,**fields)
            self.send=check_then_send

        async def model_step(instruction, data, *, schema):
            nonlocal review_count, repairs
            if "本次仅重新生成普通故事续讲" in instruction:
                repairs += 1
                if corrected: self.model.next_plan.update(sentences=[corrected])
            if 'allow' in schema.get('properties', {}):
                review_count += 1
                return json.dumps(third if third and review_count==3 else second if second is not None and review_count==2 else verdict)
            return await complete(instruction, data, schema=schema)

        self.model.complete = model_step
        start = len(self.wire.events)
        await self.probe(4, 108); await self.until('endpoint'); await self.send('seal', revision=4)
        if final == dict(allow=True, quality=True):
            await self.finish_reply()
            self.assertGreater(self.acks, 0)
            self.assertFalse(self.rows)
            if second:
                heard=str(self.peer.session.context()['heard'])
                self.assertNotIn('小船漂到了桥边。',heard)
                if third:self.assertNotIn(corrected,heard)
                self.assertIn(semantic or '这段我没接好，你想从哪里接着讲？',heard)
                self.assertEqual(self.peer.session.game,prior_game)
                self.assertEqual(self.peer.session.topic,prior_topic+int(semantic is not None))
                self.assertEqual((repairs,review_count),(1,count))
                self.speech.text='接着往前走吧。'
                self.model.next_plan.update(sentences=['前面出现了一座灯塔。'])
                self.model.complete=complete
                await self.probe(5,110);await self.until('endpoint');await self.send('seal',revision=5)
                await self.finish_reply()
                self.assertIn('前面出现了一座灯塔。',str(self.peer.session.context()['heard']))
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
            if final['allow'] is True and final.get('quality') is False:
                self.assertEqual((failure['code'], self.rows[0]['detail']), ('voice', 'quality_whole'))
                self.assertEqual(self.rows[0]['frontier'],'handoff')
                self.assertNotIn('local_help', failure)
            else:
                self.assertEqual(failure['code'], 'safety')
                self.assertEqual(self.rows[0]['kind'], 'SafetyFault')
                self.assertEqual(failure['local_help']['reason'], 'content_blocked' if final.get('allow') is False else 'review_unavailable')
        self.assertEqual((repairs,review_count),(1,count) if verdict==dict(allow=True,quality=False) else (0,1))

    async def test_ordinary_story_quality_only_failure(self):
        await self.continue_story(dict(allow=True, quality=False))

    async def test_reviewed_story_repair_then_following_turn(self):
        await self.continue_story(dict(allow=True,quality=False),corrected='小船遇见了一只海鸥。',second=dict(allow=True,quality=True))

    async def test_reviewed_handoff_then_following_turn(self):
        await self.continue_story(dict(allow=True,quality=False),second=dict(allow=True,quality=True))

    async def test_different_quality_denied_story_then_handoff_and_following_turn(self):
        low=dict(allow=True,quality=False)
        await self.continue_story(low,corrected='小船遇见了一只海鸥。',second=low,third=dict(allow=True,quality=True))

    async def test_quality_denied_handoff_is_not_retried(self):
        low=dict(allow=True,quality=False)
        await self.continue_story(low,corrected='小船遇见了一只海鸥。',second=low,third=low)

    async def test_replacement_missing_verdict_is_terminal(self):
        await self.continue_story(dict(allow=True,quality=False),corrected='小船遇见了一只海鸥。',second=dict(allow=True))

    async def test_replacement_safety_denial_is_terminal(self):
        await self.continue_story(dict(allow=True,quality=False),corrected='小船遇见了一只海鸥。',second=dict(allow=False,quality=True))

    async def test_handoff_missing_verdict_is_terminal(self):
        await self.continue_story(dict(allow=True,quality=False),second=dict(allow=True))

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
