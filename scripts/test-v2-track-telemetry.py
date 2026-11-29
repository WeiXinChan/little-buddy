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
 s=s.replace('var underrunCount=0;', 'var underrunValue=0;var underrunThrows=false;var underrunReads=0;var startupUnderruns=0;var removeThrows=false;var writeLimit=Int.MAX_VALUE;val underrunCount:Int get(){underrunReads++;check(!underrunThrows);return underrunValue};')
 s=s.replace('fun write(a:ShortArray,off:Int,n:Int,mode:Int):Int {playbackHeadPosition+=n;return n}', 'fun write(a:ShortArray,off:Int,n:Int,mode:Int):Int {val count=minOf(n,writeLimit);playbackHeadPosition+=count;return count}')
 s=s.replace('fun play(){plays++;playState=1}', 'fun play(){plays++;playState=1;underrunValue+=startupUnderruns}').replace('fun flush(){}','fun flush(){playbackHeadPosition=0}').replace('fun stop(){playState=0}', 'fun stop(){playState=0;underrunValue=0}').replace('fun removeOnRoutingChangedListener(l:AudioRouting.OnRoutingChangedListener){}', 'fun removeOnRoutingChangedListener(l:AudioRouting.OnRoutingChangedListener){check(!removeThrows)}')
 media.write_text(s)
 base=ROOT/'app/src/main/java/com/littlebuddy/v2'
 sources=[ports/'OwnerPorts.kt',media,ROOT/'scripts/testing/track-diagnostics/ClarifyLoop.kt',ROOT/'scripts/testing/track-diagnostics/TrackTelemetryTest.kt']+[base/(n+'.kt') for n in ['RenderedEcho','AndroidTrack','Playback','NativeEvidence','ClientPhases']]+[base/'parent/PinDiagnostic.kt']
 subprocess.run(['java','-Xmx512m','-cp',os.pathsep.join(compiler),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-Xfriend-paths='+str(main),'-classpath',os.pathsep.join(runtime),'-d',str(out/'classes'),*map(str,sources)],check=True)
 subprocess.run(['java','-Xmx256m','-cp',os.pathsep.join([str(out/'classes'),*runtime]),'org.junit.runner.JUnitCore','com.littlebuddy.v2.TrackTelemetryTest','com.littlebuddy.v2.ClarifyLoop'],check=True)
