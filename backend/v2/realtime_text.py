"""One Beijing WSS conversation per structured text request, including independent review."""
import asyncio
import json
import time
from websockets.asyncio.client import connect

from backend.v2.models import REALTIME_TEXT_MODEL as MODEL
from backend.v2.voice import VoiceFault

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
        if code in ('insufficient_quota','AllocationQuota.FreeTierOnly'):
            raise VoiceFault('quota')
        raise ProtocolFault('upstream')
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
            usage=result.get('usage')
            return final,{key:value for key,value in usage.items()
                          if key in ('input_tokens','output_tokens','total_tokens') and type(value) is int and value>=0
                          } if isinstance(usage,dict) else {}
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
    model = MODEL

    def __init__(self, speech, admission=None, observe=None):
        self.speech=speech
        self.admission=admission
        self.observe=observe
        self.usage=dict(requests=0,failures=0,prompt_tokens=0,completion_tokens=0)
        self.missing=dict(prompt_tokens=0,completion_tokens=0)
        self.cancelled=0

    def metrics(self):
        return dict(model=self.model,usage=self.usage.copy(),usage_missing=self.missing.copy(),
                    cancelled=self.cancelled,cost=dict(monetary=None))

    async def complete(self,instruction,data,*,schema):
        try:
            return await self._request(instruction,data)
        except asyncio.CancelledError:
            self.cancelled+=1
            raise
        except Exception:
            self.usage['failures']+=1
            raise

    async def _request(self,instruction,data):
        # read_request/UnifiedProviders supplies the role-specific schema in instruction.
        host=self.speech.ws_url.removesuffix('/api-ws/v1/inference')
        require(host.endswith('.cn-beijing.maas.aliyuncs.com'),'region')
        url=host+'/api-ws/v1/realtime?model='+MODEL
        content=json.dumps(data,ensure_ascii=False)
        require(len(content.encode())<=65536,'input_capacity')
        if self.admission:self.admission('open')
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
            if self.admission:self.admission('create')
            self.usage['requests']+=1
            started=time.monotonic()
            await socket.send('{"type":"response.create"}')
            try:
                text,usage=await response_text(socket,uid)
            except ProtocolFault as error:
                if self.observe:self.observe(terminal_error=str(error))
                raise
            for source,target in (('input_tokens','prompt_tokens'),('output_tokens','completion_tokens')):
                if source in usage:self.usage[target]+=usage[source]
                else:self.missing[target]+=1
            if self.observe:self.observe(response_ms=round((time.monotonic()-started)*1000),total_tokens=usage.get('total_tokens'))
            return text
