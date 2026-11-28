#!/usr/bin/env python3
"""Production VoiceClient/Playback over controlled TLS; zero provider/device calls. Use build lock."""
import asyncio,os,ssl,subprocess,tempfile,json,hashlib,sys,base64
from pathlib import Path
from websockets.asyncio.server import serve
ROOT=Path(__file__).resolve().parents[1];CACHE=Path.home()/'.gradle/caches/modules-2/files-2.1'
def jar(g,n,v):return str(next((CACHE/g/n/v).glob('*/*.jar')))
async def run():
 compiler=[jar('org.jetbrains.kotlin',n,v) for n,v in [('kotlin-compiler-embeddable','2.2.21'),('kotlin-stdlib','2.2.21'),('kotlin-script-runtime','2.2.21'),('kotlin-reflect','1.6.10')]]+[jar('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0'),jar('org.jetbrains','annotations','13.0')]
 main=ROOT/'app/build/tmp/kotlin-classes/v2Debug'
 runtime=[str(main),compiler[1],jar('com.squareup.okhttp3','okhttp','4.12.0'),jar('com.squareup.okio','okio-jvm','3.6.0'),jar('com.google.code.gson','gson','2.11.0'),os.environ['ANDROID_JAR']]
 source=Path(os.environ.get('CONTINUATION_CLIENT_SOURCE',ROOT/'app/src/main/java/com/littlebuddy/v2/VoiceClient.kt'))
 print('CLIENT_SOURCE_SHA256',hashlib.sha256(source.read_bytes()).hexdigest(),flush=True)
 with tempfile.TemporaryDirectory(dir=ROOT,prefix='continuation-tls-') as folder:
  out=Path(folder);ports=ROOT/'scripts/testing/media'
  media=out/'MediaPorts.kt';text=(ports/'MediaPorts.kt').read_text().replace('val instances=', '@JvmField var releaseFails=false;val instances=').replace('fun release(){state=0}', 'fun release(){if(releaseFails)error("fixture release");state=0}').replace('var playbackHeadPosition=0;', 'var writtenFirst=0;var writtenSecond=0;var playbackHeadPosition=0;')
  text=text.replace('playbackHeadPosition+=n;return n','repeat(n){when(a[off+it].toInt()){100->writtenFirst++;200->writtenSecond++;else->error("unexpected synthetic packet")}};val total=writtenFirst+writtenSecond;playbackHeadPosition=if(instances.first()===this && System.getProperty("continuation.mode")!="input")minOf(total,720)else total;return n')
  media.write_text(text)
  owner=out/'OwnerPorts.kt';owner.write_text((ports/'OwnerPorts.kt').read_text().replace('executor.execute(r);return true','if(executor.isShutdown)return false;return try{executor.execute(r);true}catch(_:RejectedExecutionException){false}'))
  sources=[owner]+[ports/(n+'.kt') for n in ['Base64Port','JsonPort']]+[media,ROOT/'scripts/testing/continuation/RealContinuationClient.kt']
  base=ROOT/'app/src/main/java/com/littlebuddy/v2'
  sources += [source if n=='VoiceClient' else base/(n+'.kt') for n in ['VoiceClient','InputGate','Playback','AndroidTrack','SessionTermination','TransportRetirement','OutputSlot','ClientPhases']]
  sources += [base/'parent/PinDiagnostic.kt']
  if (base/'OriginalContinuation.kt').exists():sources.append(base/'OriginalContinuation.kt')
  subprocess.run(['java','-Xmx512m','-cp',os.pathsep.join(compiler),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-Xfriend-paths='+str(main),'-classpath',os.pathsep.join(runtime),'-d',str(out/'classes'),*map(str,sources)],check=True)
  subprocess.run(['openssl','req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256','-nodes','-days','1','-subj','/CN=localhost','-addext','subjectAltName=DNS:localhost,IP:127.0.0.1','-keyout',str(out/'key'),'-out',str(out/'cert')],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
  subprocess.run(['keytool','-importcert','-noprompt','-alias','fixture','-file',str(out/'cert'),'-keystore',str(out/'trust.p12'),'-storetype','PKCS12','-storepass','fixture-only'],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
  tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.load_cert_chain(out/'cert',out/'key')
  backend=Path(os.environ.get('CONTINUATION_BACKEND_ROOT','/home/ubuntu/multica_workspaces/titan-q0u7-aa9ba699e3d3/tita-87-829bcaedfd74/workdir/failure-observer'))
  frozen='36f3876d92ec586ca75b443cb0314f05d70bd245'
  archive=subprocess.check_output(['git','archive',frozen,'backend'],cwd=backend)
  import tarfile,io
  frozen_root=out/'backend-source';frozen_root.mkdir()
  with tarfile.open(fileobj=io.BytesIO(archive)) as bundle:bundle.extractall(frozen_root,filter='data')
  sys.path.insert(0,str(frozen_root))
  from backend.v2.server import voice_server
  from backend.v2.fixture import SyntheticProviders,SyntheticPolicy
  from contextlib import asynccontextmanager
  print('BACKEND_SOURCE',frozen,flush=True)
  modes=os.environ.get('CONTINUATION_CASES','input,mid,ack_lost,permission,wrong_scope,deadline,release,second_drop').split(',')
  assert set(modes)<=set(('input','mid','ack_lost','permission','wrong_scope','deadline','release','second_drop'))
  for mode in modes:
   media.write_text(text) # already compiled native ports read the mode from the JVM property
   class Supplier(SyntheticProviders):
    def __init__(self):
     self.asr=0;self.endpoints=0;self.answer_calls=0;self.tts=0
     self.asr_gate=asyncio.Event();self.gates=[asyncio.Event(),asyncio.Event()]
     if mode!='input':self.asr_gate.set()
    @asynccontextmanager
    async def recognize(self,rate):
     self.asr+=1
     class Reader:
      async def write(_,pcm):pass
      async def finish(_):await self.asr_gate.wait();return 'fixed synthetic request'
     yield Reader()
    async def endpoint(self,text,context):self.endpoints+=1;return dict(completion='complete',meaning='new_turn')
    @asynccontextmanager
    async def answer(self,text,context):
     self.answer_calls+=1
     async def lines():yield '第一句。';yield '第二句。'
     yield lines()
    @asynccontextmanager
    async def synthesize(self,text,rate):
     index=self.tts;self.tts+=1
     async def frames():
      await self.gates[index].wait()
      yield (100 if index==0 else 200).to_bytes(2,'little',signed=True)*240
      yield (100 if index==0 else 200).to_bytes(2,'little',signed=True)*240
     yield frames()
   supplier=Supplier();peers=[];snapshots=[];interactions=[0];checkpoints=asyncio.Queue();resumed_event=asyncio.Event();head720=asyncio.Event();invalidated=asyncio.Event()
   class Observer:
    def attach(self,peer):
     peers.append(peer);link=peer.socket
     valid_interaction=peer.session.valid_interaction
     def interaction():interactions[0]+=1;return valid_interaction()
     peer.session.valid_interaction=interaction
     original_send_event=link.send
     async def send_event(raw):
      if json.loads(raw)['type']=='reply_end':snapshots.append(('reply',peer.input_budget.deadline,peer.session.expires,id(peer.input_budget),interactions[0]))
      return await original_send_event(raw)
     link.send=send_event
     original_recv=link.recv
     async def recv():
      raw=await original_recv();event=json.loads(raw)
      if mode=='ack_lost' and event['type']=='ack' and event['head']==720:
       link.socket.transport.abort();return await original_recv()
      return raw
     link.recv=recv
     original_resume=link.resume
     async def resume(socket,raw):
      original_send=socket.send
      async def send(data):
       event=json.loads(data)
       if mode=='wrong_scope' and event['type']=='resumed':data=json.dumps(dict(event,revision=event['revision']+1))
       if mode=='second_drop' and event['type']=='audio':socket.transport.abort();return
       return await original_send(data)
      socket.send=send
      ok=await original_resume(socket,raw)
      if ok:snapshots.append(('resume',peer.input_budget.deadline,peer.session.expires,id(peer.input_budget),interactions[0]))
      return ok
     link.resume=resume
   async def wait_for(predicate,seconds=3):
    async with asyncio.timeout(seconds):
     while not predicate():await asyncio.sleep(.002)
   async with voice_server('127.0.0.1',0,tls,'TestOnly'*5,supplier,SyntheticPolicy(),continuation=True,failure_observation=Observer()) as server:
    port=server.sockets[0].getsockname()[1]
    process=await asyncio.create_subprocess_exec('java','-Xmx256m','-Dcontinuation.mode='+mode,'-Djavax.net.ssl.trustStore='+str(out/'trust.p12'),'-Djavax.net.ssl.trustStorePassword=fixture-only','-cp',os.pathsep.join([str(out/'classes'),*runtime]),'com.littlebuddy.v2.RealContinuationClientKt',f'wss://localhost:{port}/v2/voice',mode,stdout=asyncio.subprocess.PIPE)
    async def read_output():
     async for raw in process.stdout:
      line=raw.decode().strip();print(line,flush=True)
      if line.startswith('CHECKPOINT_'):await checkpoints.put(line)
      if line=='RESUME_ACCEPTED':resumed_event.set()
      if line=='HEAD_720':head720.set()
      if line in ('PERMISSION_REVOKED','RELEASE_INJECTED'):invalidated.set()
    reader=asyncio.create_task(read_output())
    try:
     phase='PROBE' if mode=='input' else 'BOUND'
     async with asyncio.timeout(4):
      while await checkpoints.get()!='CHECKPOINT_'+phase:pass
     peer=peers[0];original_deadline=peer.input_budget.deadline;original_expiry=peer.session.expires;original_budget=id(peer.input_budget);original_interactions=interactions[0]
     if mode=='input':
      peer.socket.socket.transport.abort()
      await asyncio.wait_for(resumed_event.wait(),3);supplier.asr_gate.set()
      for gate in supplier.gates:gate.set()
     else:
      supplier.gates[0].set();await wait_for(lambda:peer.session.head==480)
      supplier.gates[1].set();await asyncio.wait_for(head720.wait(),3)
      if mode!='ack_lost':
       await wait_for(lambda:peer.session.head==720)
       if mode in ('permission','release'):
        await peer.socket.send(json.dumps(dict(v=2,type='thinking_wait',epoch=peer.epoch,revision=peer.revision)))
        await asyncio.wait_for(invalidated.wait(),1)
       if peer.socket.socket is not None:peer.socket.socket.transport.abort()
     code=await asyncio.wait_for(process.wait(),26 if mode=='deadline' else 12)
     await reader
     assert code==0,mode
     assert len(peers)==1,'reconnect created a new VoicePeer/request'
     assert supplier.asr==supplier.endpoints==supplier.answer_calls==1
     assert supplier.tts==2
     if mode in ('input','mid'):
      assert {row[0] for row in snapshots}=={'resume','reply'}
      resumed_rows=[row for row in snapshots if row[0]=='resume']
      assert all(row[1:]==(original_deadline,original_expiry,original_budget,original_interactions) for row in resumed_rows),'resume itself changed budget/TTL/interaction'
      assert all(row[1]==original_deadline and row[3]==original_budget for row in snapshots),'original response budget changed'
      assert interactions[0]==original_interactions+(1 if mode=='input' else 0),'unexpected interaction/TTL renewal beyond the original begin_turn'
     print('REAL_BACKEND_CONTINUATION',mode,'same_peer=1 asr=1 endpoint=1 generation=1 tts=2 original_deadline=1 PASS',flush=True)
    finally:
     if process.returncode is None:process.kill();await process.wait()
     await reader
asyncio.run(run())
