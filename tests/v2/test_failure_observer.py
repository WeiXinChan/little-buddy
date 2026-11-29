"""Metadata-only observations; synthetic provider injections, never live calls."""
import asyncio,json,unittest
from contextlib import asynccontextmanager
from unittest.mock import patch
from backend.v2.failure_observer import FailureWindow,metadata,record
from backend.v2.voice import VoicePeer,Operation
from backend.v2.companion import UnifiedProviders,CompanionPolicy,ModelError
from backend.v2.diagnostics import mark_contract,mark_contract_detail
from tests.v2 import test_post_solo_probe as protocol

class Controls(unittest.TestCase):
    def peer(self):
        return VoicePeer(protocol.Wire(),object(),object(),clock=protocol.Clock())
    def test_default_disabled_and_cli(self):
        from backend.v2.live import parser
        self.assertFalse(parser().get_default('observe_failures'))
        p=self.peer()
        with patch('backend.v2.failure_observer.metadata',side_effect=AssertionError('must_not_allocate')):
            record(p,Operation(p,0,0),'plan',RuntimeError())
        self.assertFalse(hasattr(p,'failure_observer'))
    def test_fixed_enum_and_no_exception_body_or_arbitrary_class(self):
        class SECRET_CLASS(Exception):
            def __str__(self):raise AssertionError('never stringify')
        error=SECRET_CLASS('PRIVATE_BODY');error.contract_diagnostic=['PRIVATE'];error.contract_detail={'PRIVATE':1}
        self.assertEqual(metadata('PRIVATE_STAGE',error),dict(stage='unknown',kind='unknown',contract='unknown'))
        error=mark_contract_detail(mark_contract(ModelError('PRIVATE'),'plan_anchors'),'anchor_index_type')
        self.assertEqual(metadata('plan',error),dict(stage='plan',kind='ModelError',contract='plan_anchors',detail='anchor_index_type'))
    def test_safety_reason_is_allowlisted_at_both_boundaries(self):
        from backend.v2.safety import SafetyFault
        rows = []
        peer = self.peer()
        FailureWindow(rows.append).attach(peer)
        op = Operation(peer, 0, 0)
        for reason in ('content_blocked', 'review_unavailable'):
            record(peer, op, 'safety', SafetyFault(reason))
        error = SafetyFault('content_blocked')
        error.reason = 'PRIVATE_PROVIDER_BODY'
        self.assertEqual(metadata('safety', error)['safety_reason'], 'unknown')
        peer.failure_observer.record(peer, op, dict(kind='SafetyFault', safety_reason=error.reason))
        record(peer, op, 'safety', RuntimeError('PRIVATE_PROVIDER_BODY'))
        self.assertEqual([row.get('safety_reason') for row in rows],
                         ['content_blocked', 'review_unavailable', 'unknown', None])
        self.assertNotIn('PRIVATE', json.dumps(rows))

    def test_peer_record_and_time_limits_are_shared_not_renewed(self):
        clock=protocol.Clock();rows=[];window=FailureWindow(rows.append,clock=clock)
        for _ in range(6):
            p=self.peer();window.attach(p)
            for _ in range(10):record(p,Operation(p,0,0),'plan',RuntimeError('PRIVATE'))
        self.assertEqual((window.peers,window.records,len(rows)),(4,16,16))
        self.assertEqual({r['record'] for r in rows},{1,2,3,4})
        rows=[];window=FailureWindow(rows.append,clock=clock);p=self.peer();window.attach(p)
        clock.now+=900;record(p,Operation(p,0,0),'plan',RuntimeError());window.attach(self.peer())
        self.assertFalse(rows);self.assertEqual(window.peers,1)
    def test_stale_private_and_replacement_peer_cannot_become_current(self):
        for change in ('revision','epoch','turn','connection','session','private','cancel','closed','management','lease'):
            with self.subTest(change=change):
                rows=[];p=self.peer();window=FailureWindow(rows.append);window.attach(p);op=Operation(p,0,0)
                if change=='revision':p.revision+=1
                elif change=='epoch':p.epoch+=1
                elif change=='turn':p.session.turn+=1
                elif change=='connection':p.session.connection+=1
                elif change=='session':p.session=self.peer().session
                elif change=='private':p.session.private_mode=True
                elif change=='cancel':op.cancelled=True
                elif change=='closed':p.closed=True
                elif change=='management':p.session.management_paused=True
                elif change=='lease':p.session.clock.now=116
                record(p,op,'plan',RuntimeError());self.assertFalse(rows)
    def test_private_word_chain_route_is_not_stored_or_emitted(self):
        from backend.v2.voice import Operation
        from backend.v2.review import QualityFault
        from backend.v2.failure_observer import FailureWindow,record
        for start,end in ((True,True),(True,False),(False,True)):
            peer=self.peer();peer.session.private_mode=start
            op=Operation(peer,0,0);rows=[];FailureWindow(rows.append).attach(peer)
            peer.session.private_mode=end
            fault=QualityFault('segment');fault.review_route='word_chain_switch'
            record(peer,op,'safety',fault)
            self.assertFalse(rows)
            self.assertNotIn('review_route',getattr(peer,'last_failure',{}) or {})

    def test_private_and_transition_timeout_do_not_spend_allowance(self):
        from backend.v2.failure_observer import timeout
        for initial,current in ((True,True),(True,False),(False,True)):
            p=self.peer();rows=[];w=FailureWindow(rows.append);w.attach(p)
            p.session.private_mode=initial;op=Operation(p,0,0);p.session.private_mode=current
            timeout(p,'output_generation',op)
            if current:timeout(p,'session_monitor')
            self.assertEqual((rows,w.records,p.failure_observer.records),([],0,0))

    def test_response_none_revision_cannot_borrow_new_revision(self):
        rows=[];p=self.peer();window=FailureWindow(rows.append);window.attach(p);op=Operation(p,0)
        p.revision=1;record(p,op,'plan',RuntimeError(),revision=0);self.assertFalse(rows)
    def test_observer_failure_isolated_and_disabled(self):
        def broken(row):raise RuntimeError('PRIVATE_OBSERVER')
        p=self.peer();window=FailureWindow(broken);window.attach(p)
        record(p,Operation(p,0,0),'plan',RuntimeError());self.assertTrue(window.disabled)
        record(p,Operation(p,0,0),'plan',RuntimeError());self.assertEqual(window.records,1)
    def test_namespace_sink_has_only_whitelisted_scalars(self):
        import io
        from backend.v2.failure_observer import journal_sink
        rows=[];p=self.peer();window=FailureWindow(rows.append);window.attach(p)
        p.failure_observer.record(p,Operation(p,0,0),dict(stage='plan',kind='PRIVATE',contract='PRIVATE',detail='PRIVATE',body='PRIVATE'))
        output=io.StringIO()
        with patch('sys.stderr',output):journal_sink(rows[0])
        value=json.loads(output.getvalue());self.assertNotIn('PRIVATE',output.getvalue())
        self.assertEqual(set(value),{'service','event','stage','kind','contract','detail','peer','record','turn','epoch','revision','elapsed_ms'})
    def test_async_observer_is_rejected_without_orphan(self):
        async def async_sink(row):pass
        with self.assertRaises(ValueError):FailureWindow(async_sink)
        p=self.peer();window=FailureWindow(lambda row:async_sink(row));window.attach(p)
        record(p,Operation(p,0,0),'plan',RuntimeError());self.assertTrue(window.disabled)
    def test_same_peer_cannot_reopen_its_record_allowance(self):
        rows=[];p=self.peer();window=FailureWindow(rows.append);window.attach(p)
        for _ in range(8):
            window.attach(p);record(p,Operation(p,0,0),'plan',RuntimeError())
        self.assertEqual(window.peers,1);self.assertEqual(len(rows),4)
    def test_release_package_selects_module(self):
        from backend.v2.release import selected
        self.assertTrue(selected('backend/v2/failure_observer.py'))

