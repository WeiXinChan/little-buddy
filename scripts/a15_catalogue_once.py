"""One scoped A15 synthetic transcript, real Flash/TTS on explicit admission only."""
import argparse
import asyncio
from contextlib import asynccontextmanager
import json
from pathlib import Path
import secrets
import ssl
import subprocess
import tempfile
import time

import v2_stage_probe as probe
from backend.dashscope import http_client
from backend.v2.companion import object_json
from backend.v2.protocol import CONTRACT
from backend.v2.runtime import providers, settings
from backend.v2 import timing

BASE='ff0759c0a1dc1d6fc2b08b2920dae892e838a3e1'
TEXT='我想看看兔子的图片'
RABBIT='4d8e7ef06fe2fd654dd3e4c517b94087db0ba8437d6ec8349c24253d107ddbda'
OUT=Path('/home/ubuntu/tech/v2-delivery/a15-catalogue-ff0759c0-once')
CAP=dict(endpoint=1,plan=1,facts=1,review=5,tts=4)


class Admission(probe.Allowance):
    def __init__(self,out):
        super().__init__()
        self.out=out
        self.used={k:0 for k in CAP}
    def admit(self,stage):
        if self.stopped or stage not in CAP or self.used[stage]>=CAP[stage]:
            self.fail()
            raise probe.GateError('cap')
        self.used[stage]+=1
        probe.save(self.out/'admission.json',dict(cap=CAP,used=self.used,asr_network=0,image_network=0))


