package com.littlebuddy.v2
class VoiceClient {
 internal val renderReference:RenderedEcho? get()=null // This capture fixture has no renderer.
 @Volatile var idleSerial=0L
 @Volatile var inputSerial=0L
 val received=mutableListOf<ShortArray>()
 val wakes=mutableListOf<Long>()
 internal val boundaries=mutableListOf<WakeBoundary>()
 var imports=0;var importEnds=0
 val order=mutableListOf<String>()
 val capturedTimes=mutableListOf<Long>()
 fun frame(a:ShortArray,b:Boolean,c:Long){order+="frame";capturedTimes+=c;received+=a.copyOf()}
 fun beginCaptureImport(t:Long){imports++}
 fun endCaptureImport(){importEnds++}
 fun quiet(){}
 fun wake(t:Long,wakeTailFrame:Long=-1,captureFrame:Long=-1,wakeRelativeMs:Long=-1){order+="wake";wakes+=t;boundaries+=WakeBoundary(t,wakeTailFrame,captureFrame,wakeRelativeMs)}
}

internal object CaptureMonotonic {fun nowMs()=android.os.SystemClock.uptimeMillis()}
