package com.littlebuddy.v2
import android.media.AudioTrack
import android.os.Handler
import com.littlebuddy.SpeechDetector
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Test

class ClarifyLoop {
 private fun pcm(path:String):ShortArray {
    val buf=ByteBuffer.wrap(File(path).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return ShortArray(buf.remaining()).also {buf.get(it)}
 }
 @Test fun localReplay() {
  val far=pcm("app/src/v2Debug/assets/v2-local-clarify-simple.pcm")
  val near=pcm("app/src/androidTest/assets/wake/command-alone.pcm")
  val failures=mutableListOf<String>()
  for(delayMs in listOf(60,180)) for(gain in listOf(.15,.4,.8)) for(mode in listOf("echo","near","mixed","after")) {
   val owner=Handler()
   try {
    var now=0L
    val reference=RenderedEcho()
    val window=EchoWindow()
    val detector=SpeechDetector(320,36.0)
    val player=Playback({AndroidTrack(owner,render=reference,routeLost={})},{now},{})
    var cancelled=0;var ended=0;var first=-1;val nearStart=if(mode=="after") far.size/480+2 else 50
    player.clarify(1,far.copyOf(),{}, {ended++},{cancelled++})
    val native=AudioTrack.instances.last()
    native.writeLimit=480
    var head=0
    for(block in 0 until (far.size/480+100)) {
      now=block*20L
      native.playbackHeadPosition=minOf(head,far.size)
      player.tick()
      val delay=delayMs*24
      val frame=ShortArray(320) {i->
        val pos=block*480+i*3/2-delay
        val direct=if(pos in 0 until far.lastIndex) (if(i%2==0)far[pos].toDouble() else (far[pos]+far[pos+1])*.5)*if(mode=="near")0.0 else gain else 0.0
        val talk=block*320+i-nearStart*320
        (direct+if(mode!="echo" && talk in near.indices)near[talk].toDouble() else 0.0).toInt().coerceIn(-32768,32767).toShort()
      }
      if(window.feed(reference,frame,320,detector)){
        if(first<0){first=block;if(player.localActive)player.stop();break}
      }
      head+=480
    }
    println("case=$mode delay=$delayMs gain=$gain first_vad_ms=${first*20} ended=$ended cancelled=$cancelled rendered_head=$head size=${far.size}")
    val ok=when(mode){"echo" -> first<0 && ended==1 && cancelled==0; "after" -> first in nearStart..nearStart+35 && ended==1 && cancelled==0; else -> first in nearStart..nearStart+35 && cancelled==1 && ended==0}
    if(!ok) failures.add("$mode/$delayMs/$gain:$first/$ended/$cancelled")
   } finally {owner.close()}
  }
  check(failures.isEmpty()){failures.joinToString()}
 }
}
