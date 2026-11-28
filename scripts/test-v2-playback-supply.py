#!/usr/bin/env python3
"""Production AndroidTrack snapshot/cleanup semantics with controlled native ports. Use build lock."""
import os,subprocess,tempfile
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1];CACHE=Path.home()/'.gradle/caches/modules-2/files-2.1'
def jar(g,n,v):return str(next((CACHE/g/n/v).glob('*/*.jar')))
compiler=[jar('org.jetbrains.kotlin',n,v) for n,v in [('kotlin-compiler-embeddable','2.2.21'),('kotlin-stdlib','2.2.21'),('kotlin-script-runtime','2.2.21'),('kotlin-reflect','1.6.10')]]+[jar('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0'),jar('org.jetbrains','annotations','13.0')]
main=ROOT/'app/build/tmp/kotlin-classes/v2Debug'
runtime=[str(main),compiler[1],jar('junit','junit','4.13.2'),jar('org.hamcrest','hamcrest-core','1.3')]
with tempfile.TemporaryDirectory(dir=ROOT,prefix='track-telemetry-') as folder:
 out=Path(folder);ports=ROOT/'scripts/testing/media'
 media=out/'MediaPorts.kt';s=(ports/'MediaPorts.kt').read_text()
 old='fun write(a:ShortArray,off:Int,n:Int,mode:Int):Int {playbackHeadPosition+=n;return n}'
 assert s.count(old)==1
 s=s.replace('var underrunCount=0;', 'var expectedTotal=0;var interiorEmptyMs=0;var queuedFrames=0;var writtenTotal=0;var writeLimit=Int.MAX_VALUE;var emptyMs=0;private var starving=false;var underrunCount=0;')
 s=s.replace(old, 'fun write(a:ShortArray,off:Int,n:Int,mode:Int):Int {val count=minOf(n,2400-queuedFrames,writeLimit);queuedFrames+=count;writtenTotal+=count;if(count>0)starving=false;return count}')
 s=s.replace('fun flush(){}','fun advance(ms:Int){if(playState!=1)return;val requested=ms*24;val count=minOf(requested,queuedFrames);queuedFrames-=count;playbackHeadPosition+=count;if(count<requested){emptyMs+=(requested-count)/24;if(playbackHeadPosition<expectedTotal)interiorEmptyMs+=(requested-count)/24;if(!starving){underrunCount++;starving=true}}};fun flush(){queuedFrames=0}')
 s=s.replace('var underrunCount=0;', 'var underrunReads=0;var underrunValue=0;val underrunCount:Int get(){underrunReads++;return underrunValue};').replace('underrunCount++','underrunValue++')
 media.write_text(s)
 owner=out/'OwnerPorts.kt';owner.write_text((ports/'OwnerPorts.kt').read_text().replace('object SystemClock {@JvmStatic fun elapsedRealtime()=System.nanoTime()/1_000_000}', 'object SystemClock {@JvmField var now=0L;@JvmStatic fun elapsedRealtime()=now}'))
 base=ROOT/'app/src/main/java/com/littlebuddy/v2'
 sources=[owner,media,ROOT/'scripts/testing/track-diagnostics/SupplyControlsTest.kt',ROOT/'scripts/testing/track-diagnostics/SupplySamplerTest.kt']+[base/(n+'.kt') for n in ['AndroidTrack','Playback','NativeEvidence','ClientPhases','OutputSlot']]+[base/'parent/PinDiagnostic.kt']
 subprocess.run(['java','-Xmx512m','-cp',os.pathsep.join(compiler),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-Xfriend-paths='+str(main),'-classpath',os.pathsep.join(runtime),'-d',str(out/'classes'),*map(str,sources)],check=True)
 subprocess.run(['java','-Xmx256m','-cp',os.pathsep.join([str(out/'classes'),*runtime]),'org.junit.runner.JUnitCore','com.littlebuddy.v2.SupplyControlsTest','com.littlebuddy.v2.SupplySamplerTest'],check=True)
