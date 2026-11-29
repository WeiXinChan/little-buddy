package com.littlebuddy.v2

import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.littlebuddy.v2.parent.ParentPlaybackSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Same Playback -> AndroidTrack.write -> native nonblocking API; never launches capture/Activity. */
class SyntheticPlaybackInstrumentedTest {
    private val instrumentation get()=InstrumentationRegistry.getInstrumentation()
    private fun emit(row:JSONObject) {
        check(row.toString().length<8192)
        instrumentation.sendStatus(0,Bundle().apply{putString("synthetic_playback",row.toString())})
    }
    @Test fun dedicatedKnownPcmControls() {
        val requestedRun=InstrumentationRegistry.getArguments().getString("syntheticRun")
        assumeTrue("explicit syntheticRun required; default suites must not start this probe",requestedRun!=null)
        val run=checkNotNull(requestedRun)
        require(run.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
        assertEquals("com.littlebuddy.sim.v2",instrumentation.targetContext.packageName)
        for(mode in SyntheticPlaybackProbe.cases) {
            emit(JSONObject().put("run",run).put("case",mode).put("kind","case_begin").put("pid",android.os.Process.myPid()).put("boot",SystemClock.elapsedRealtime()))
            val thread=HandlerThread("synthetic-playback-$mode").apply{start()};val owner=Handler(thread.looper)
            val done=CountDownLatch(1);val failure=AtomicReference<Throwable?>()
            owner.post {
                val metrics=mutableListOf<TrackMetric>();var recording:SyntheticPlaybackProbe.RecordingPort?=null;var exported=false
                fun exportWrites(writes:List<SyntheticPlaybackProbe.Write>) {
                    if(exported)return
                    for(w in writes)emit(JSONObject().put("run",run).put("case",mode).put("kind","write").put("packet",w.packet).put("offset",w.offset).put("requested",w.requested).put("offered",w.offered).put("accepted",w.accepted).put("cumulative",w.cumulative).put("accepted_sha256",w.acceptedSha).put("head",w.head).put("before_boot",w.before).put("after_boot",w.after))
                    exported=true
                }
                try {
                    val result=SyntheticPlaybackProbe.run(mode,SystemClock::elapsedRealtime,{Thread.sleep(2)},factory={
                        AndroidTrack(owner,settings=ParentPlaybackSettings(volume=0,rate=100),phase={metrics.add(it)},routeLost={error("SYNTHETIC_ROUTE_CHANGED")})
                    },recording={recording=it})
                    val content=metrics.firstOrNull{it.phase==ClientPhase.TRACK_CONTENT_END}
                    val ended=metrics.firstOrNull{it.phase==ClientPhase.TRACK_END}
                    val release=metrics.firstOrNull{it.phase==ClientPhase.TRACK_RELEASE}
                    val changes=metrics.mapNotNull{it.supply}.filter{it.delta>0 && it.valid && it.previousBoot>=0 && !it.suspended}
                    val interior=changes.filter{it.previousHead>0 && it.headAfter<result.accepted}
                    val tail=changes.filter{it.previousHead>=result.accepted && content!=null && it.beforeBoot>=content.contentBootMs}
                    val calibration=if(mode!="interior_supply_gap")"not_required"else if(interior.isNotEmpty())"detected"else"unknown_no_valid_interior_event"
                    emit(JSONObject().put("run",run).put("case",mode).put("kind","summary").put("pid",android.os.Process.myPid())
                        .put("reference_sha256",result.referenceSha).put("accepted_sha256",result.acceptedSha).put("accepted_frames",result.accepted).put("expected_frames",result.expected)
                        .put("pcm_matches",result.pcmMatches).put("mismatch_first",result.mismatchFirst?:JSONObject.NULL).put("mismatch_last",result.mismatchLast?:JSONObject.NULL)
                        .put("head",result.head).put("ack_head",result.ackHead).put("short_writes",result.shortWrites).put("zero_writes",result.zeroWrites)
                        .put("content_boot",content?.contentBootMs?:JSONObject.NULL).put("end_boot",result.endBoot).put("release_confirmed",result.releaseConfirmed)
                        .put("native_track",content?.nativeTrackSerial?:JSONObject.NULL).put("interior_events",interior.size).put("tail_events",tail.size).put("counter_calibration",calibration)
                        .put("counter_complete_coverage",false).put("acoustics_verified",false).put("injected_gap_ms",result.injectedGapMs))
                    exportWrites(result.writes)
                    for(m in metrics) {
                        val s=m.supply
                        emit(JSONObject().put("run",run).put("case",mode).put("kind","metric").put("phase",m.phase.name).put("native_track",m.nativeTrackSerial)
                            .put("valid",m.snapshotValid).put("success",m.success).put("end_reason",m.endReason.name).put("head",m.playedFrames).put("written",m.writtenFrames)
                            .put("count_content",m.contentUnderruns).put("count_end",m.endUnderruns).put("count_release",m.releaseUnderruns)
                            .put("window_from",s?.previousBoot?:JSONObject.NULL).put("window_to",s?.afterBoot?:JSONObject.NULL).put("head_from",s?.previousHead?:JSONObject.NULL).put("head_to",s?.headAfter?:JSONObject.NULL)
                            .put("delta",s?.delta?:JSONObject.NULL).put("supply_valid",s?.valid?:JSONObject.NULL).put("suspended",s?.suspended?:JSONObject.NULL))
                    }
                    // Test volume affects only this new track; never a stored setting or stream-volume command.
                    assertTrue(result.releaseConfirmed);assertEquals(result.accepted.toLong(),result.head);assertEquals(result.head,result.ackHead)
                    when(mode) {
                        "reordered_pcm" -> {assertFalse(result.pcmMatches);assertEquals(9600,result.mismatchFirst);assertEquals(11520,result.mismatchLast)}
                        "missing_frames" -> {assertFalse(result.pcmMatches);assertEquals(23520,result.accepted)}
                        else -> assertTrue(result.pcmMatches)
                    }
                    if(mode=="short_write")assertTrue(result.shortWrites>0)
                    assertNotNull(content);assertNotNull(ended);assertNotNull(release)
                    assertEquals(TrackEndReason.NATURAL,ended!!.endReason);assertTrue(release!!.success && release.snapshotValid)
                } catch(t:Throwable) {failure.set(t);recording?.let{exportWrites(it.writes)};emit(JSONObject().put("run",run).put("case",mode).put("kind","error").put("error","SYNTHETIC_CASE_FAILED"))}
                finally {done.countDown()}
            }
            try {assertTrue("SYNTHETIC_CASE_DEADLINE",done.await(18,TimeUnit.SECONDS));failure.get()?.let{throw it}}
            finally {thread.quitSafely();thread.join(3000);assertFalse("SYNTHETIC_OWNER_NOT_JOINED",thread.isAlive)}
        }
    }
}
