package com.littlebuddy.v2
import org.junit.Assert.*
import org.junit.Test

/** Only the platform TrackPort is virtual; Playback/pump and shared recording probe are production sources. */
class SyntheticPlaybackProbeTest {
    class Native:TrackPort {
        var written=0L;var position=0L;var playing=false;var released=false;var underflows=0;var starved=false
        override val head get()=position
        override fun write(pcm:ShortArray,offset:Int):Int {val n=minOf(pcm.size-offset,2400-(written-position).toInt());written+=n;if(n>0)starved=false;return n}
        fun advance(){if(playing){val n=minOf(48L,written-position);position+=n;if(n<48 && !starved){underflows++;starved=true}}}
        override fun play(){playing=true};override fun pause(){playing=false};override fun mute(){};override fun flush(){};override fun stop(){playing=false};override fun release(){released=true}
    }
    private fun run(mode:String):Pair<SyntheticPlaybackProbe.Result,Native> {
        var now=0L;val n=Native();val r=SyntheticPlaybackProbe.run(mode,{now},{now+=2;n.advance()},{n});return Pair(r,n)
    }
    @Test fun normalMatchesAllFramesAndReleases(){val(r,n)=run("normal");assertTrue(r.pcmMatches);assertEquals(24000,r.head);assertEquals(24000,r.ackHead);assertTrue(r.releaseConfirmed && n.released)}
    @Test fun forcedShortWritesAreRetriedWithoutLoss(){val(r,_)=run("short_write");assertTrue(r.pcmMatches);assertTrue(r.shortWrites>0);assertTrue(r.writes.any{it.offset>0});assertTrue(r.writes.all{it.accepted<=it.offered && it.offered<=it.requested})}
    @Test fun orderCorruptionCannotPassEvenWhenNativeHeadAndAckComplete(){val(r,_)=run("reordered_pcm");assertFalse(r.pcmMatches);assertEquals(9600,r.mismatchFirst);assertEquals(11520,r.mismatchLast);assertEquals(24000,r.head);assertEquals(24000,r.ackHead)}
    @Test fun missingFramesCannotPass(){val(r,_)=run("missing_frames");assertFalse(r.pcmMatches);assertEquals(23520,r.accepted);assertEquals(23520,r.head)}
    @Test fun interiorGapKeepsPcmButCreatesNativeUnderflow(){val(r,n)=run("interior_supply_gap");assertTrue(r.pcmMatches);assertEquals(300,r.injectedGapMs);assertTrue(n.underflows>0)}
    @Test fun naturalTailCanUnderflowWithoutPcmDamage(){val(r,n)=run("natural_tail");assertTrue(r.pcmMatches);assertTrue(r.endBoot-r.contentBoot>=250);assertTrue(n.underflows>0)}
    @Test fun referenceIsStableAndPacketBlocksDistinct(){val a=SyntheticPlaybackProbe.reference();assertEquals("8bb882fe49ec5ffec2cf6998f48b06332560b288c7b621a4c1cbf68fccc4faf5",SyntheticPlaybackProbe.digest(a));assertEquals(a.toList(),SyntheticPlaybackProbe.reference().toList());assertEquals(25,(0 until 25).map{SyntheticPlaybackProbe.digest(a.copyOfRange(it*960,(it+1)*960))}.toSet().size)}
}
