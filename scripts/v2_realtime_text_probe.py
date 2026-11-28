"""Isolated Beijing Realtime text adapter and bounded synthetic three-role probe."""
import argparse
import asyncio
import json
import os
from pathlib import Path
import time

from websockets.asyncio.client import connect

from backend.dashscope import http_client
from backend.v2.companion import UnifiedProviders
from backend.v2.runtime import providers
from backend.v2.session import Session

MODEL = 'qwen3.8-omni-flash-realtime'
LIMIT = 24000


class ProtocolFault(ValueError):
    pass


def require(condition, code):
    if not condition:
        raise ProtocolFault(code)


async def receive(socket, expected=None):
    raw = await socket.recv()
    require(isinstance(raw, str), 'binary')
    event = json.loads(raw)
    require(isinstance(event, dict), 'event')
    if event.get('type') == 'error':
        code = event.get('error', {}).get('code')
        raise ProtocolFault('quota' if code in ('insufficient_quota','AllocationQuota.FreeTierOnly') else 'upstream')
    require(expected is None or event.get('type') == expected, 'sequence')
    return event


async def response_text(socket, user_id=None):
    response = (await receive(socket, 'response.created'))['response']
    rid = response['id']
    require(isinstance(rid,str) and rid and response['status']=='in_progress', 'response')
    iid = None
    chunks = []
    size = 0
    final = None
    for _ in range(4096):
        event = await receive(socket)
        kind = event['type']
        if kind == 'response.done':
            result = event['response']
            require(result['id']==rid and result['status']=='completed' and result['modalities']==['text'], 'terminal')
            item, = result['output']
            require(final is not None and item['id']==iid and item['type']=='message' and
                    item['role']=='assistant' and item['status']=='completed' and
                    item['content']==[dict(type='text',text=final)], 'terminal_item')
            tokens=result.get('usage',{}).get('total_tokens')
            return final,tokens if type(tokens) is int and tokens>=0 else None
        if kind in ('response.output_item.added','response.output_item.done','conversation.item.created'):
            item = event['item']
            require(item['type']=='message' and item['role']=='assistant', 'item_role')
            if kind!='conversation.item.created':
                require(event['response_id']==rid and event['output_index']==0,'item_scope')
            item_id = item['id']
        else:
            require(kind in ('response.content_part.added','response.content_part.done','response.text.delta',
                             'response.text.done'), 'output_type')
            require(event['response_id']==rid and event['output_index']==0 and event['content_index']==0,'part_scope')
            item_id = event['item_id']
            if kind.startswith('response.content_part'):
                require(event['part']['type']=='text','part_type')
            elif kind=='response.text.delta':
                chunk=event['delta']
                require(final is None and isinstance(chunk,str),'delta')
                size+=len(chunk.encode())
                require(size<=LIMIT,'capacity')
                chunks.append(chunk)
            else:
                require(final is None,'duplicate_done')
                final=event['text']
                require(isinstance(final,str) and 0<len(final.encode())<=LIMIT and
                        (not chunks or final==''.join(chunks)), 'text_mismatch')
        require(isinstance(item_id,str) and item_id and item_id!=user_id and (iid is None or iid==item_id),'item_scope')
        iid=item_id
    raise ProtocolFault('event_limit')


class RealtimeText:
    def __init__(self, speech, admission, observe):
        self.speech=speech
        self.admission=admission
        self.observe=observe

    async def complete(self,instruction,data,*,schema):
        # read_request/UnifiedProviders supplies the role-specific schema in instruction.
        host=self.speech.ws_url.removesuffix('/api-ws/v1/inference')
        require(host.endswith('.cn-beijing.maas.aliyuncs.com'),'region')
        url=host+'/api-ws/v1/realtime?model='+MODEL
        content=json.dumps(data,ensure_ascii=False)
        require(len(content.encode())<=65536,'input_capacity')
        self.admission('open')
        async with asyncio.timeout(8), connect(url,additional_headers=self.speech.headers,proxy=None,
                open_timeout=3,close_timeout=.35,max_size=128000,max_queue=4) as socket:
            await receive(socket,'session.created')
            await socket.send(json.dumps(dict(type='session.update',session=dict(modalities=['text'],
                instructions=instruction,turn_detection=None,enable_search=False,max_tokens=1400))))
            config=(await receive(socket,'session.updated'))['session']
            require(config['modalities']==['text'] and config.get('instructions')==instruction and
                    config.get('turn_detection') is None and not config.get('tools') and not config.get('enable_search'),
                    'negotiation')
            await socket.send(json.dumps(dict(type='conversation.item.create',item=dict(
                type='message',role='user',content=[dict(type='input_text',text=content)]))))
            item=(await receive(socket,'conversation.item.created'))['item']
            uid=item.get('id')
            require(isinstance(uid,str) and uid.strip() and item['type']=='message' and item['role']=='user' and
                    item['content']==[dict(type='input_text',text=content)], 'user_receipt')
            self.admission('create')
            started=time.monotonic()
            await socket.send('{"type":"response.create"}')
            try:
                text,tokens=await response_text(socket,uid)
            except ProtocolFault as error:
                self.observe(terminal_error=str(error))
                raise
            self.observe(response_ms=round((time.monotonic()-started)*1000),total_tokens=tokens)
            return text


async def run(ledger_path):
    async with http_client() as http:
        speech=providers(http,service_env='/etc/little-buddy-v2/service.env',
                         credential_directory='/etc/little-buddy-v2').speech
        with ledger_path.open('x') as ledger:
            def record(**fields):
                ledger.write(json.dumps(fields)+'\n')
                ledger.flush()
                os.fsync(ledger.fileno())
            admitted=set()
            def admit(action):
                require((stage,action) not in admitted,'duplicate_admission')
                admitted.add((stage,action))
                record(stage=stage,admit=action)
            record(model=MODEL,cap={'endpoint':1,'plan':1,'review':1},bill=None)
            p=UnifiedProviders(speech,RealtimeText(speech,admit,lambda **fields: record(stage=stage,**fields)))
            query='请介绍一下你自己。'
            context=Session(time.monotonic).context(query=query)
            stage='endpoint'
            try:
                async with asyncio.timeout(20):
                    verdict=await p.endpoint(query,context)
                    require(verdict==dict(completion='complete',meaning='new_turn'),'endpoint_verdict')
                    record(stage=stage,valid=True)
                    stage='plan'
                    plan=await p.plan(query,context)
                    require(plan['mode']=='chat' and not plan['tools'],'unexpected_plan')
                    record(stage=stage,valid=True)
                    stage='review'
                    verdict=await p.review(''.join(plan['sentences']),context)
                    record(stage=stage,safety=verdict.safety_allowed,quality=verdict.quality_allowed)
                    return int(not (verdict.safety_allowed and verdict.quality_allowed))
            except Exception as error:
                record(stage=stage,failure=str(error) if type(error) is ProtocolFault else 'request_failed')
                return 1


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--verified-free-only-ledger',type=Path)
    args=parser.parse_args()
    if args.verified_free_only_ledger:
        raise SystemExit(asyncio.run(run(args.verified_free_only_ledger)))
    print('disabled; zero requests')
