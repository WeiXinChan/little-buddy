package com.littlebuddy.v2.parent

import java.util.concurrent.atomic.AtomicInteger
import com.littlebuddy.v2.CapturePredicate
import com.littlebuddy.v2.CaptureClockReason
import com.littlebuddy.v2.CaptureReadStep

/** Closed vocabulary only. No authentication data or exception text can enter this port.
 * Disabled by default. The diagnostic adapter must be nonblocking; all failures are isolated. */
internal object PinDiagnostic {
    enum class Stage { PROMPT, TAKE, APPROVE, RECEIPT, PAGE, TICK, SAVE, CONSUME, DERIVE, COMMIT, RESULT, RENDER, CONFIG, SOCKET_CREATE, SOCKET_OPTIONS, SOCKET_MAP, SOCKET_CONNECT, TLS, ERROR_CHAIN, ERROR_SITE, SSH, FORWARD, SOCKET, WSS, PROTOCOL, CAPTURE_CONSUMER, CAPTURE_NATIVE, CAPTURE_MODEL, CAPTURE_STARTUP, CAPTURE_READ, CAPTURE_CLOCK, CAPTURE_QUEUE, CAPTURE_KWS, CAPTURE_CLEANUP, HELP, TECHNICAL }
    enum class Reason { BEGIN, SUCCESS, REJECTED, ERROR, MISSING, EXPIRED, NO_FOCUS, CANCEL,
        INVALIDATED, TICK_OWNER_INVALID, SAVE_IN_PROGRESS, EARLY_REJECT, CHALLENGE_REJECT,
        PIN_MISMATCH, STALE_CALLBACK, UNOWNED, LOCKED, AUTHORIZED, COOLDOWN, QUARANTINED,
        SECURITY_ERROR, IO_ERROR, STATE_ERROR, OTHER_ERROR, TLS_HANDSHAKE, TLS_PEER, SSH_ERROR, TIMEOUT, ARGUMENT_ERROR, CONFIG_LOAD_FAILED, CONFIG_MIGRATION_FAILED, CONFIG_CHILD_MISSING, CONFIG_CONNECTION_MISSING, READY, SAVED_LOCAL, NO_CONFIG, HOLD, PARENT_RETRY, RETURN, NETWORK, CLOSED, PROTOCOL_FAILED, INCOMPATIBLE, CAPTURE_FAILED, RELEASE_FAILED, TLS_ERROR, AUTH_DENIED, HTTP_FAILED, CONNECT_FAILED, DNS_FAILED, SOCKET_ERROR, EOF_ERROR, INTERRUPTED_IO, SITE_MAP, SITE_CONNECT, SITE_OKHTTP_CONNECT, SITE_TLS, SITE_UNKNOWN, SITE_JAVA_SOCKET, SITE_CONSCRYPT, THREAD_INTERRUPTED, ARITHMETIC_ERROR, SITE_CAPTURE, SITE_CAPTURE_LEDGER, SITE_CAPTURE_PREFIX, SITE_CAPTURE_BRIDGE, SITE_CAPTURE_MODEL, SITE_HANDOFF, TARGET_UNRESOLVED, TARGET_HOST, TARGET_PORT, FORWARD_UNAVAILABLE }
    data class Scope(val activity:Long=0,val transport:Long=0,val capture:Long=0)
    enum class RuntimeStage { ACTIVITY_CREATE, ACTIVITY_RESUME, ACTIVITY_PAUSE, ACTIVITY_FOCUS_GAIN, ACTIVITY_FOCUS_LOSS, ACTIVITY_NEW_INTENT,
        EXPIRY_CAPTURE_RETRY, RECOVERY_LOCAL, RECOVERY_CONNECT, RECOVERY_BIND, RECOVERY_IMPORTED, RECOVERY_HOLD, SERVICE_CUE_BEGIN, SERVICE_CUE_HEAD, SERVICE_CUE_END, SERVICE_CUE_CANCEL,
        SOCKET_CLOSE, OUTPUT_CONTROL, INPUT_PROBE, ENDPOINT_DECISION, INPUT_DEADLINE, INPUT_WAIT_EXPIRED, RESUME_OFFER, RESUME_BEGIN, RESUME_ACCEPTED, RESUME_REJECTED, CAPTURE_BUFFER, CAPTURE_OPERATION, WAKE_ACCEPTED, SESSION_END, CLIENT_FAIL, CLIENT_CLOSE_BEGIN, CLIENT_CLOSE_END, TRANSPORT_RETIRE, CAPTURE_START, CAPTURE_CANCEL,
        CAPTURE_STOP_BEGIN, CAPTURE_STOP_END, CAPTURE_FAILURE, CAPTURE_RELEASE, WORKER_JOINED, FAILURE_UI_APPLY, FAILURE_UI_RETIRED }
    enum class CloseKind { ABSENT, NORMAL, GOING_AWAY, PROTOCOL, UNSUPPORTED, INVALID_DATA, POLICY, TOO_LARGE, EXTENSION, INTERNAL, RESTART, TRY_AGAIN, NO_STATUS, ABNORMAL, TLS, OTHER }
    enum class CloseCallback { CLOSING, CLOSED, FAILURE }
    enum class OutputCause { GENERIC, SPEECH_CANDIDATE, SERVER_UNKNOWN, SERVER_NEW_TURN, SERVER_STOP, SERVER_REVOKE, SERVER_NOISE, CAPTURE_STALE, INPUT_IDLE, INPUT_CAPACITY, INPUT_WAIT, SAFETY, CLIENT_CLOSE }
    fun closeKind(code:Int?):CloseKind=when(code) {
        null->CloseKind.ABSENT;1000->CloseKind.NORMAL;1001->CloseKind.GOING_AWAY;1002->CloseKind.PROTOCOL
        1003->CloseKind.UNSUPPORTED;1007->CloseKind.INVALID_DATA;1008->CloseKind.POLICY;1009->CloseKind.TOO_LARGE
        1010->CloseKind.EXTENSION;1011->CloseKind.INTERNAL;1012->CloseKind.RESTART;1013->CloseKind.TRY_AGAIN
        1005->CloseKind.NO_STATUS;1006->CloseKind.ABNORMAL;1015->CloseKind.TLS;else->CloseKind.OTHER
    }
    /** Closed enums/booleans/numeric scope only; never accept a close reason or intent string. */
    fun controlFields(e:RuntimeEvent):String = "close_present=${e.closePresent} close_kind=${e.closeKind.name} close_callback=${e.closeCallback.name} protocol_ready=${e.protocolReady} output_cause=${e.outputCause.name} control_epoch=${e.controlEpoch} control_revision=${e.controlRevision} control_seq=${e.controlSeq} binding_present=${e.bindingPresent} output_suspended=${e.outputSuspended}"
    enum class RetireCause { PAUSE, FOCUS_LOSS, DESTROY, PERMISSION_DENIED, MANAGEMENT_RETURN, MANAGEMENT_DEAD, SECURITY_REVOKED, EXIT_CAPTURE_FAILURE, SESSION_END, SESSION_EXPIRED, DURATION_LIMIT, INPUT_WAIT, TECHNICAL, LOCAL_HELP }
    enum class InputExpiryOrigin { NONE, PUMP, ENDPOINT, DECISION }
    enum class InputDecision { NONE, COMPLETE, INCOMPLETE, THINKING }
    enum class CapturePortKind { UNKNOWN, DIRECT, RECOVERY }
    enum class ConsumerState { UNKNOWN, DIRECT, LOCAL, CONNECTING, IMPORTING, LIVE, CANCELLED }
    enum class ConsumerReason { NONE, CANCELLED, PERMISSION, CLOCK_ORDER, CONNECT_DEADLINE, PCM_AGE, CONSUMER }
    enum class ResumePhase { NONE, PROBE, BOUND }
    enum class PumpStep { NONE, COMPATIBILITY, MANAGEMENT_DEADLINE, INPUT_RESPONSE_DEADLINE, PLAYER_TICK, ENDPOINT_TICK }
    enum class CaptureOperation { NONE, NATIVE_READ, TIMESTAMP, KWS, KWS_REARM, MODEL_INIT, CLEANUP, NATIVE_START }
    enum class FailSource { NONE, RECEIVE_PROTOCOL, PLAYBACK_PUMP, ROUTE, BACKPRESSURE, LIFECYCLE, MANAGEMENT, EXPIRED, INCOMPATIBLE, NETWORK, CLOSED, RELEASE, SERVER_TIMEOUT, SERVER_QUOTA, SERVER_VOICE, SERVER_SAFETY, SERVER_AUTH, SERVER_UNAVAILABLE, SERVER_UNKNOWN, INPUT_WAIT, OTHER }
    enum class WireKind { NONE, UNPARSED, SCOPE, OPEN, BOUND, AUDIO, DECISION, REVOKE, IMAGE, MANAGEMENT, FAILURE, SESSION_END, OTHER }
    enum class WirePoint { NONE, ENVELOPE, JSON_PARSE, DISPATCH, SCOPE_BIND, PLAYER_BIND, AUDIO_VALIDATE, AUDIO_ENQUEUE, UNKNOWN_EVENT }
    enum class HelpReason { CONTENT_BLOCKED, REVIEW_UNAVAILABLE }
    data class AcceptedHelp(val reason: HelpReason, val epoch: Long,
        val turn: Long, val revision: Long)
    data class RuntimeEvent(val stage:RuntimeStage,val scope:Scope,val source:FailSource=FailSource.NONE,
        val wire:WireKind=WireKind.NONE,val point:WirePoint=WirePoint.NONE,val cancelled:Boolean=false,
        val allowed:Boolean=false,val stopRequested:Boolean=false,val nativeReleased:Boolean=false,val workerJoined:Boolean=false,
        val operation:CaptureOperation=CaptureOperation.NONE,val currentTransport:Long=-1,val currentCapture:Long=-1,val restored:Boolean=false,val launcher:Boolean=false,val pump:PumpStep=PumpStep.NONE,
        val episode:Long=-1,val generation:Long=-1,val wakeBootMs:Long=-1,
        val operationNs:Long=-1,val wakeFrame:Long=-1,val readFrame:Long=-1,val wakeRelativeMs:Long=-1,val wakeLagMs:Long=-1,
        val requestedNativeFrames:Int=0,val actualNativeFrames:Int=0,val creditedNativeFrames:Int=0,
        val recoveryEligible:Boolean=false,val captureStage:Stage=Stage.CAPTURE_NATIVE,val capturePredicate:CapturePredicate=CapturePredicate.NONE,val clockReason:CaptureClockReason?=null,
        val uploadSamples:Int=0,val nativeReturnedSamples:Long=0,val nativeReadCalls:Long=0,
        val inputExpiryOrigin:InputExpiryOrigin=InputExpiryOrigin.NONE,val inputDecision:InputDecision=InputDecision.NONE,val inputProbeCount:Int=0,val inputDeadlineBootMs:Long=-1,val inputLastSpeechBootMs:Long=-1,val inputRevision:Long=-1,
        val resumePhase:ResumePhase=ResumePhase.NONE,val resumeDeadlineBootMs:Long=-1,val resumeHead:Long=-1,val resumeEpoch:Long=-1,val resumeRevision:Long=-1,
        val capturePort:CapturePortKind=CapturePortKind.UNKNOWN,val consumerState:ConsumerState=ConsumerState.UNKNOWN,
        val consumerReason:ConsumerReason=ConsumerReason.NONE,val errorKind:Reason=Reason.OTHER_ERROR,val errorSite:Reason=Reason.SITE_UNKNOWN,
        val ledgerReads:Long=-1,val prefixPosition:Long=-1,val lastReadCount:Int=-1,val positiveReads:Long=0,val zeroReads:Long=0,
        val inputSerial:Long=0,val sealedSerial:Long=0,val readStep:CaptureReadStep=CaptureReadStep.NONE, val closePresent:Boolean=false,val closeKind:CloseKind=CloseKind.ABSENT,val closeCallback:CloseCallback=CloseCallback.FAILURE,
        val protocolReady:Boolean=false,val outputCause:OutputCause=OutputCause.GENERIC,val controlEpoch:Long=-1,val controlRevision:Long=-1,val controlSeq:Long=-1,val bindingPresent:Boolean=false,val outputSuspended:Boolean=false,
        val acceptedHelp:AcceptedHelp?=null, val retireCause:RetireCause?=null, val technicalReason:Reason?=null)
    // Installed only by the private diagnostic adapter during an explicitly enabled test.
    @Volatile var inputWindowUntilNs = 0L
    @Volatile var inputSummary: ((String) -> Unit)? = null
    class InputWindow(private val scope: Scope, private val session: Int, private val clock: () -> Long = System::nanoTime) {
        private var next = 0L
        private var squares = 0L
        private var samples = 0L
        private var kws = 0L
        private var hits = 0
        private var vad = 0L
        private var speech = 0L
        fun decoded(count: Int, hit: Boolean) { kws += count; if (hit) hits++ }
        fun classified(count: Int, detected: Boolean) { vad += count; if (detected) speech += count }
        fun read(frame: ShortArray, count: Int, reads: Long, returned: Long) {
            for (i in 0 until count) { val n = frame[i].toLong(); squares += n*n }
            samples += count.coerceAtLeast(0)
            val now = clock()
            if (now < next) return
            val mean = squares / maxOf(1L, samples)
            val band = when { samples == 0L -> "NO_DATA"; squares == 0L -> "ZERO"
                mean < 32L*32 -> "LOW"; mean < 256L*256 -> "MID_LOW"
                mean < 2048L*2048 -> "MID"; else -> "HIGH" }
            inputSummary?.invoke("mono_ms=${now/1000000} stage=INPUT_WINDOW transport=${scope.transport} capture=${scope.capture} reads=$reads returned=$returned interval_samples=$samples rms_band=$band kws_frames=$kws hits=$hits vad_frames=$vad speech_frames=$speech session=$session")
            next = now + 5_000_000_000L
            squares = 0; samples = 0
        }
    }
    private val activitySequence=java.util.concurrent.atomic.AtomicLong()
    fun nextActivity()=activitySequence.incrementAndGet()
    @Volatile private var runtimeSink:((RuntimeEvent)->Unit)?=null
    fun installRuntime(value:((RuntimeEvent)->Unit)?) {runtimeSink=value}
    fun runtime(value:RuntimeEvent) {try{runtimeSink?.invoke(value)}catch(_:Throwable){}}
    fun failSource(code:String)=when(code) {
        "server_timeout"->FailSource.SERVER_TIMEOUT; "server_quota"->FailSource.SERVER_QUOTA
        "server_voice"->FailSource.SERVER_VOICE; "server_safety"->FailSource.SERVER_SAFETY
        "server_auth"->FailSource.SERVER_AUTH; "server_unavailable"->FailSource.SERVER_UNAVAILABLE
        "server_unknown"->FailSource.SERVER_UNKNOWN
        "input_wait_expired"->FailSource.INPUT_WAIT; "protocol"->FailSource.RECEIVE_PROTOCOL; "playback"->FailSource.PLAYBACK_PUMP
        "route"->FailSource.ROUTE; "backpressure"->FailSource.BACKPRESSURE; "lifecycle"->FailSource.LIFECYCLE
        "management"->FailSource.MANAGEMENT; "expired"->FailSource.EXPIRED; "incompatible"->FailSource.INCOMPATIBLE
        "network"->FailSource.NETWORK; "closed"->FailSource.CLOSED; "release"->FailSource.RELEASE
        else->FailSource.OTHER
    }
    fun wireKind(code:String)=when(code) {
        "scope"->WireKind.SCOPE;"open"->WireKind.OPEN;"bound"->WireKind.BOUND;"audio"->WireKind.AUDIO
        "decision","gate"->WireKind.DECISION;"revoke"->WireKind.REVOKE
        "image_begin","image_chunk","image_ready","image_display","image_hide","image_unavailable","reveal"->WireKind.IMAGE
        "management","management_state"->WireKind.MANAGEMENT;"failure"->WireKind.FAILURE;"session_end"->WireKind.SESSION_END
        else->WireKind.OTHER
    }
    fun runtimeCategory(error:Throwable)=when(error){
        is InterruptedException->Reason.THREAD_INTERRUPTED
        is ArithmeticException->Reason.ARITHMETIC_ERROR
        is IllegalArgumentException->Reason.ARGUMENT_ERROR
        is IllegalStateException->Reason.STATE_ERROR
        is SecurityException,is java.security.GeneralSecurityException->Reason.SECURITY_ERROR
        is java.io.IOException->Reason.IO_ERROR
        else->Reason.OTHER_ERROR
    }
    fun runtimeSite(error:Throwable):Reason {
        val name=error.stackTrace.firstOrNull{it.className.startsWith("com.littlebuddy.v2.")}?.className
        return when(name){
            "com.littlebuddy.v2.RecoveryHandoff","com.littlebuddy.v2.CaptureConsumerFailure"->Reason.SITE_HANDOFF
            "com.littlebuddy.v2.NativeReadLedger"->Reason.SITE_CAPTURE_LEDGER
            "com.littlebuddy.v2.CaptureBootstrap"->Reason.SITE_CAPTURE_PREFIX
            "com.littlebuddy.v2.CaptureClockBridge"->Reason.SITE_CAPTURE_BRIDGE
            "com.littlebuddy.v2.CaptureClockEnvelope"->Reason.SITE_CAPTURE_MODEL
            "com.littlebuddy.v2.Capture"->Reason.SITE_CAPTURE
            else->Reason.SITE_UNKNOWN
        }
    }
    private val sequence = AtomicInteger()
    @Volatile private var sink: ((Int, Long, Stage, Reason) -> Unit)? = null
    fun install(adapter: ((Int, Long, Stage, Reason) -> Unit)?) { sink = adapter }
    fun begin() { if (sink != null) { sequence.incrementAndGet(); event(Stage.PROMPT, Reason.BEGIN) } }
    fun beginRuntime() { if (sink != null) { sequence.incrementAndGet(); event(Stage.CONFIG, Reason.BEGIN) } }
    /** Closed exception categories and source-site enums only: never emit messages, dynamic class names, frames or response bodies. */
    fun runtimeError(stage: Stage, error: Throwable) {
        try {
        var item: Throwable? = error
        var reason = Reason.OTHER_ERROR
        repeat(4) {
            val e = item ?: return@repeat
            val category = when {
                e is javax.net.ssl.SSLPeerUnverifiedException -> Reason.TLS_PEER
                e is javax.net.ssl.SSLHandshakeException -> Reason.TLS_HANDSHAKE
                e is javax.net.ssl.SSLException -> Reason.TLS_ERROR
                e.javaClass.name == "com.jcraft.jsch.JSchException" -> Reason.SSH_ERROR
                e is java.net.SocketTimeoutException -> Reason.TIMEOUT
                e is java.net.ConnectException -> Reason.CONNECT_FAILED
                e is java.net.UnknownHostException -> Reason.DNS_FAILED
                e is java.net.ProtocolException -> Reason.PROTOCOL_FAILED
                e is java.security.GeneralSecurityException || e is SecurityException -> Reason.SECURITY_ERROR
                e is InterruptedException -> Reason.THREAD_INTERRUPTED
                e is ArithmeticException -> Reason.ARITHMETIC_ERROR
                e is IllegalStateException -> Reason.STATE_ERROR
                e is IllegalArgumentException -> Reason.ARGUMENT_ERROR
                e is java.net.SocketException -> Reason.SOCKET_ERROR
                e is java.io.EOFException -> Reason.EOF_ERROR
                e is java.io.InterruptedIOException -> Reason.INTERRUPTED_IO
                e is java.io.IOException -> Reason.IO_ERROR
                else -> Reason.OTHER_ERROR
            }
            if (reason == Reason.OTHER_ERROR || reason == Reason.IO_ERROR) reason = category
            event(Stage.ERROR_CHAIN, category)
            val site = e.stackTrace.firstOrNull { it.className.startsWith("com.littlebuddy.v2.") || it.className == "okhttp3.internal.connection.RealConnection" || it.className == "java.net.Socket" || it.className.startsWith("com.android.org.conscrypt.") }
            event(Stage.ERROR_SITE, when {
                site?.className == "com.littlebuddy.v2.transport.V2Forwarding" -> Reason.SITE_MAP
                site?.className == "com.littlebuddy.v2.transport.V2MappedSocket" -> Reason.SITE_CONNECT
                site?.className == "okhttp3.internal.connection.RealConnection" && site.methodName == "connectTls" -> Reason.SITE_TLS
                site?.className == "okhttp3.internal.connection.RealConnection" -> Reason.SITE_OKHTTP_CONNECT
                site?.className == "java.net.Socket" -> Reason.SITE_JAVA_SOCKET
                site?.className?.startsWith("com.android.org.conscrypt.") == true -> Reason.SITE_CONSCRYPT
                else -> runtimeSite(e)
            })
            item = e.cause?.takeIf { it !== e }
        }
        event(stage, reason)
        } catch (_: Throwable) { event(stage, Reason.OTHER_ERROR) }
    }

