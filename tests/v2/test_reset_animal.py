"""Two authenticated sockets to one listener, no resume ticket or real provider."""
import asyncio,base64,json,ssl,subprocess,tempfile,unittest
from pathlib import Path
from websockets.asyncio.client import connect
from backend.v2.server import voice_server
from backend.v2.companion import UnifiedProviders,CompanionPolicy
from backend.v2.animal_cards import CARDS
from tests.v2.test_post_solo_probe import SpeechFixture,EndpointModel

CHOICE='你想聊聊这个动物，还是想玩猜动物游戏？'

class Fresh(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.peers=[]
        class Observe:
            attach=self.peers.append
        tmp=tempfile.TemporaryDirectory();self.addCleanup(tmp.cleanup)
        root=Path(tmp.name);key=root/'key';cert=root/'cert'
        subprocess.run(['openssl','req','-x509','-newkey','rsa:2048','-nodes','-days','1','-subj','/CN=localhost',
                        '-addext','subjectAltName=DNS:localhost','-keyout',str(key),'-out',str(cert)],check=True,
                       stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.load_cert_chain(cert,key)
        self.trust=ssl.create_default_context(cafile=cert)
        self.speech=SpeechFixture();self.model=EndpointModel()
        self.server=await voice_server('127.0.0.1',0,tls,'A'*32,UnifiedProviders(self.speech,self.model),CompanionPolicy(),
                                     animal_cards_enabled=True,fixed_solo_greeting=True,failure_observation=Observe())
        self.addAsyncCleanup(self.close_server)
        await self.wake()
    async def close_server(self):
        self.server.close();await self.server.wait_closed()
    async def send(self,kind,**fields):
        await self.ws.send(json.dumps(dict(v=2,type=kind,epoch=self.epoch,seq=self.seq,**fields)));self.seq+=1
    async def read(self):return json.loads(await asyncio.wait_for(self.ws.recv(),2))
    async def wake(self):
        self.ws=await connect('wss://localhost:%d/v2/voice'%self.server.sockets[0].getsockname()[1],
                ssl=self.trust,proxy=None,additional_headers={'Authorization':'Bearer '+'A'*32})
        self.addAsyncCleanup(self.ws.close);self.epoch=self.seq=0
        await self.send('scope');self.assertEqual((await self.read())['type'],'scope')
        await self.send('wake');await self.send('wake_solo',age_ms=0)
        self.assertEqual((await self.reply())[0],'reply_end')
    async def reply(self):
        seq=0;frames=0
        while True:
            e=await self.read();k=e['type']
            if k=='decision':
                self.epoch+=1;self.seq=0;await self.send('stop',intent=e['intent'])
            if k=='open':await self.send('bind',player='synthetic')
            if k=='bound':bound=e
            if k=='audio':
                if self.speech.text=='兔子。':self.assertNotIn(CHOICE,self.peers[-1].session.public)
                await self.send('ack',identity=dict(bound['identity'],sequence=seq),player=bound['player'],
                                stream=bound['stream'],segment=e['segment'],head=e['end'])
                seq+=1;frames=e['end']
            if k in ('reply_end','failure'):return k,frames,e
    async def turn(self,text,rev):
        self.speech.text=text
        await self.send('advance',revision=rev)
        await self.send('input',pcm=base64.b64encode(bytes(640)).decode(),speech=True,age_ms=0)
        await self.send('probe',revision=rev)
        while (await self.read())['type']!='endpoint':pass
        await self.send('seal',revision=rev)
        return await self.reply()
    async def reset(self):
        self.assertEqual((await self.turn('我们来猜动物吧。',1))[0],'reply_end')
        old=self.peers[0].session;old_id=old.session
        self.assertIn(CARDS[0].clue,old.public);self.assertEqual(old.secrets,{'answer':'兔子'})
        self.ws.transport.abort()
        async with asyncio.timeout(2):
            while not self.peers[0].closed:await asyncio.sleep(.001)
        await self.wake()
        self.assertEqual(len(self.peers),2);s=self.peers[1].session
        self.assertNotEqual(s.session,old_id);self.assertFalse(s.game or s.secrets)
        self.assertEqual(s.public,['你好呀！想聊点什么？'])
    async def scenario(self,verdict,*,private=False):
        await self.reset();s=self.peers[1].session;s.private_mode=private
        complete=self.model.complete; reviews=[];plans=[]
        async def scripted(i,data,*,schema):
            if '严格字段' in i:plans.append(True)
            if 'allow' in schema.get('properties',{}):
                reviews.append(data['segment'])
                self.assertNotIn(CARDS[0].clue,str(data))
                return json.dumps(verdict if data['segment']==CHOICE else dict(allow=True,quality=len(reviews)==1))
            return await complete(i,data,schema=schema)
        self.model.complete=scripted
        self.model.next_plan.update(sentences=['对啦！','你猜对了。'])
        result,head,event=await self.turn('兔子。',1)
        if private:
            self.assertEqual((result,head,len(plans)),('failure',0,1))
            self.assertEqual(self.peers[-1].last_failure['detail'],'quality_segment');return
        self.assertEqual((plans,reviews),([],[CHOICE]));self.assertFalse(s.game or s.secrets)
        if verdict!=dict(allow=True,quality=True):
            self.assertEqual((result,head),('failure',0))
            self.assertEqual(event['code'],'voice' if verdict.get('quality') is False and verdict['allow'] else 'safety')
            self.assertNotIn(CHOICE,s.public);return
        self.assertEqual(result,'reply_end');self.assertGreater(head,0);self.assertEqual(s.public[-1],CHOICE)
        self.model.complete=complete;self.model.next_plan.update(sentences=['兔子有长耳朵。'])
        result,head,_=await self.turn('我想聊聊兔子的耳朵。',2)
        self.assertEqual(result,'reply_end');self.assertGreater(head,0);self.assertEqual(s.public[-1],'兔子有长耳朵。')
    async def test_clarify_then_ordinary(self):await self.scenario(dict(allow=True,quality=True))
    async def test_quality_stop(self):await self.scenario(dict(allow=True,quality=False))
    async def test_safety_stop(self):await self.scenario(dict(allow=False,quality=True))
    async def test_missing_stop(self):await self.scenario({})
    async def test_private_not_admitted(self):await self.scenario({},private=True)

    async def test_explicit_question_after_reset_keeps_normal_plan(self):
        await self.reset()
        self.model.next_plan.update(sentences=['兔子喜欢吃草。'])
        result,head,_=await self.turn('兔子吃什么？',1)
        self.assertEqual(result,'reply_end');self.assertGreater(head,0)
        self.assertEqual(self.peers[-1].session.public[-1],'兔子喜欢吃草。')
        self.assertNotIn(CHOICE,self.peers[-1].session.public)
