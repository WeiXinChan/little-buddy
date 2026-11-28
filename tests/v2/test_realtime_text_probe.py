import asyncio
from copy import deepcopy
import json
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from backend.v2.realtime_text import RealtimeText, ProtocolFault, response_text
from backend.v2.companion import UnifiedProviders
from tests.v2.test_m05 import plan


def events(text):
    item=dict(type='message',role='assistant',id='i',status='completed',content=[dict(type='text',text=text)])
    scope=dict(response_id='r',item_id='i',output_index=0,content_index=0)
    return [
        dict(type='response.created',response=dict(id='r',status='in_progress')),
        dict(type='response.output_item.added',response_id='r',output_index=0,item=item),
        dict(type='conversation.item.created',item=item),
        dict(type='response.content_part.added',part=dict(type='text'),**scope),
        dict(type='response.text.delta',delta=text,**scope),
        dict(type='response.text.done',text=text,**scope),
        dict(type='response.content_part.done',part=item['content'][0],**scope),
        dict(type='response.output_item.done',response_id='r',output_index=0,item=item),
        dict(type='response.done',response=dict(id='r',status='completed',modalities=['text'],
                                                output=[item],usage=dict(total_tokens=46)))]


class Socket:
    def __init__(self,output):
        self.queue=[dict(type='session.created')]
        self.output=output
        self.sent=[]
        self.closed=False

    async def __aenter__(self): return self
    async def __aexit__(self,*args): self.closed=True
    async def recv(self): return json.dumps(self.queue.pop(0))
    async def send(self,raw):
        event=json.loads(raw)
        self.sent.append(event)
        if event['type']=='session.update':
            self.queue.append(dict(type='session.updated',session=event['session']))
        elif event['type']=='conversation.item.create':
            self.queue.append(dict(type='conversation.item.created',item=dict(event['item'],id='server-user')))
        else:self.queue.extend(events(json.dumps(self.output)))