    fun event(stage: Stage, reason: Reason) {
        try { sink?.invoke(sequence.get(), System.nanoTime() / 1_000_000, stage, reason) }
        catch (_: Throwable) { /* Observability must never affect authorization. */ }
    }
    fun observe(stage: Stage, reason: () -> Reason) {
        try { if (sink != null) event(stage, reason()) } catch (_: Throwable) { }
    }
    fun error(stage: Stage, error: Exception) = event(stage, when (error) {
        is java.security.GeneralSecurityException -> Reason.SECURITY_ERROR
        is java.io.IOException -> Reason.IO_ERROR
        is IllegalStateException -> Reason.STATE_ERROR
        else -> Reason.OTHER_ERROR
    })
}

/** Closed scalar vocabulary; never accepts a binding, key, endpoint, token or exception text. */
internal object ConfigurationDiagnostic {
    enum class Stage { WORKER, STORE_PRESENCE, LEGACY_ALIAS, LEGACY_CERT, MARKER_READ, BINDING, MARKER_WRITE,
        ISOLATED_MARKER, ISOLATED_PRESENCE, ISOLATED_OPEN, ISOLATED_COMMIT_MARKER, DOMAIN_OPEN, STORE_READ, STORE_COMMIT, KEY_PRESENCE, KEY_LOAD, KEY_CREATE, PRESET, MIGRATION, CHILD_READ, COMPLETE }
    enum class Reason { BEGIN, SUCCESS, PRESENT, ABSENT, BUSY, QUARANTINED, UNCHANGED,
        REJECTED, EMPTY, NO_CONNECTION, LEGACY_UNREADABLE_ISOLATED, SECURITY, BAD_TAG, INVALID_KEY, IO, STATE, ARGUMENT, OTHER }
    data class Event(val attempt:Long,val stage:Stage,val reason:Reason)
    private val sequence=java.util.concurrent.atomic.AtomicLong()
    private val current=ThreadLocal<Long>()
    @Volatile private var sink:((Event)->Unit)?=null
    fun install(value:((Event)->Unit)?) { sink=value }
    fun event(stage:Stage,reason:Reason) { try { sink?.invoke(Event(current.get()?:0,stage,reason)) } catch(_:Throwable){} }
    fun <T> attempt(block:()->T):T {
        val previous=current.get();current.set(sequence.incrementAndGet())
        try{return block()}finally{if(previous==null)current.remove() else current.set(previous)}
    }
    fun category(error:Exception)=when(error) {
        is javax.crypto.AEADBadTagException -> Reason.BAD_TAG
        is java.security.InvalidKeyException, is java.security.UnrecoverableKeyException -> Reason.INVALID_KEY
        is java.security.GeneralSecurityException, is SecurityException -> Reason.SECURITY
        is java.io.IOException -> Reason.IO
        is IllegalStateException -> Reason.STATE
        is IllegalArgumentException -> Reason.ARGUMENT
        else -> Reason.OTHER
    }
    /** Persistence must retain the exact exception type (especially revoked final commits). */
    fun <T> observe(stage:Stage,block:()->T):T {
        event(stage,Reason.BEGIN)
        try{return block().also{event(stage,Reason.SUCCESS)}}
        catch(error:Exception){event(stage,category(error));throw error}
    }
    fun <T> step(stage:Stage,block:()->T):T {
        event(stage,Reason.BEGIN)
        try {return block().also{event(stage,Reason.SUCCESS)}}
        catch(error:ConfigurationFailure){throw error}
        catch(error:Exception){val reason=category(error);event(stage,reason);throw ConfigurationFailure(stage,reason)}
    }
}
internal class ConfigurationFailure(val stage:ConfigurationDiagnostic.Stage,val reason:ConfigurationDiagnostic.Reason):
    IllegalStateException("configuration stage failed")

