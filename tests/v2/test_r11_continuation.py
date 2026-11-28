"""Real authenticated loopback WSS; controlled supplier, no device or cloud."""
import asyncio
import base64
import json
import ssl
import subprocess
import tempfile
import unittest
from contextlib import asynccontextmanager
from pathlib import Path
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidStatus

from backend.v2.protocol import CONTRACT
from backend.v2.fixture import SyntheticPolicy,SyntheticProviders
from backend.v2.server import voice_server


class Supplier(SyntheticProviders):
    def __init__(self):
        self.gates=[asyncio.Event(),asyncio.Event()]
        self.answer_calls=0;self.tts=[]

    @asynccontextmanager
    async def answer(self,text,context):
        self.answer_calls+=1
        async def lines():
            yield '第一句。'
            yield '第二句。'
        yield lines()

    @asynccontextmanager
    async def synthesize(self,text,rate):
        index=len(self.tts);self.tts.append(text)
        async def frames():
            await self.gates[index].wait()
            yield bytes(range(240))*2
            yield bytes(reversed(range(240)))*2
        yield frames()


class R11(unittest.IsolatedAsyncioTestCase):
    version=1
    async def asyncSetUp(self):
        temp=tempfile.TemporaryDirectory();self.addCleanup(temp.cleanup);root=Path(temp.name)
        subprocess.run(['openssl','req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256',
            '-nodes','-days','1','-subj','/CN=localhost','-addext','subjectAltName=DNS:localhost',
            '-keyout',str(root/'key'),'-out',str(root/'cert')],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,check=True)
        tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.load_cert_chain(root/'cert',root/'key')
        self.tls=ssl.create_default_context(cafile=str(root/'cert'));self.token='TestOnly'*5
        self.provider=self.make_provider() if hasattr(self,'make_provider') else Supplier()
        class Observer:
            def attach(_,p):self.peer=p
        srv=await voice_server('127.0.0.1',0,tls,self.token,self.provider,SyntheticPolicy(),
                                continuation=True,failure_observation=Observer())
        async def stop():srv.close();await srv.wait_closed()
        self.addAsyncCleanup(stop)
        self.uri='wss://localhost:%d/v2/voice'%srv.sockets[0].getsockname()[1]
        self.ws=await self.connect('offer' if self.version==1 else 'offer2')
        await self.setup_request()

    async def setup_request(self):
        await self.frame('wake',0,0);await self.frame('wake_solo',0,1)
        d=await self.until('decision')
        await self.frame('stop',1,0,intent=d['intent']);await self.until('open')
        await self.frame('bind',1,1,player='p',features=['images_v2'],image_contract=CONTRACT)
        self.bound=await self.until('bound')
        self.proof=dict(v=2,type='resume',ticket=self.bound['r11_ticket'],released=True,head=0,
                        **{k:self.bound[k] for k in ('epoch','session','revision','turn','stream')})
        if self.version==2:self.proof['phase']='bound'
        self.original_deadline=self.peer.input_budget.deadline
        self.original_expiry=self.peer.session.expires

    async def connect(self,mode,token=None):
        ws=await connect(self.uri,ssl=self.tls,additional_headers={'Authorization':'Bearer '+(token or self.token),'X-R11':mode})
        self.addAsyncCleanup(ws.close);return ws

    async def frame(self,kind,epoch,seq,**fields):
        await self.ws.send(json.dumps(dict(v=2,type=kind,epoch=epoch,seq=seq,**fields)))

    async def until(self,kind):
        async with asyncio.timeout(1):
            while True:
                e=json.loads(await self.ws.recv())
                if e['type']==kind:return e
                self.assertNotEqual(e['type'],'failure')

    async def lost(self):
        self.ws.transport.abort()
        async with asyncio.timeout(1):
            while self.peer.socket.socket is not None and not self.peer.closed:await asyncio.sleep(.001)

    async def try_resume(self,**changes):
        ws=await self.connect('resume' if self.version==1 else 'resume2')
        await ws.send(json.dumps(dict(self.proof,**changes)));return ws

    async def ack(self,e,seq,ack_seq):
        await self.frame('ack',1,seq,identity=dict(self.bound['identity'],sequence=ack_seq),
                         player='p',stream=e['stream'],segment=e['segment'],head=e['end'])

    async def successful(self,partial):
        seq=2;ack_seq=0
        if partial:
            self.provider.gates[0].set()
            for i in range(2):
                e=await self.until('audio');self.assertEqual(e['r11_sentence_end'],i==1)
                await self.ack(e,seq,ack_seq);seq+=1;ack_seq+=1
            self.proof['head']=480
            async with asyncio.timeout(1):
                while self.peer.session.head!=480:await asyncio.sleep(.001)
        await self.lost()
        # TTS can produce while detached. There is no pending send or fake ACK.
        for gate in self.provider.gates:gate.set()
        await asyncio.sleep(.02)
        self.assertFalse(self.peer.session.pending)
        self.ws=await self.try_resume();result=await self.until('resumed')
        self.assertEqual((result['next_seq'],result['next_ack_seq']),(seq,ack_seq))
        head=self.proof['head'];self.assertEqual(result['head'],head)
        for _ in range(2 if partial else 4):
            e=await self.until('audio');self.assertEqual(e['start'],head);head=e['end']
            await self.ack(e,seq,ack_seq);seq+=1;ack_seq+=1
        await self.until('reply_end')
        self.assertEqual(self.peer.session.public,['第一句。','第二句。'])
        self.assertEqual(self.peer.input_budget.deadline,self.original_deadline)
        self.assertEqual(self.peer.session.expires,self.original_expiry)
        self.assertEqual(self.provider.tts,['第一句。','第二句。']);self.assertEqual(self.provider.answer_calls,1)
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()

    async def test_before_first_pcm(self):await self.successful(False)
    async def test_verified_first_sentence(self):await self.successful(True)

    async def test_ambiguous_ack_loss(self):
        self.provider.gates[0].set();await self.until('audio');await self.lost()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()
        self.assertEqual(self.peer.session.public,[])

    async def test_live_owner_and_wrong_device_denied(self):
        with self.assertRaises(InvalidStatus):await self.connect('resume','wrong')
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()
        self.assertIsNotNone(self.peer.socket.socket)

    async def test_wrong_ticket_then_stale_scope(self):
        await self.lost()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume(ticket='wrong')).recv()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume(revision=1)).recv()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()

    async def test_unconfirmed_native_release(self):
        await self.lost()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume(released=False)).recv()

    async def test_expiry_while_detached(self):
        await self.lost();self.peer.session.clock=lambda:self.original_deadline+.01
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()

    async def test_private_transition_revokes(self):
        await self.lost();self.peer.session.private_mode=True
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()

