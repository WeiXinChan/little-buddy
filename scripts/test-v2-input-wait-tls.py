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
  media=out/'MediaPorts.kt';text=(ports/'MediaPorts.kt').read_text().replace('var playbackHeadPosition=0;', 'var writtenTotal=0;var maxHead=0;private var position=0;val playbackHeadPosition:Int get(){if(playState==1){position=minOf(position+2400,writtenTotal,if(instances.first()===this)13312 else Int.MAX_VALUE);maxHead=maxOf(maxHead,position)};return position};')
  text=text.replace('playbackHeadPosition+=n;return n','val count=minOf(n,1376-(writtenTotal-position));writtenTotal+=count;return count')
  text=text.replace('fun flush(){}','fun flush(){position=writtenTotal}')
  media.write_text(text)
  owner=out/'OwnerPorts.kt';text=(ports/'OwnerPorts.kt').read_text().replace('object SystemClock {@JvmStatic fun elapsedRealtime()=System.nanoTime()/1_000_000}', 'object SystemClock {@JvmField var now=0L;@JvmStatic fun elapsedRealtime()=now}')
  text=text.replace('    fun postDelayed(r:Runnable,d:Long):Boolean{', '    private var frozen=false\n    fun freezeTimers(){frozen=true;tasks.values.forEach{it.cancel(false)}}\n    fun thawOnce(){val saved=tasks.keys.toList();post{saved.forEach{it.run()}}}\n    fun postDelayed(r:Runnable,d:Long):Boolean{if(frozen)return true;')
  text=text.replace('executor.execute(r);return true','if(executor.isShutdown)return false;return try{executor.execute(r);true}catch(_:RejectedExecutionException){false}')
  owner.write_text(text)
  sources=[owner]+[ports/(n+'.kt') for n in ['Base64Port','JsonPort']]+[media,ROOT/'scripts/testing/continuation/RealInputWaitClient.kt']
  base=ROOT/'app/src/main/java/com/littlebuddy/v2'
  sources += [source if n=='VoiceClient' else base/(n+'.kt') for n in ['VoiceClient','InputGate','Playback','AndroidTrack','SessionTermination','TransportRetirement','OutputSlot','ClientPhases']]
  sources += [base/'parent/PinDiagnostic.kt']
  if (base/'OriginalContinuation.kt').exists():sources.append(base/'OriginalContinuation.kt')
  subprocess.run(['java','-Xmx512m','-cp',os.pathsep.join(compiler),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-Xfriend-paths='+str(main),'-classpath',os.pathsep.join(runtime),'-d',str(out/'classes'),*map(str,sources)],check=True)
  subprocess.run(['openssl','req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256','-nodes','-days','1','-subj','/CN=localhost','-addext','subjectAltName=DNS:localhost,IP:127.0.0.1','-keyout',str(out/'key'),'-out',str(out/'cert')],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
  subprocess.run(['keytool','-importcert','-noprompt','-alias','fixture','-file',str(out/'cert'),'-keystore',str(out/'trust.p12'),'-storetype','PKCS12','-storepass','fixture-only'],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
  tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);tls.load_cert_chain(out/'cert',out/'key')
  modes=os.environ.get('INPUT_WAIT_CASES','pump,endpoint,unknown,stale_epoch,stale_revision,stale_session,changed_turn,protocol,continue').split(',')
  for mode in modes:
   state=dict(epoch=0,revision=0,player=None,stream=0,sent=0,head=0,probes=0,old=True)
   armed=asyncio.Event();stale=asyncio.Event()
   async def peer(ws):
    async def send(kind,**kw):
     event=dict(v=2,type=kind,epoch=state['epoch'],revision=state['revision'],session='a'*32,turn=0);event.update(kw);await ws.send(json.dumps(event))
    async def feed():
     total=59040 if state['old'] else 960
     while state['sent']<total and state['sent']<state['head']+4800:
      start=state['sent'];end=min(start+2400,total);state['sent']=end
      await send('audio',player=state['player'],stream=state['stream'],segment='fixed',start=start,end=end,pcm=base64.b64encode(bytes((end-start)*2)).decode())
    try:
     async for raw in ws:
      e=json.loads(raw);kind=e['type']
      if kind=='scope':await send('scope',protocol_contract='v2-voice2-safety1-images2-volume1-management1-end1',management_v=1,state='active')
      elif kind=='wake_solo':await send('open')
      elif kind=='advance':state['revision']=e['revision']
      elif kind=='probe':
       state['probes']+=1
       if e['revision']==2:await send('endpoint',completion='complete')
       elif state['probes']<6:await send('endpoint',completion='incomplete')
       else:
        await asyncio.wait_for(armed.wait(),1)
        if mode=='pump':continue
        if mode=='unknown':await send('decision',meaning='unknown')
        elif mode=='protocol':await send('endpoint',completion='invalid')
        elif mode=='changed_turn':
         await send('scope',turn=1,protocol_contract='v2-voice2-safety1-images2-volume1-management1-end1',management_v=1,state='active')
         await send('thinking_wait')
        elif mode.startswith('stale'):
         await send('endpoint',completion='complete',**({'epoch':9} if mode=='stale_epoch' else {'revision':9} if mode=='stale_revision' else {'session':'b'*32}))
         await send('thinking_wait');await asyncio.wait_for(stale.wait(),1)
        else:await send('endpoint',completion='complete')
      elif kind=='seal':await send('decision',meaning='new_turn',intent='fixed')
      elif kind=='stop':state.update(epoch=e['epoch'],old=False,sent=0,head=0);await send('open')
      elif kind=='bind':
       state['player']=e['player'];state['stream']+=1
       await send('bound',player=e['player'],stream=state['stream'],identity=dict(session='a'*32,turn=0));await feed()
      elif kind=='ack':
       state['head']=e['head']
       if not state['old'] and e['head']==960:await send('reply_end',head=960,public_facts=0)
       else:await feed()
    except Exception as error:
     from websockets.exceptions import ConnectionClosed
     if not isinstance(error,ConnectionClosed):raise
   async with serve(peer,'127.0.0.1',0,ssl=tls) as server:
    port=server.sockets[0].getsockname()[1]
    process=await asyncio.create_subprocess_exec('java','-Xmx256m','-Djavax.net.ssl.trustStore='+str(out/'trust.p12'),'-Djavax.net.ssl.trustStorePassword=fixture-only','-cp',os.pathsep.join([str(out/'classes'),*runtime]),'com.littlebuddy.v2.RealInputWaitClientKt',f'wss://localhost:{port}/v2/voice',mode,stdout=asyncio.subprocess.PIPE)
    async def reader():
     async for raw in process.stdout:
      line=raw.decode().strip();print(line,flush=True)
      if line=='WAIT_ARMED':armed.set()
      if line=='STALE_IGNORED':stale.set()
    task=asyncio.create_task(reader())
    try:assert await asyncio.wait_for(process.wait(),11)==0,mode
    finally:
     if process.returncode is None:process.kill();await process.wait()
     await task
   print('INPUT_WAIT_TLS',mode,'PASS',flush=True)
asyncio.run(run())
