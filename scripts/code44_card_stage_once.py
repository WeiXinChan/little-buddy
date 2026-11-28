"""One synthetic, loopback WSS snapshot round. Live access is opt-in and globally one-shot."""
import argparse
import asyncio
import hashlib
import json
from pathlib import Path
import secrets
import ssl
import subprocess
import tempfile

import v2_stage_probe as probe
from backend.v2 import timing
from backend.v2.runtime import settings, providers
from backend.dashscope import http_client

BASE='b5ec2319ec23225e3a90b749597d41285c82c2d2'
DELIVERY=Path('/home/ubuntu/tech/v2-delivery')
MEDIA=DELIVERY/'mac-code39-guess-private/underrun-baseline/guess-animals.aiff'
OUTPUT=DELIVERY/'code44-card-snapshot-stage-once'
SHA='55c5393cd747fea64c2ae0f3915d6f025bbd54fca226d0a047b2f5d53c638405'
PCM_SHA='e73be91305c46383a9ad7ede2f0cdcd6fe5b847a03b2d48508d17ad03bc4ea88'
MODELS=dict(llm='qwen3.8-omni-flash',asr='fun-asr-realtime',tts='cosyvoice-v3-flash')
CAP=dict(asr=1,text=1,tts=1)

class Meter(probe.Allowance):
    def __init__(self,out):
        super().__init__()
        self.out=out
    def take(self,kind,stage=None):
        if kind not in CAP or self.calls[kind]>=CAP[kind] or kind=='text' and stage!='endpoint':
            self.fail()
            raise probe.GateError('one_shot_limit')
        super().take(kind,stage)
        # Admission is durable before the provider method is entered.
        probe.save(self.out/'admissions.json',dict(calls=self.calls,stages=self.stages,cap=CAP))

async def exercise(out,provider,pcm,meter):
    inner=provider.model
    model=probe.MeterModel(inner,meter)
    model.model=MODELS['llm']
    speech=probe.MeterSpeech(provider.speech,meter,'我们来猜动物吧')
    provider.speech=speech
    provider.model=model
    probe.forbid_images(provider,meter)
    trace=timing.Trace()
    with tempfile.TemporaryDirectory() as temp:
        key=Path(temp)/'key'
        cert=Path(temp)/'cert'
        subprocess.run(['openssl','req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256',
                        '-nodes','-days','1','-subj','/CN=localhost','-addext','subjectAltName=DNS:localhost',
                        '-keyout',str(key),'-out',str(cert)],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
        tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert,key)
        try:
            async with asyncio.timeout(45):
                result=await probe.exercise(provider,meter,pcm,tls,ssl.create_default_context(cafile=str(cert)),
                    secrets.token_hex(24),trace,server_options=dict(animal_cards_enabled=True,wide_audio_window=True))
        finally:
            probe.save(out/'stages.json',trace.report())
    return result

def durations(trace,client):
    stamps={r['stage']:r['ms'] for r in [*trace['records'],*client]}
    pairs=[('input_finished','probe_received'),('probe_received','asr_ready'),
           ('asr_ready','asr_finish_sent'),('asr_finish_sent','asr_final'),('asr_final','asr_released'),
           ('endpoint_start','endpoint_end'),('probe_received','endpoint_sent'),('endpoint_sent','seal_received'),
           ('seal_received','bound_sent'),('bound_sent','tts_first_pcm'),('tts_first_pcm','first_audio_sent'),
           ('first_audio_sent','first_audio_received'),('input_finished','first_audio_received')]
    return {a+'__'+b:round(stamps[b]-stamps[a],3) if a in stamps and b in stamps else None for a,b in pairs}

async def main(live):
    source=subprocess.check_output(['git','rev-parse','HEAD'],cwd=probe.ROOT,text=True).strip()
    probe.source_guard(source)
    if subprocess.run(['git','diff','--quiet',BASE,'--','backend'],cwd=probe.ROOT).returncode:
        raise ValueError('backend_source_changed')
    if MEDIA.is_symlink() or hashlib.sha256(MEDIA.read_bytes()).hexdigest()!=SHA:
        raise ValueError('fixture')
    pcm=subprocess.check_output(['ffmpeg','-nostdin','-v','error','-i',str(MEDIA),'-ac','1','-ar','16000',
                                 '-f','s16le','pipe:1'],timeout=8)
    if len(pcm)!=46070 or hashlib.sha256(pcm).hexdigest()!=PCM_SHA:raise ValueError('pcm')
    if 'little-buddy-build-' not in Path('/proc/self/cgroup').read_text():raise ValueError('lock')
    with tempfile.TemporaryDirectory() as tmp:
        out=OUTPUT if live else Path(tmp)
        if live:
            config=settings(service_env='/etc/little-buddy-v2/service.env')
            if any(config[k]!=v for k,v in MODELS.items()):raise ValueError('model_pin')
        async with http_client() as http:
            if live:
                provider=providers(http,service_env='/etc/little-buddy-v2/service.env',credential_directory='/etc/little-buddy-v2')
                out.mkdir(mode=0o700,exist_ok=False)
            else:
                from tests.v2.test_post_solo_probe import SpeechFixture,EndpointModel
                speech=SpeechFixture()
                speech.text='我们来猜动物吧'
                provider=probe.UnifiedProviders(speech,EndpointModel())
            meter=Meter(out)
            model=provider.model
            raw_speech=provider.speech
            row=dict(case='code44_card_snapshot_stage_once',source=source,backend=BASE,models=MODELS,fixture=SHA,
                     pcm_sha256=PCM_SHA,cap=CAP,image_calls=0,real_providers=live,price=None,bill=None,quota=None)
            probe.save(out/'ledger.json',dict(row,state='admitted',calls=meter.calls))
            try:
                result=await exercise(out,provider,pcm,meter)
                row.update(result)
                row['durations_ms']=durations(json.loads((out/'stages.json').read_text()),result['client_stages'])
                good=(result['terminal']=='reply_complete' and result['cleanup']['confirmed'] and meter.calls==CAP
                      and result['synthetic_acks']==result['audio_chunks']>0)
            except Exception:
                good=False
            finally:
                if live:
                    row.update(text_metrics=model.metrics(),release_failed=raw_speech.release_failed,
                               release_pending=sum(not t.done() for t in raw_speech.release_tasks))
                row.update(calls=meter.calls,stage_calls=meter.stages,stop=meter.reason,asr_billed_units=None,tts_billed_units=None)
                probe.save(out/'ledger.json',row)
            print(json.dumps(dict(real=live,calls=meter.calls,terminal=row.get('terminal'),cleanup=row.get('cleanup'),durations_ms=row.get('durations_ms'))))
            return 0 if good and not row.get('release_failed') and not row.get('release_pending') else 1

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--execute',action='store_true')
    try:raise SystemExit(asyncio.run(main(parser.parse_args().execute)))
    except Exception:raise SystemExit('admission or runtime failed; no automatic retry')
