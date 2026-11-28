package com.littlebuddy.v2

import android.os.Handler
import android.os.SystemClock
import android.media.AudioTrack
import com.littlebuddy.v2.parent.PinDiagnostic
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real VoiceClient/Playback and native owner ports over authenticated TLS. */
private fun runClient(args:Array<String>){
    val mode=args[1];val rejected=mode in setOf("ack_lost","permission","wrong_scope","deadline","release","second_drop")
    val owner=Handler();val done=CountDownLatch(1);val slot=OutputSlot()
    var factories=0;var failed=0;var ready=0;var replies=0;var phases=0;var captured=-1L;var resumes=0;var initialDeadline=-1L
    var failureSource=PinDiagnostic.FailSource.NONE
    var allowed=true;var at=0L;var after=0L;var resumeBoundary=-1L
    PinDiagnostic.installRuntime{event->
        if(event.stage==PinDiagnostic.RuntimeStage.RESUME_OFFER){
            if(initialDeadline<0)initialDeadline=event.resumeDeadlineBootMs
            println("CHECKPOINT_${event.resumePhase.name}")
        }
        if(event.stage==PinDiagnostic.RuntimeStage.RESUME_BEGIN){at=event.resumeDeadlineBootMs;resumeBoundary=event.resumeHead;println("RESUME_BEGIN")}
        if(event.stage==PinDiagnostic.RuntimeStage.RESUME_ACCEPTED){resumes++;after=event.resumeDeadlineBootMs;println("RESUME_ACCEPTED")}
        if(event.stage==PinDiagnostic.RuntimeStage.CLIENT_FAIL)failureSource=event.source
    }
    val releases=java.util.concurrent.CopyOnWriteArrayList<ClientPhaseEvent>()
    ClientPhasePort.install {event->
        if(event.phase==ClientPhase.TRACK_RELEASE)releases+=event
        if(event.phase==ClientPhase.PROBE_SENT)captured=event.capturedLastSpeechBootMs
        if(event.phase==ClientPhase.FIRST_NATIVE_HEAD_PROGRESS)phases++
    }
    lateinit var client:VoiceClient
    client=VoiceClient(owner,{status->if(status=="listening" && AudioTrack.instances.firstOrNull()?.writtenSecond==480) {
            if(mode=="permission"){allowed=false;println("PERMISSION_REVOKED")}
            if(mode=="release"){AudioTrack.releaseFails=true;println("RELEASE_INJECTED")}
        }}, {}, {_,_->error("unexpected image")},
        failed={failed++;done.countDown()},requiredContract=ReleaseCompatibility.CONTRACT,outputSlot=slot,permitted={allowed},
        observed={ack->println("HEAD_${ack.head}")},
        playbackSettings=com.littlebuddy.v2.parent.ParentPlaybackSettings(volume=35),
        freshTransport={factories++;check(AudioTrack.instances.all{it.state==0});if(mode=="deadline"){val remaining=at-SystemClock.elapsedRealtime();check(remaining in 0..15000);Thread.sleep(remaining+40)};VoiceTransport(okhttp3.OkHttpClient.Builder().build(),{})},
        ready={ready++;client.wake();client.frame(ShortArray(320),true,SystemClock.elapsedRealtime());client.quiet()},
        completed={_,_->replies++;owner.postDelayed({client.frame(ShortArray(320),false);done.countDown()},30)})
    owner.post {client.connect(args[0],"TestOnly".repeat(5))}
    try {
        check(done.await(if(mode=="deadline")24 else 10,TimeUnit.SECONDS)){"original continuation incomplete"}
        val barrier=CountDownLatch(1);owner.post{barrier.countDown()};check(barrier.await(1,TimeUnit.SECONDS))
        println("CONTINUATION_CLIENT mode=$mode failed=$failed ready=$ready replies=$replies tracks=${AudioTrack.instances.size} first_heads=$phases resumes=$resumes source=${failureSource.name} boundary=$resumeBoundary")
        check(ready==1 && captured>0 && factories<=1)
        if(rejected){check(failed==1 && replies==0);if(mode!="second_drop")check(resumes==0)}
        else {
            check(failed==0 && replies==1 && resumes==1 && factories==1){"original request lost after disconnect"}
            check(at==after && after<=initialDeadline && after<=captured+15000){"resume renewed original deadline"}
            check(AudioTrack.instances.last().volume==0.35f)
            if(mode=="input"){check(AudioTrack.instances.size==1 && phases==1 && resumeBoundary==0L)}
            else {
                check(AudioTrack.instances.size==2 && phases==1 && resumeBoundary==720L)
                check(AudioTrack.instances[0].writtenFirst==480 && AudioTrack.instances[0].writtenSecond==480)
                check(AudioTrack.instances[1].writtenFirst==0 && AudioTrack.instances[1].writtenSecond==240){"completed PCM was replayed"}
            }
        }
    } finally {
        val closed=CountDownLatch(1);owner.post{client.close();closed.countDown()};check(closed.await(2,TimeUnit.SECONDS));owner.close()
        check(AudioTrack.instances.all{it.state==0} || mode=="release")
        if(mode!="release")check(slot.idle) else check(!slot.idle)
        check(releases.size==AudioTrack.instances.size && releases.map{it.nativeTrackSerial}.toSet().size==releases.size)
        if(!rejected){check(releases.all{it.accepted && it.snapshotValid && it.writtenFrames>=it.playedFrames});check(releases.last().endReason==TrackEndReason.NATURAL);if(mode=="mid")check(releases.first().endReason==TrackEndReason.RECONNECT)}
        ClientPhasePort.install(null);PinDiagnostic.installRuntime(null)
    }
}
fun main(args:Array<String>){try{runClient(args);kotlin.system.exitProcess(0)}catch(t:Throwable){t.printStackTrace();kotlin.system.exitProcess(1)}}