class V2Bound(R11):
    version=2

    async def test_mid_sentence_reuses_only_unplayed_pcm_suffix(self):
        self.provider.gates[0].set()
        for i in range(2):
            packet=await self.until('audio');await self.ack(packet,2+i,i)
        self.provider.gates[1].set()
        partial=await self.until('audio');last=await self.until('audio')
        # Native head advanced 100 frames into the second sentence.
        await self.ack(dict(partial,end=580),4,2)
        async with asyncio.timeout(1):
            while self.peer.session.head!=580:await asyncio.sleep(.001)
        self.assertEqual(self.peer.session.public,['第一句。'])
        await self.lost()
        self.ws=await self.try_resume(head=580);r=await self.until('resumed')
        self.assertEqual((r['head'],r['next_seq'],r['next_ack_seq']),(580,5,3))
        tail=await self.until('audio')
        self.assertEqual((tail['segment'],tail['start'],tail['end']),(partial['segment'],580,720))
        self.assertEqual(base64.b64decode(tail['pcm']),base64.b64decode(partial['pcm'])[200:])
        await self.ack(tail,5,3)
        rest=await self.until('audio');self.assertEqual(rest,last)
        await self.ack(rest,6,4);await self.until('reply_end')
        self.assertEqual(self.peer.session.public,['第一句。','第二句。'])
        self.assertEqual(self.provider.answer_calls,1);self.assertEqual(len(self.provider.tts),2)

    async def test_unverified_newer_native_head_does_not_commit_tail(self):
        self.provider.gates[0].set()
        for i in range(2):await self.ack(await self.until('audio'),2+i,i)
        self.provider.gates[1].set();await self.until('audio')
        self.assertEqual(self.peer.session.public,['第一句。'])
        await self.lost()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume(head=600)).recv()
        self.assertEqual(len(self.provider.tts),2)

    async def test_disconnect_during_real_image_transaction_denied(self):
        self.assertTrue(self.peer.images_enabled)
        # Populate an active display scope, not a capability bit.
        self.peer.display_scope={'session':self.peer.session.session,'epoch':1}
        await self.lost()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()

    async def test_management_revokes_ticket(self):
        await self.frame('management_pause',2,0,session=self.bound['session'],turn=self.bound['turn'],revision=1)
        await self.until('management_state')
        await self.lost()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()