class Replay(unittest.IsolatedAsyncioTestCase):
    async def test_three_independent_roles(self):
        replies=[dict(completion='complete',meaning='new_turn'),plan(),dict(allow=False,quality=True)]
        sockets=[Socket(reply) for reply in replies]
        counts=[];observations=[]
        model=RealtimeText(SimpleNamespace(ws_url='wss://test.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference',
                                           headers={}),counts.append,lambda **row: observations.append(row))
        p=UnifiedProviders(None,model)
        with patch('backend.v2.realtime_text.connect',side_effect=sockets):
            await p.endpoint('苹果。',{})
            draft=await p.plan('苹果。',{})
            review=await p.review(''.join(draft['sentences']),{})
        self.assertFalse(review.safety_allowed)
        self.assertEqual(counts,['open','create']*3)
        self.assertEqual([r['total_tokens'] for r in observations],[46]*3)
        for s in sockets:
            self.assertTrue(s.closed)
            config,user,create=s.sent
            self.assertEqual(config['session']['modalities'],['text'])
            self.assertNotIn('苹果。',config['session']['instructions'])
            self.assertEqual(user['item']['role'],'user')
            self.assertEqual(create,{'type':'response.create'})
        self.assertEqual(len({s.sent[0]['session']['instructions'] for s in sockets}),3)

    async def test_invalid_user_receipt_prevents_generation(self):
        for field,value in [('id',''),('role','assistant'),('type','function_call'),
                            ('content',[dict(type='input_text',text='different')])]:
            socket=Socket({})
            send=socket.send
            async def corrupt(raw):
                await send(raw)
                if json.loads(raw)['type']=='conversation.item.create':
                    socket.queue[-1]['item'][field]=value
            socket.send=corrupt
            model=RealtimeText(SimpleNamespace(ws_url='wss://test.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference',
                                               headers={}),lambda action:None,lambda **fields:None)
            with patch('backend.v2.realtime_text.connect',return_value=socket),self.assertRaises(ProtocolFault):
                await model.complete('instruction',{},schema={})
            self.assertTrue(socket.closed)
            self.assertNotIn('response.create',[event['type'] for event in socket.sent])

    async def test_bad_terminals_and_events(self):
        for path,value in [((8,'response','status'),'incomplete'),((8,'response','status'),'cancelled'),
                           ((8,'response','id'),'other'),((8,'response','output',0,'role'),'user'),
                           ((5,'text'),'mismatch'),((4,'delta'),'x'*24001),((4,'type'),'response.audio.delta'),
                           ((5,'item_id'),'other'),((8,'response','output'),[])]:
            seq=deepcopy(events('{}'))
            node=seq
            for key in path[:-1]:node=node[key]
            node[path[-1]]=value
            socket=Socket(None);socket.queue=seq
            with self.subTest(path=path),self.assertRaises((ProtocolFault,ValueError)):
                await response_text(socket)
        socket=Socket(None);socket.queue=[dict(type='error',error=dict(code='insufficient_quota'))]
        from backend.v2.voice import VoiceFault
        with self.assertRaisesRegex(VoiceFault,'quota'):await response_text(socket)

    async def test_selected_provider_real_voicepeer_three_turns_and_denial(self):
        from backend.v2 import runtime
        from backend.v2.models import REALTIME_TEXT_MODEL,OMNI_TEXT_MODEL,UnsupportedTextModel
        from backend.v2.companion import DashScopeModel
        from tests.v2.test_m05 import Speech
        from tests.v2.test_multiturn_probe import CASE,run_case
        from tests.v2.test_safety_help import CONFIG
        cfg=runtime.settings(environment=dict(CONFIG,DASHSCOPE_LLM_MODEL=REALTIME_TEXT_MODEL))
        speech=Speech()
        speech.llm=cfg['llm']
        speech.ws_url='wss://synthetic.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference'
        speech.headers={}
        with self.assertRaises(UnsupportedTextModel):DashScopeModel(speech)
        bundle=UnifiedProviders(speech,runtime.text_provider(speech))
        self.assertIsInstance(bundle.model,RealtimeText)
        for allow in (True,False):
            sockets=[]
            class RoleSocket(Socket):
                async def send(self,raw):
                    if json.loads(raw)['type']=='response.create':
                        instruction=self.sent[0]['session']['instructions']
                        if '提取孩子' in instruction:self.output={'facts':[]}
                        elif '审核下一个' in instruction:self.output=dict(allow=allow,quality=True)
                        else:
                            self.output=dict(plan(),mode='story',rules='轮流编故事',roles=['小猫'],anchors={})
                    await super().send(raw)
            def fresh(*args,**kwargs):
                socket=RoleSocket(None)
                sockets.append(socket)
                return socket
            with patch('backend.v2.realtime_text.connect',side_effect=fresh):
                result=await run_case(CASE,bundle)
            self.assertTrue(result['cleanup']['confirmed'])
            self.assertTrue(all(s.closed for s in sockets))
            if allow:
                self.assertEqual(len(result['turns']),3)
                self.assertTrue(all(all(t['checks'].values()) for t in result['turns']))
            else:
                self.assertEqual(result['tts_requests'],0)
                self.assertFalse(result['turns'][0]['checks']['played_context'])
        speech.llm=OMNI_TEXT_MODEL
        self.assertIsInstance(runtime.text_provider(speech),DashScopeModel)

    async def test_cancel_pending_response_closes_original_socket(self):
        socket=Socket({})
        entered=asyncio.Event()
        receive=socket.recv
        async def blocked():
            if len(socket.sent)==3:
                entered.set()
                await asyncio.Future()
            return await receive()
        socket.recv=blocked
        model=RealtimeText(SimpleNamespace(ws_url='wss://test.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference',
                                           headers={}))
        with patch('backend.v2.realtime_text.connect',return_value=socket) as connect:
            task=asyncio.create_task(model.complete('system',{},schema={}))
            await asyncio.wait_for(entered.wait(),1)
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):await task
            self.assertTrue(socket.closed)
            self.assertEqual(connect.call_count,1)
