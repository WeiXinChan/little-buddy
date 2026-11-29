#!/usr/bin/env python3
"""Actual current VoiceClient source + compiled dependencies + existing JVM Android/JSON ports over TLS.
Requires matching unchanged production dependencies from normal compileV2DebugKotlin (UNKNOWN_INPUT_CLASSES optional). All changed classes are compiled from current source. No device/provider/production credentials.
Run under scripts/with-build-lock. Temporary self-signed key never enters app resources.
"""
import asyncio,os,ssl,subprocess,tempfile,json,hashlib,sys
from pathlib import Path
from websockets.asyncio.server import serve
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT))
CACHE=Path.home()/'.gradle/caches/modules-2/files-2.1'
def jar(g,n,v):return str(next((CACHE/g/n/v).glob('*/*.jar')))
async def run():
 compiler=[jar('org.jetbrains.kotlin',n,v) for n,v in [('kotlin-compiler-embeddable','2.2.21'),('kotlin-stdlib','2.2.21'),('kotlin-script-runtime','2.2.21'),('kotlin-reflect','1.6.10')]]+[jar('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0'),jar('org.jetbrains','annotations','13.0')]
 main=Path(os.environ.get('UNKNOWN_INPUT_CLASSES',str(ROOT/'app/build/tmp/kotlin-classes/v2Debug'))).resolve()
 assert (main/'com/littlebuddy/v2/VoiceClient.class').is_file(),'compile current V2 first'
 runtime=[str(main),compiler[1],jar('com.squareup.okhttp3','okhttp','4.12.0'),jar('com.squareup.okio','okio-jvm','3.6.0'),jar('com.google.code.gson','gson','2.11.0'),os.environ['ANDROID_JAR']]
 # Compile the actual current VoiceClient source against the same Kotlin JSON ports.
 # Other production dependencies come from the matching normal Android compile.
 client_source=Path(os.environ.get('RECOVERY_VOICECLIENT_SOURCE',str(ROOT/'app/src/main/java/com/littlebuddy/v2/VoiceClient.kt'))).resolve()
 print('WORKTREE_HANDOFF_SOURCE_SHA256',hashlib.sha256(Path(os.environ.get('HANDOFF_SOURCE',str(ROOT/'app/src/main/java/com/littlebuddy/v2/RecoveryHandoff.kt'))).read_bytes()).hexdigest(),flush=True)
 print('WORKTREE_RECOVERY_DRIVER_SHA256',hashlib.sha256((Path(os.environ.get('RECOVERY_DRIVER_SOURCE',str(ROOT/'scripts/testing/recovery/RealRecoveryClient.kt')))).read_bytes()).hexdigest(),flush=True)
 baseline=os.environ.get('RECOVERY_TRANSPORT_BASELINE')=='1'
 baseline_bytes=subprocess.check_output(['git','show','01299adfff707098e2a848c37147c7095a71b064:app/src/main/java/com/littlebuddy/v2/VoiceClient.kt'],cwd=ROOT) if baseline else None
 print('WORKTREE_VOICECLIENT_SOURCE_SHA256',hashlib.sha256(baseline_bytes if baseline else client_source.read_bytes()).hexdigest(),flush=True)
 with tempfile.TemporaryDirectory(dir=ROOT,prefix='expiry-tls-') as folder:
  out=Path(folder);ports=ROOT/'scripts/testing/media'
  if baseline:
   client_source=out/'VoiceClient.kt';client_source.write_bytes(baseline_bytes)
  owner_port=out/'OwnerPorts.kt';owner_port.write_text((ports/'OwnerPorts.kt').read_text().replace('executor.execute(r);return true','if(executor.isShutdown)return false;return try{executor.execute{try{r.run()}catch(t:Throwable){t.printStackTrace();throw t}};true}catch(_:RejectedExecutionException){false}'))
  text=owner_port.read_text().replace('object SystemClock {@JvmStatic fun elapsedRealtime()=System.nanoTime()/1_000_000}', 'object SystemClock {@JvmField var now=100000L;@JvmStatic fun elapsedRealtime()=now;@JvmStatic fun advance(ms:Long){now+=ms}}')
  owner_port.write_text(text)
  media=out/'MediaPorts.kt';media.write_text((ports/'MediaPorts.kt').read_text().replace('val instances=','@JvmField var releaseFails=false;val instances=').replace('fun release(){state=0}','fun release(){if(releaseFails)error("fixture release");state=0}').replace('fun addOnRoutingChangedListener(l:AudioRouting.OnRoutingChangedListener,h:android.os.Handler){}','var savedRoute:AudioRouting.OnRoutingChangedListener?=null;fun addOnRoutingChangedListener(l:AudioRouting.OnRoutingChangedListener,h:android.os.Handler){savedRoute=l}').replace('override val routedDevice=AudioDeviceInfo()','override var routedDevice=AudioDeviceInfo()').replace('val instances=','@JvmField var advanceOnBuild=false;val instances=').replace('fun build()=AudioTrack()','fun build():AudioTrack{if(advanceOnBuild){advanceOnBuild=false;android.os.SystemClock.advance(15001)};return AudioTrack()}'))
  sources=[owner_port]+[media]+[ports/(n+'.kt') for n in ['Base64Port','JsonPort']]+[ROOT/'scripts/testing/unknown-input/RealUnknownClient.kt']
  sources += [client_source if n=='VoiceClient' else ROOT/'app/src/main/java/com/littlebuddy/v2'/(n+'.kt') for n in ['VoiceClient','InputGate','SessionTermination','TransportRetirement','OriginalContinuation','AndroidTrack','ClientPhases','Playback','OutputSlot']]
  sources += [ROOT/'app/src/main/java/com/littlebuddy/v2/parent/PinDiagnostic.kt']
  capture=ROOT/'scripts/testing/capture'
  sources=[p for p in sources if p.name!='RealUnknownClient.kt']
  driver=Path(os.environ.get('RECOVERY_DRIVER_SOURCE',str(ROOT/'scripts/testing/recovery/RealRecoveryClient.kt')))
  if baseline:
   text=driver.read_text();driver=out/'RealRecoveryClient.kt';driver.write_text(text.replace('transportRetired={retired=true},','').replace(';if(mode!="transport_before")first.bindDiagnosticCapture(1)',''))
  sources += [driver,ROOT/'scripts/testing/recovery/TransportRetirementChecks.kt']
  sources += [capture/(n+'.kt') for n in ['Assets','Aec','Android','AbsoluteWake']]
  # Stub KWS only. Capture and RenderedEcho must link the same production VAD ABI.
  wake=out/'WakePort.kt'
  kws, marker, _=(capture/'Wake.kt').read_text().partition('class SpeechDetector(')
  assert marker
  wake.write_text(kws)
  sources += [wake, ROOT/'app/src/main/java/com/littlebuddy/SpeechDetector.kt']
  audio=out/'AudioRecordPort.kt'
  audio_text=(capture/'Audio.kt').read_text().replace('object AudioFormat {const val CHANNEL_IN_MONO=1;const val ENCODING_PCM_16BIT=2}','')
  # Supply the original half-second expression, followed by real zero PCM.
  sample='(++sampleCounter).toShort()'
  assert audio_text.count(sample)==1
  audio.write_text(audio_text.replace(sample,'(if (!silent && produced < 8000) (if (produced % 2 == 0L) 900 else -900) else 0).toShort()'))
  sources += [audio]
  media.write_text(media.read_text().replace('const val CHANNEL_OUT_MONO=1;','const val CHANNEL_IN_MONO=1;const val CHANNEL_OUT_MONO=1;'))
  owner_port.write_text(owner_port.read_text().replace('object SystemClock {@JvmField var now=100000L;@JvmStatic fun elapsedRealtime()=now;@JvmStatic fun advance(ms:Long){now+=ms}}', 'object SystemClock {@JvmField var realtime=true;@JvmField var manualNow=100000L;@JvmStatic fun elapsedRealtime()=if(realtime)System.nanoTime()/1_000_000 else manualNow;@JvmStatic fun uptimeMillis()=elapsedRealtime();@JvmStatic fun advance(ms:Long){manualNow+=ms}}'))
  sources += [ROOT/'app/src/main/java/com/littlebuddy/v2'/(n+'.kt') for n in ['Capture','RenderedEcho','CaptureSessionPort','RecoveryHandoff','RecoveryEpisode','CaptureUploads','RecorderLease','WakeSamples','NativeReadLedger','CaptureBootstrap','CaptureClockEnvelope','CaptureClockFailure','CaptureMonotonic','WakeOrigin','NativeEvidence','NativeCaptureBuffer']]
  if os.environ.get('HANDOFF_SOURCE'):sources=[Path(os.environ['HANDOFF_SOURCE']) if p.name=='RecoveryHandoff.kt' else p for p in sources]
  subprocess.run(['java','-Xmx512m','-cp',os.pathsep.join(compiler),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-Xfriend-paths='+str(main),'-classpath',os.pathsep.join(runtime),'-d',str(out/'classes'),*map(str,sources)],check=True)
  subprocess.run(['openssl','req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256','-nodes','-days','1','-subj','/CN=localhost','-addext','subjectAltName=DNS:localhost,IP:127.0.0.1','-keyout',str(out/'key'),'-out',str(out/'cert')],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
  subprocess.run(['keytool','-importcert','-noprompt','-alias','fixture','-file',str(out/'cert'),'-keystore',str(out/'trust.p12'),'-storetype','PKCS12','-storepass','fixture-only'],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
  tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.load_cert_chain(out/'cert',out/'key')
  modes='success,slow,stale_scope,quota,auth,timeout,timeout_slow,timeout_idle,timeout_stale,safety,unknown,unscoped,production_quality,production_quality_stream,live_rewake,transport_before,transport_restart,transport_eof,transport_policy,transport_handshake,transport_input,transport_playing,transport_expired'.split(',')
  selected=os.environ.get('RECOVERY_CASES',','.join(m for m in modes if m!='transport_before')).split(',')
  assert selected and set(selected)<=set(modes)
  assert (selected==['transport_before']) if baseline else ('transport_before' not in selected)
  for mode in selected:
   connections=[];wire=[]
   async def peer(ws):
    index=len(connections);connections.append(index);epoch=0;revision=0;count=0;player=None;finished=set();session=('a' if index==0 else 'b')*32
    async def send(kind,**kw):
     event=dict(v=2,type=kind,epoch=epoch,session=session,turn=0,revision=revision);event.update(kw)
     if kind=='failure' and mode=='unscoped':event={k:event[k] for k in ('v','type','epoch','code')}
     await ws.send(json.dumps(event))
    try:
     async for raw in ws:
      event=json.loads(raw);kind=event['type'];wire.append((index,kind))
      if kind=='scope':
       if index==1 and mode in ('slow','timeout_slow'):await asyncio.sleep(2.6)
       if index==0 and mode=='transport_handshake':
        await ws.close(code=1001);continue
       await send('scope',protocol_contract='v2-voice2-safety1-images2-volume1-management1-end1',management_v=1,state='active')
       if index==0 and mode in ('transport_before','transport_restart','transport_eof','transport_policy'):
        await asyncio.sleep(.08)
        if mode in ('transport_eof','transport_before'):ws.transport.abort()
        else:await ws.close(code=1008 if mode=='transport_policy' else 1001)
       if index==0 and mode=='timeout_idle':
        await asyncio.sleep(.05);await send('failure',code='timeout')
      elif kind=='wake' and index==0:pass
      elif kind=='wake_solo' and index==1 and mode=='live_rewake':await send('open')
      elif kind=='advance':
       revision=event['revision']
      elif kind=='input':count+=1
      elif kind=='probe':
       if index==0 and mode=='transport_expired':pass
       elif index==0 and mode=='transport_input':ws.transport.abort()
       elif index==0 and mode=='transport_playing':await send('open')
       elif index==0:await send('failure',code=('timeout' if mode.startswith('timeout') else mode if mode in ('quota','auth','safety') else 'synthetic_unknown' if mode=='unknown' else 'voice'),**({'revision':9} if mode in ('stale_scope','timeout_stale') else {}))
       else:await send('endpoint',completion='complete')
      elif kind=='seal':await send('decision',meaning='new_turn',intent='fixture')
      elif kind=='stop':
       epoch=event['epoch']
       if mode!='live_rewake' or event.get('intent'):await send('open')
      elif kind=='bind':
       player=event['player'];await send('bound',player=player,stream=1,identity=dict(session=session,turn=0))
       import base64
       await send('audio',player=player,stream=1,segment='fixed',start=0,end=480,pcm=base64.b64encode(bytes(960)).decode())
      elif kind=='ack' and event['head']==480 and player not in finished:
       finished.add(player)
       if index==0 and mode=='transport_playing':ws.transport.abort()
       else:await send('reply_end',head=480,public_facts=0)
    except Exception as e:
     from websockets.exceptions import ConnectionClosed
     if not isinstance(e,ConnectionClosed):raise
   if mode.startswith('production_quality'):
    from backend.v2.voice import VoicePeer
    from backend.v2.companion import UnifiedProviders,CompanionPolicy
    from tests.v2.test_post_solo_probe import SpeechFixture,EndpointModel
    async def peer(ws):
     index=len(connections);connections.append(index)
     class ObservedWire:
      async def recv(self):
       raw=await ws.recv();wire.append((index,json.loads(raw)['type']));return raw
      async def send(self,raw):
       event=json.loads(raw)
       if event['type']=='failure':
        assert index==0 and event['code']=='voice'
        assert {'session','turn','revision'}<=set(event),'missing recovery scope'
       await ws.send(raw)
      async def close(self,*args):await ws.close(*args)
     model=EndpointModel();complete=model.complete
     async def quality(instruction,data,*,schema=None):
      if index==0 and '审核下一个' in instruction:return json.dumps({'allow':True,'quality':False})
      return await complete(instruction,data,schema=schema)
     model.complete=quality
     actual=VoicePeer(ObservedWire(),UnifiedProviders(SpeechFixture(),model),CompanionPolicy(),stream_asr=mode.endswith('_stream'))
     try:await actual.run()
     except Exception as error:
      from websockets.exceptions import ConnectionClosed
      if not isinstance(error,ConnectionClosed):raise
     assert actual.closed and not actual.quarantined
   async with serve(peer,'127.0.0.1',0,ssl=tls) as server:
    port=server.sockets[0].getsockname()[1]
    process=await asyncio.create_subprocess_exec('java','-Xmx256m','-Djavax.net.ssl.trustStore='+str(out/'trust.p12'),'-Djavax.net.ssl.trustStorePassword=fixture-only','-cp',os.pathsep.join([str(out/'classes'),*runtime]),'com.littlebuddy.v2.RealRecoveryClientKt',f'wss://localhost:{port}/v2/voice',mode)
    try:
     code=await asyncio.wait_for(process.wait(),35 if mode=='live_rewake' else 23 if mode=='transport_expired' else 12)
     if code:
      from collections import Counter
      print('RECOVERY_WIRE_COUNTS',Counter(wire),flush=True)
     assert code==0,mode
    finally:
     if process.returncode is None:process.kill();await process.wait()
   assert len(connections)==(2 if mode in ('success','slow','timeout','timeout_slow','production_quality','production_quality_stream','live_rewake','transport_restart','transport_eof','transport_input','transport_playing') else 1),connections
   assert not any(i==0 and k=='ack' for i,k in wire) or mode=='transport_playing','failed generation ACK'
   if mode=='transport_playing':assert 1<=sum(i==0 and k=='ack' for i,k in wire)<=2,'real packet head/progress ACK only'
   if mode.startswith('transport_'):assert not any(i==1 and k=='input' for i,k in wire) or mode not in ('transport_policy','transport_handshake')
   print('RECOVERY_PEER',mode,'connections',len(connections),'PASS',flush=True)
asyncio.run(run())
