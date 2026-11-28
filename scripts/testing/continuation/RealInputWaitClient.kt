package com.littlebuddy.v2
import android.os.Handler
import android.os.SystemClock
import android.media.AudioTrack
import com.littlebuddy.v2.parent.PinDiagnostic
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private fun runWait(args:Array<String>){
    val mode=args[1];val owner=Handler();val done=CountDownLatch(1);val slot=OutputSlot()
    var failed=0;var retired=0;var replies=0;var advanced=false;var continued=false;var armed=false
    var source=PinDiagnostic.FailSource.NONE;var origin=PinDiagnostic.InputExpiryOrigin.NONE
    lateinit var client:VoiceClient
    PinDiagnostic.installRuntime{e->
        if(e.stage==PinDiagnostic.RuntimeStage.CLIENT_FAIL)source=e.source
        if(e.stage==PinDiagnostic.RuntimeStage.INPUT_WAIT_EXPIRED)origin=e.inputExpiryOrigin
        if(e.stage==PinDiagnostic.RuntimeStage.INPUT_PROBE && e.inputProbeCount==6 && mode!="continue"){
            owner.freezeTimers();SystemClock.now=19848;armed=true;println("WAIT_ARMED")
            if(mode=="pump")owner.thawOnce()
        }
    }
    client=VoiceClient(owner,{status->
        if(status=="waiting_incomplete" && !armed){
            if(mode=="continue" && !continued){continued=true;owner.post{SystemClock.now=9000;client.frame(ShortArray(320),true,9000);client.quiet();SystemClock.now=10500}}
            else if(mode!="continue")SystemClock.now+=2501
        }
        if(armed && status=="listening" && (mode.startsWith("stale") || mode=="changed_turn")){check(retired==0);println("STALE_IGNORED");owner.thawOnce()}
    },{}, {_,_->error("no image")},
        failed={failed++;done.countDown()},requiredContract=ReleaseCompatibility.CONTRACT,outputSlot=slot,
        inputWaitRetired={retired++;check(it.revision==1L)},
        observed={ack->if(ack.head==13312L && !advanced){advanced=true
            owner.post(object : Runnable {
                override fun run() {
                    if (AudioTrack.instances.first().writtenTotal < 14688) {
                        if (done.count > 0) owner.postDelayed(this, 5)
                        return
                    }
                    owner.removeCallbacks(this)
                    SystemClock.now=4848
                    client.frame(ShortArray(320),true,4848)
                    client.quiet()
                    SystemClock.now=6500
                }
            })}},
        ready={client.wake(0);SystemClock.now=600},completed={_,_->replies++;done.countDown()})
    owner.post{client.connect(args[0],"A".repeat(32))}
    try {
        check(done.await(8,TimeUnit.SECONDS)){"wait ordering incomplete"}
        val native=AudioTrack.instances.first()
        println("INPUT_WAIT mode=$mode failed=$failed retired=$retired replies=$replies source=${source.name} origin=${origin.name} old_written=${native.writtenTotal} old_max_head=${native.maxHead}")
        check(advanced && native.maxHead==13312 && native.writtenTotal-native.maxHead in 1..1376)
        if(mode=="continue")check(failed==0 && retired==0 && replies==1 && AudioTrack.instances.size==2)
        else if(mode in setOf("protocol","changed_turn"))check(failed==1 && retired==0 && source==if(mode=="protocol")PinDiagnostic.FailSource.RECEIVE_PROTOCOL else PinDiagnostic.FailSource.PLAYBACK_PUMP)
        else {
            check(failed==1 && retired==1 && replies==0 && source==PinDiagnostic.FailSource.INPUT_WAIT)
            check(origin==when(mode){"endpoint"->PinDiagnostic.InputExpiryOrigin.ENDPOINT;"unknown"->PinDiagnostic.InputExpiryOrigin.DECISION;else->PinDiagnostic.InputExpiryOrigin.PUMP})
        }
        check(native.state==0 && slot.idle== (mode!="continue"))
    } finally {
        val close=CountDownLatch(1);owner.post{client.close();close.countDown()};check(close.await(1,TimeUnit.SECONDS));owner.close();PinDiagnostic.installRuntime(null)
        check(slot.idle && AudioTrack.instances.all{it.state==0})
    }
}
fun main(args:Array<String>){try{runWait(args);kotlin.system.exitProcess(0)}catch(t:Throwable){t.printStackTrace();kotlin.system.exitProcess(1)}}