class V2Accepted(unittest.IsolatedAsyncioTestCase):
    version=2
    asyncSetUp=R11.asyncSetUp
    connect=R11.connect
    try_resume=R11.try_resume
    lost=R11.lost
    until=R11.until
    frame=R11.frame
    ack=R11.ack

    async def setup_request(self):
        self.entered=asyncio.Event();self.release=asyncio.Event();self.asr=0;self.endpoint=0
        @asynccontextmanager
        async def recognize(rate):
            self.asr+=1
            class Reader:
                async def write(_,pcm):pass
                async def finish(_):
                    self.entered.set();await self.release.wait();return '合成问题'
            yield Reader()
        async def endpoint(text,context):
            self.endpoint+=1;return dict(completion='complete',meaning='new_turn')
        self.provider.recognize=recognize;self.provider.endpoint=endpoint
        await self.frame('wake',0,0);await self.frame('advance',0,1,revision=1)
        await self.frame('input',0,2,pcm=base64.b64encode(bytes(640)).decode(),speech=True,age_ms=0)
        await self.frame('probe',0,3,revision=1)
        self.pending=await self.until('r11_pending');await self.entered.wait()
        self.deadline=self.peer.input_budget.deadline

    async def transfer(self,e):
        self.proof=dict(v=2,type='resume',ticket=e['r11_ticket'],released=True,head=0,stream=-1,
                        phase=e['r11_phase'],**{k:e[k] for k in ('epoch','revision','session','turn')})
        await self.lost()
        self.release.set()
        self.ws=await self.try_resume()
        r=await self.until('resumed');self.assertEqual(r['phase'],e['r11_phase'])
        self.assertEqual(self.deadline,self.peer.input_budget.deadline)

    async def flow(self,at):
        if at=='probe':await self.transfer(self.pending)
        else:self.release.set()
        endpoint=await self.until('endpoint')
        if at=='endpoint':await self.transfer(endpoint)
        await self.frame('seal',0,4,revision=1)
        decision=await self.until('decision')
        if at=='decision':await self.transfer(decision)
        await self.frame('stop',1,0,intent=decision['intent']);opened=await self.until('open')
        if at=='open':await self.transfer(opened)
        await self.frame('bind',1,1,player='p',features=['images_v2'],image_contract=CONTRACT);self.bound=await self.until('bound')
        self.assertNotIn('r11_ticket',self.bound)
        for gate in self.provider.gates:gate.set()
        for i in range(4):await self.ack(await self.until('audio'),2+i,i)
        await self.until('reply_end')
        self.assertEqual((self.asr,self.endpoint,self.provider.answer_calls,len(self.provider.tts)),(1,1,1,2))
        self.assertEqual(self.peer.session.public,['第一句。','第二句。'])

    async def test_accepted_asr_in_flight(self):await self.flow('probe')
    async def test_accepted_endpoint_before_seal(self):await self.flow('endpoint')
    async def test_accepted_decision_before_stop(self):await self.flow('decision')
    async def test_accepted_open_before_bind(self):await self.flow('open')

    async def test_resume_cannot_submit_original_probe_twice(self):
        await self.transfer(self.pending)
        await self.frame('probe',0,4,revision=1)
        with self.assertRaises(ConnectionClosed):
            while True:await self.ws.recv()
        self.assertEqual(self.asr,1);self.assertLessEqual(self.endpoint,1)
        self.assertEqual(self.provider.answer_calls,0)

    async def test_previous_provider_retry_exhausts_shared_budget(self):
        self.peer.input_budget.read_retry_revision=1
        self.proof=dict(v=2,type='resume',ticket=self.pending['r11_ticket'],released=True,head=0,
                        stream=-1,epoch=0,revision=1,session=self.peer.session.session,turn=0,phase='probe')
        await self.lost()
        with self.assertRaises(ConnectionClosed):await (await self.try_resume()).recv()
        self.release.set();self.assertEqual(self.asr,1)

class V2Planning(unittest.IsolatedAsyncioTestCase):
    version=2
    asyncSetUp=R11.asyncSetUp
    setup_request=V2Accepted.setup_request
    connect=R11.connect
    try_resume=R11.try_resume
    lost=R11.lost
    until=R11.until
    frame=R11.frame
    ack=R11.ack

    def make_provider(self):
        from backend.v2.companion import UnifiedProviders
        from tests.v2.test_m05 import Model,plan
        self.plan_entered=asyncio.Event();self.plan_release=asyncio.Event();self.calls=[]
        outer=self
        class ControlledModel(Model):
            async def complete(self,instruction,data,**kw):
                kind=('plan' if '严格字段' in instruction else 'facts' if '提取孩子' in instruction
                      else 'review' if '审核下一个' in instruction else 'other')
                outer.calls.append(kind)
                if kind=='plan':
                    outer.plan_entered.set();await outer.plan_release.wait()
                return await super().complete(instruction,data,**kw)
        self.speech=Supplier()
        return UnifiedProviders(self.speech,ControlledModel(plan(anchors={},tools=[])))

    async def test_concurrent_plan_facts_keep_original_tasks(self):
        self.release.set();await self.until('endpoint');await self.frame('seal',0,4,revision=1)
        d=await self.until('decision');await self.frame('stop',1,0,intent=d['intent'])
        await self.until('open');await self.frame('bind',1,1,player='p',features=['images_v2'],image_contract=CONTRACT)
        self.bound=await self.until('bound');await self.plan_entered.wait()
        self.proof=dict(v=2,type='resume',ticket=self.bound['r11_ticket'],released=True,head=0,phase='bound',
                        **{k:self.bound[k] for k in ('epoch','revision','session','turn','stream')})
        await self.lost()
        self.ws=await self.try_resume();await self.until('resumed')
        self.plan_release.set();self.speech.gates[0].set()
        for i in range(2):await self.ack(await self.until('audio'),2+i,i)
        await self.until('reply_end')
        self.assertCountEqual(self.calls,['plan','facts','review'])
        self.assertEqual((self.asr,self.endpoint,len(self.speech.tts)),(1,1,1))
        self.assertEqual(self.peer.session.public,self.speech.tts)
