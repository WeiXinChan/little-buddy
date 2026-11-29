package com.littlebuddy.v2

/** One fresh recorder retry, only on the new idle transport created by accepted normal TTL.
 * Never authorizes PCM admission, network retry, or a different failure/capture/lifecycle. */
internal class ExpiryCaptureRestart {
    private var transport:Long?=null
    private var capture:Long?=null
    private var used=false
    @Synchronized fun arm(afterReleaseTransport:Long) {transport=afterReleaseTransport;capture=null;used=false}
    @Synchronized fun started(currentTransport:Long,currentCapture:Long) {
        if(transport==currentTransport && capture==null)capture=currentCapture
    }
    @Synchronized fun consume(currentTransport:Long,currentCapture:Long,reason:CaptureClockReason?,
        permitted:Boolean,idle:Boolean,released:Boolean):Boolean {
        if(transport!=currentTransport || capture!=currentCapture || used || !permitted || !idle || !released ||
            reason!=CaptureClockReason.STARTUP_NATIVE_CONTINUITY_EXHAUSTED)return false
        used=true;return true
    }
    @Synchronized fun cancel(){transport=null;capture=null;used=false}
}

/** One replacement per Activity lifetime, independent of idle transport renewal. */
internal class StaleCaptureRestart {
    private var consumed = false
    fun eligible(failure: CaptureClockFailure?, recorder: Long): Boolean {
        val context = failure?.context ?: return false
        val stamp = failure.evidence
        if (consumed || failure.reason != CaptureClockReason.TIMESTAMP_STALE ||
            context.capture != recorder || context.step != CaptureReadStep.POST_READ ||
            !context.allowed || context.cancelled || context.stopRequested || context.lastNativeReadCount <= 0 ||
            stamp.starting || stamp.stampNs <= 0 || stamp.reads <= 0 || stamp.maxAgeNs <= 0 ||
            stamp.conservativeAgeNs <= stamp.maxAgeNs) return false
        return when (context.timestampResult) {
            CaptureTimestampResult.UNAVAILABLE -> !stamp.stampReturned
            CaptureTimestampResult.SUCCESS -> stamp.stampReturned && stamp.deltaFrames == 0L && stamp.deltaNs == 0L
            else -> false
        }
    }

    fun consume(failure: CaptureClockFailure?, recorder: Long, current: Boolean, released: Boolean): Boolean {
        if (!current || !released || !eligible(failure, recorder)) return false
        consumed = true
        return true
    }
}