class FailureTLS(unittest.IsolatedAsyncioTestCase):
    async def scenario(self,injection,sink=None):
        # Use exactly production authenticated TLS, Session, ASR/endpoint/PLAN/
        # FACTS/review gates and wire ACK; only providers are synthetic.
        t=protocol.ResolutionTLS('test_solo_full_reply_then_next_probe_and_turn_are_not_stale')
        rows=[]
        def collect(row):
            rows.append(row)
            if sink is not None:sink(row)
        window=FailureWindow(collect)
        from backend.v2 import server as production_server
        serve=production_server.voice_server
        def observed_server(*args,**kwargs):
            return serve(*args,**kwargs,failure_observation=window)
        with patch('backend.v2.server.voice_server',observed_server):await t.asyncSetUp()
        self.assertEqual(window.peers,1)
        @asynccontextmanager
        async def intro(rate):
            class R:
                async def write(self,pcm):pass
                async def finish(self):return '你好瓦力，请介绍一下你自己。'
            yield R()
        t.speech.recognize=intro
        try:
            await t.probe(1,110);await t.until('endpoint');await t.send('seal',revision=1);await t.finish_reply()
            self.assertEqual(t.peer.session.turn,2)
            before=len([r for r in t.wire.events if r['type']=='audio'])
            # Same synthetic text, continuation invalidates the earlier snapshot.
            t.model.block=True;await t.probe(2,111);await t.model.entered.get() # first previous entry
            async with asyncio.timeout(1):
                while t.model.endpoint_calls<2:await asyncio.sleep(0)
            await t.probe(3,111.6)
            async with asyncio.timeout(1):
                while t.peer.revision!=3 or t.model.endpoint_calls<3:await asyncio.sleep(0)
            t.model.release.set();await t.until('endpoint')
            if injection in ('private_enter','private_current','private_leave','public_quality'):
                t.peer.session.private_mode=injection in ('private_current','private_leave')
                t.model.next_plan['action']={'private_enter':'private','private_leave':'leave'}.get(injection,'continue')
                complete=t.model.complete
                async def low(instruction,data,*,schema=None):
                    if 'allow' in schema.get('properties',{}):return json.dumps(dict(allow=True,quality=False))
                    return await complete(instruction,data,schema=schema)
                t.model.complete=low
            elif injection=='plan':
                t.model.next_plan['anchors']={'synthetic':True}
            elif injection=='facts':
                t.model.extracted=[dict(key='preference',value='synthetic',source_id='bad',source_text='bad')]
                # Model fixture intentionally drops source fields: force contract failure directly.
                async def invalid_facts(text):raise mark_contract(ModelError('PRIVATE'),'fact_source_mismatch')
                t.providers.facts=invalid_facts
            elif injection in ('plan_quota','review_quota'):
                from backend.v2.voice import VoiceFault
                complete=t.model.complete
                async def reject(instruction,data,*,schema=None):
                    if ('审核下一个' in instruction if injection=='review_quota' else 'action' in schema.get('properties',{})):
                        raise VoiceFault('quota')
                    return await complete(instruction,data,schema=schema)
                t.model.complete=reject
            elif injection=='review':t.model.allowed=False
            elif injection in ('tts','tts_quota'):
                @asynccontextmanager
                async def broken(*args):
                    from backend.dashscope import SpeechTaskError
                    if injection=='tts_quota':raise SpeechTaskError('AllocationQuota.FreeTierOnly')
                    raise RuntimeError('PRIVATE_TTS');yield
                t.speech.synthesize=broken
            from copy import deepcopy
            before_game=deepcopy(t.peer.session.game);before_public=list(t.peer.session.public)
            await t.send('seal',revision=3)
            if injection:
                async with asyncio.timeout(2):
                    while True:
                        event=await t.wire.outgoing.get()
                        if event['type']=='decision':
                            t.epoch+=1;t.seq=0;await t.send('stop',intent=event['intent'])
                        elif event['type']=='open':await t.send('bind',player='synthetic-failure')
                        elif event['type']=='failure':failure=event;break
                        elif event['type']=='audio':self.fail('bad candidate cannot emit audio')
                await t.peer.generation
                self.assertEqual(len([r for r in t.wire.events if r['type']=='audio']),before)
                if injection.startswith('private_') or injection=='public_quality':
                    self.assertEqual(failure['code'],'voice')
                    self.assertEqual(t.peer.session.private_mode,injection in ('private_enter','private_current'))
                    public=injection=='public_quality'
                    self.assertEqual((len(rows),window.records,t.peer.failure_observer.records),(int(public),)*3)
                    summary=t.peer.last_failure
                    self.assertEqual((summary['stage'],summary['kind'],summary['detail']),
                                     ('safety','QualityFault','quality_whole'))
                    trace={'frontier','action','old_mode'}
                    if public:
                        self.assertEqual(summary['frontier'],'nonstory_plan')
                        self.assertEqual(summary['action'],'continue')
                        self.assertEqual(summary['old_mode'],before_game.get('mode','none'))
                        self.assertEqual({k:summary[k] for k in trace},{k:rows[0][k] for k in trace})
                    else:
                        self.assertTrue((trace|{'choice_gate'}).isdisjoint(summary))
                    return
                self.assertEqual(len(rows),1)
                self.assertEqual(t.peer.session.game,before_game);self.assertEqual(t.peer.session.public,before_public)
                self.assertFalse(t.peer.session.pending)
                # The fixture repeats the legacy numeric DTO despite the inline repair schema.
                expected={'plan':('plan','ModelError','plan_structure'),'facts':('facts','ModelError','fact_source_mismatch'),
                          'plan_quota':('plan','VoiceFault','unknown'),'review_quota':('safety','SafetyFault','unknown'),
                          'review':('safety','SafetyFault','unknown'),'tts':('synthesis','RuntimeError','unknown'),'tts_quota':('synthesis','SpeechTaskError','unknown')}
                self.assertEqual(tuple(rows[0][k] for k in ('stage','kind','contract')),expected[injection])
                if injection in ('tts_quota','plan_quota'):self.assertEqual(failure['code'],'quota')
                if injection=='review_quota':self.assertEqual(failure['code'],'safety')
                self.assertNotIn('stage',failure);self.assertNotIn('contract',failure)
                if sink is not None:self.assertTrue(window.disabled)
                return rows[0]
            await t.finish_reply();self.assertEqual(t.peer.session.turn,3)
            self.assertFalse(rows)
        finally:
            await t.asyncTearDown()
            self.assertFalse(t.peer.quarantined)
            self.assertFalse(any(not task.done() for task in t.peer.retired_tasks))
    async def test_private_whole_quality_and_transitions_preserve_wire_without_rows(self):
        for case in ('private_enter','private_current','private_leave','public_quality'):
            with self.subTest(case=case):await self.scenario(case)

    async def test_intro_full_ack_then_same_text_continuation_failures(self):
        for stage in ('plan','facts','review','tts','tts_quota','plan_quota','review_quota'):
            with self.subTest(stage=stage):await self.scenario(stage)
    async def test_successful_reply_emits_no_failure_record(self):
        # Success has no failure record; throwing observer on a failure is checked
        # separately below and still delivers the original failure wire.
        await self.scenario(None)

    async def test_throwing_observer_preserves_failure_wire_and_cleanup(self):
        def broken(row):raise RuntimeError('PRIVATE')
        await self.scenario('plan',broken)

    async def test_same_rabbit_probe_distinguishes_asr_and_endpoint_quota(self):
        from backend.dashscope import SpeechTaskError
        from backend.v2.voice import VoiceFault
        for stage in ('asr','endpoint'):
            t=protocol.ResolutionTLS('test_solo_full_reply_then_next_probe_and_turn_are_not_stale')
            await t.asyncSetUp()
            try:
                rows=[];FailureWindow(rows.append).attach(t.peer)
                t.speech.text='兔子'
                if stage=='asr':
                    @asynccontextmanager
                    async def exhausted(rate):
                        raise SpeechTaskError('AllocationQuota.FreeTierOnly')
                        yield
                    t.speech.recognize=exhausted
                else:
                    async def exhausted_endpoint(text,context):
                        self.assertEqual(text,'兔子')
                        raise VoiceFault('quota')
                    t.providers.endpoint=exhausted_endpoint
                await t.probe(1,110)
                event=await t.until('failure')
                self.assertEqual(event['code'],'quota')
                self.assertEqual([row['stage'] for row in rows],[stage])
            finally:await t.asyncTearDown()
