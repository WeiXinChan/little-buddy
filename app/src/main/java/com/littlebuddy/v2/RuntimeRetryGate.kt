package com.littlebuddy.v2

import java.util.concurrent.atomic.AtomicBoolean

/** Technical failure is not child safety content. Hold across lifecycle/help-return callbacks;
 * a deliberate parent exit or completed typed recovery-wake handoff restores startup. */
internal class RuntimeRetryGate {
    private val held = AtomicBoolean(false)
    private var stoppedAfterFailure = false
    @Synchronized fun activityStopped() { stoppedAfterFailure = held.get() }
    @Synchronized fun consumeReentry(eligible: Boolean, released: Boolean): Boolean {
        if (!stoppedAfterFailure || !eligible || !released) return false
        stoppedAfterFailure = false
        return held.compareAndSet(true, false)
    }
    val automaticAllowed get() = !held.get()
    @Synchronized fun technicalFailure(): Boolean {
        stoppedAfterFailure = false
        return held.compareAndSet(false, true)
    }
    fun recoverySucceeded(grant:RecoveryEpisode.RecoveryWakeGrant) { held.set(false) }
    fun explicitParentRetry() { held.set(false) }
}

/** Re-evaluated on the UI queue, never cached across owner->UI dispatch or IO. */
internal object CaptureFailureGate {
    /** Recheck on the destination queue; physical capture may legitimately predate logical transport. */
    fun deliver(expectedTransport:Long,expectedCapture:Long,post:(()->Unit)->Unit,
        currentTransport:()->Long,currentCapture:()->Long,permitted:()->Boolean,
        apply:()->Unit,retired:()->Unit) {
        post {if(current(expectedTransport,expectedCapture,currentTransport(),currentCapture(),permitted()))apply() else retired()}
    }
    fun current(expectedTransport:Long,expectedCapture:Long,currentTransport:Long,currentCapture:Long,permitted:Boolean)=
        expectedTransport==currentTransport && expectedCapture==currentCapture && permitted
}