async def run(live,negative,out):
    if 'little-buddy-build-' not in Path('/proc/self/cgroup').read_text():raise ValueError('lock')
    if subprocess.run(['git','diff','--quiet',BASE,'--','backend','assets/v2-default'],cwd=probe.ROOT).returncode:
        raise ValueError('backend or catalogue differs')
    async with http_client() as http:
        if live:
            env='/etc/little-buddy-v2/service.env'
            cfg=settings(service_env=env)
            if (cfg['llm'],cfg['tts'])!=('qwen3.8-omni-flash','cosyvoice-v3-flash'):raise ValueError('model')
            provider=providers(http,service_env=env,credential_directory='/etc/little-buddy-v2')
            out.mkdir(mode=0o700,exist_ok=False)
        else:
            from tests.v2.test_post_solo_probe import EndpointModel
            from tests.v2.test_images import Speech
            model=EndpointModel()
            model.next_plan.update(sentences=['我们一起看看兔子。'],tools=[dict(kind='generate_image' if negative else 'show_image',asset_id='rabbit')])
            provider=probe.UnifiedProviders(Speech(),model)
        meter=Admission(out)
        trace=timing.Trace()
        original=provider.model
        stages=[]
        def mark(stage,**fields):
            stages.append(dict(stage=stage,ms=round((time.monotonic()-trace.started)*1000,3),**fields))
        class Model:
            async def complete(self,instruction,data,*,schema):
                props=schema['properties']
                stage=next((s for k,s in [('completion','endpoint'),('mode','plan'),('facts','facts'),('allow','review')] if k in props),'other')
                meter.admit(stage)
                mark(stage+'_enter',catalogue_count=len(data.get('context',{}).get('image_catalog',[])),
                     pending_rabbit=data.get('pending_visual',{}).get('asset_id')=='rabbit')
                try:
                    raw=await original.complete(instruction,data,schema=schema)
                    parsed=object_json(raw)
                    if stage=='plan':
                        tools=parsed.get('tools',[])
                        if any(t.get('kind')=='generate_image' for t in tools):
                            mark('blocked_raw_generation');raise probe.GateError('image')
                        mark('raw_plan',rabbit=any(t.get('kind')=='show_image' and t.get('asset_id')=='rabbit' for t in tools))
                    elif stage=='review':
                        mark('verdict',allow=parsed.get('allow') is True,quality=parsed.get('quality') is True)
                    return raw
                except BaseException:
                    meter.fail();raise
        provider.model=Model()
        original_speech=provider.speech
        class SpeechPort:
            @asynccontextmanager
            async def recognize(self,rate):
                class Reader:
                    async def write(self,data):pass
                    async def finish(self):return TEXT
                yield Reader()
            @asynccontextmanager
            async def synthesize(self,text,rate):
                meter.admit('tts')
                async with original_speech.synthesize(text,rate) as chunks:yield chunks
        provider.speech=SpeechPort()
        def deny(*args,**kwargs):
            mark('blocked_dynamic_dispatch');meter.fail();raise probe.GateError('image')
        provider.prepare_dynamic_visual=provider.prepare_generated_image=deny
        # A real negotiated catalogue is retained; even an accidental dynamic
        # dispatch cannot reach an HTTP adapter.
        provider.dynamic_images=None
        prepare=provider.prepare_visual
        async def catalogue(request):
            if request.get('kind')!='show_image':deny()
            image=await prepare(request)
            mark('prepared',rabbit_verified=bool(image and image.asset_id=='rabbit' and image.sha256==RABBIT))
            return image
        provider.prepare_visual=catalogue
        bound=None
        ack=None
        ack_ms=None
        displayed=False
        def observe(event):
            nonlocal bound,ack,ack_ms,displayed
            if event is None:return displayed
            kind=event['type']
            if kind=='bound':bound=event
            if kind=='synthetic_ack':
                ack=event
                ack_ms=round((time.monotonic()-trace.started)*1000,3)
            elif kind in ('image_ready','image_display'):
                verified=event.get('asset_id')=='rabbit' and event.get('sha256')==RABBIT and event.get('source')=='default'
                if kind=='image_display':
                    displayed=bool(verified and bound and ack and event.get('action')=='display' and
                        all(event[k]==ack[k] for k in ('stream','player','segment','end','epoch')) and
                        all(event[k]==bound[k] for k in ('epoch','turn','revision','session')))
                mark(kind,verified=verified,matched_ack=displayed,last_ack_ms=ack_ms)
            elif kind=='failure':mark('wire_failure',code=event.get('code') if event.get('code') in ('safety','voice','timeout','quota','network') else 'other')
        result={}
        probe.save(out/'admission.json',dict(cap=CAP,used=meter.used,asr_network=0,image_network=0))
        try:
            with tempfile.TemporaryDirectory() as tmp:
                cert,key=(Path(tmp)/x for x in ('cert','key'))
                subprocess.run(['openssl','req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256','-nodes','-days','1','-subj','/CN=localhost','-addext','subjectAltName=DNS:localhost','-keyout',str(key),'-out',str(cert)],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
                tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.load_cert_chain(cert,key)
                async with asyncio.timeout(45):
                    result=await probe.exercise(provider,meter,bytes(640),tls,ssl.create_default_context(cafile=str(cert)),
                        secrets.token_hex(24),trace,bind_fields=dict(features=['images_v2'],image_contract=CONTRACT),observe_wire=observe)
        finally:
            record=dict(backend=BASE,real=live,cap=CAP,used=meter.used,stages=stages,trace=trace.report(),
                result=result,displayed=displayed,asr_network=0,image_network=0,billed_cost=None)
            if live:record.update(model_metrics=original.metrics(),release_failed=original_speech.release_failed,
                                  pending_release=sum(not t.done() for t in original_speech.release_tasks))
            probe.save(out/'result.json',record)
            print(json.dumps(dict(displayed=displayed,used=meter.used,terminal=result.get('terminal'),cleanup=result.get('cleanup'),image_events=[r for r in stages if r['stage'] in ('blocked_raw_generation','prepared','image_ready','image_display')])))
        good=result.get('cleanup',{}).get('confirmed') and not record.get('release_failed') and not record.get('pending_release')
        if negative:return good and not displayed and not meter.used['tts'] and any(r['stage']=='blocked_raw_generation' for r in stages)
        return good and displayed and result.get('terminal')=='reply_complete' and result['audio_chunks']==result['synthetic_acks']>0

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    group=parser.add_mutually_exclusive_group()
    group.add_argument('--execute',action='store_true')
    group.add_argument('--negative',action='store_true')
    args=parser.parse_args()
    try:
        with tempfile.TemporaryDirectory() as tmp:
            raise SystemExit(0 if asyncio.run(run(args.execute,args.negative,OUT if args.execute else Path(tmp))) else 1)
    except Exception:raise SystemExit('admission or runtime failed; no automatic retry')