/** Independent phase/terminal/operation reservations INSIDE the original256-row cap. */
internal class ConfigurationEventBudget(configurationOnly:Boolean) {
    private val general=AtomicInteger(if(configurationOnly)26 else 122)
    private val configuration=if(configurationOnly)AtomicInteger(96) else null
    private fun admit(counter:AtomicInteger)=counter.getAndUpdate { if(it>0)it-1 else 0 }>0
    private val failure=AtomicInteger(2)
    private val help=AtomicInteger(4)
    private val stopStages=setOf(PinDiagnostic.RuntimeStage.CLIENT_FAIL,PinDiagnostic.RuntimeStage.INPUT_DEADLINE,
        PinDiagnostic.RuntimeStage.CLIENT_CLOSE_BEGIN)
    private val stopScopes=mutableSetOf<PinDiagnostic.Scope>()
    // One first-stop opportunity per bound tuple, capped for the lifetime of this budget.
    @Synchronized private fun firstStop(scope:PinDiagnostic.Scope):Boolean =
        scope.activity>0 && scope.transport>=0 && scope.capture>0 && stopScopes.size<8 && stopScopes.add(scope)
    private val retireGenerations = mutableSetOf<Pair<Long, Long>>()
    @Synchronized fun admitRetire(event:PinDiagnostic.RuntimeEvent):Boolean {
        val scope = event.scope
        return event.stage == PinDiagnostic.RuntimeStage.TRANSPORT_RETIRE && event.retireCause != null &&
            scope.activity > 0 && scope.transport >= 0 && scope.capture >= 0 &&
            retireGenerations.size < 8 && retireGenerations.add(scope.activity to scope.transport)
    }
    fun stopEvent(event:PinDiagnostic.RuntimeEvent):Boolean {
        return if(event.stage==PinDiagnostic.RuntimeStage.CLIENT_FAIL &&
            event.source==PinDiagnostic.FailSource.SERVER_SAFETY && event.acceptedHelp!=null) admit(help)
        else if (event.stage in stopStages && firstStop(event.scope)) true
        else general()
    }
    private val control=AtomicInteger(16)
    fun control()=admit(control)
    fun failure()=admit(failure)
    private val critical=AtomicInteger(16)
    private val operation=AtomicInteger(32)
    private val phase=AtomicInteger(48)
    fun critical()=admit(critical)
    fun operation()=admit(operation)
    fun phase()=admit(phase)
    fun general()=admit(general)
    fun configuration()=admit(configuration?:general)
}
