package com.littlebuddy.v2

import com.littlebuddy.v2.parent.PinDiagnostic
import android.os.Handler
import android.os.SystemClock
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One audio-handler owner. No body logging, file cache, retry or V1 configuration. */
internal class VoiceClient(private val handler: Handler, private val status: (String) -> Unit,
                           private val hideImage: () -> Unit, private val reveal: (String, Int) -> Unit,
                           private val failed: () -> Unit = {}, waits: Waits = Waits(),
                           private val observed: (PlaybackAck) -> Unit = {},
                           private val completed: (Long, Int) -> Unit = { _, _ -> },
                           private val allowAck: (PlaybackAck) -> Boolean = { true },
                           private var playbackSettings: com.littlebuddy.v2.parent.ParentPlaybackSettings = com.littlebuddy.v2.parent.ParentPlaybackSettings(),
                           private val localHelp: (LocalHelpReason) -> Unit = {},
                           private val management: (ManagementEntry) -> Unit = {},
                           private val permitted: () -> Boolean = { true },
                           private var images: ImagePort? = null,
                           private val managed: (ManagementState.Phase) -> Unit = {},
                           private val sessionEnded: () -> Unit = {},
                           private val requiredContract: String? = null,
                           private val ready: () -> Unit = {},
                           private var http: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false)
                               .followRedirects(false).followSslRedirects(false).proxy(java.net.Proxy.NO_PROXY)
                               .connectTimeout(4, TimeUnit.SECONDS).build(),
                           private var closeTransport: () -> Unit = {},
                           private val diagnosticScope:PinDiagnostic.Scope=PinDiagnostic.Scope(),
                           private val actualOutput: (Boolean)->Unit = {},
                           private val clarification: (String)->ShortArray = { error("clarification asset unavailable") },
                           private val outputSlot:OutputSlot?=null,
                           private val failureClassified:(ServerFailure?)->Unit={},
                           private val captureImport:Boolean=false,
                           private val transportRetired:(TransportRetirement)->Unit={},
                           private val freshTransport:(()->VoiceTransport)?=null,
                           private val inputWaitRetired:(InputWaitRetirement)->Unit={}) {
    private var importingCapture=captureImport
    private var importWakeBoot:Long?=null
    fun beginCaptureImport(wakeBoot:Long){check(importingCapture && active && compatible && permitted());importWakeBoot=wakeBoot}
    fun endCaptureImport(){check(importingCapture && active && permitted());checkImportDeadline();importingCapture=false}
    private fun checkImportDeadline(){importWakeBoot?.let{check(SystemClock.elapsedRealtime()<it+15000)}}
    fun nativeProof() = player.nativeProof()
    private var controlQuarantined=false
    var endedByExpiry=false;private set
    val idleForCaptureRestart get()=active && compatible && !isAwake && !childBlocked && !managementPending &&
        managementState.mediaAllowed && !outputBusy && !player.suspended && player.binding==null && !quarantined && permitted()
    fun retireStaleInput(): Boolean {
        if (!active || !compatible || !permitted() || endedByExpiry || quarantined || importingCapture ||
            childBlocked || managementPending || !managementState.mediaAllowed || continuation.waiting ||
            rejectedWriteDeadline != null || !cancelClarification()) return false
        val serial = inputSerial
        interrupt(diagnosticCause=PinDiagnostic.OutputCause.CAPTURE_STALE)
        if (!active || inputSerial == serial) return false
        gate.managementWaiting(gate.revision)
        isAwake = false
        idleSerial++
        dropUntilQuiet = false
        status("compatibility")
        return true
    }
    fun staleRecorderReady() { if (idleForCaptureRestart) status("wake") }
    private var trustedServiceFailure=false
    private var lastEndpointScope:ManagementScope?=null
    private var inboundInputScope:ManagementScope?=null
    private var inboundInputKind=PinDiagnostic.InputExpiryOrigin.NONE
    private var waitRetirement:InputWaitRetirement?=null
    private var transportRetirement:TransportRetirement?=null
    private val continuation=OriginalContinuation(SystemClock::elapsedRealtime)
    private var resumeFrame:JSONObject?=null
    private var resumeAuthority:TransportRetirement?=null
    private var resumeScope:ManagementScope?=null
    private var continuedDeadline:Long?=null
    private var connectAddress:String?=null
    private var connectCredential:String?=null
    private fun beginContinuation(authority:TransportRetirement):Boolean {
        if(!mayRetireTransport() || !isAwake || player.suspended || localTicket!=null)return false
        if(!continuation.canBegin(serverScope,player.binding))return false
        val frozen=try{if(player.binding==null)0L else player.freezeContinuationHead()}catch(_:Exception){player.stop();fail("release");return true}
        val frame=continuation.begin(serverScope,player.binding,frozen)
        val stopped=player.stop(TrackEndReason.RECONNECT)
        if(!stopped.stopped || !stopped.released){continuation.clear();fail("release");return true}
        if(frame==null)return false // Unacknowledged physical progress cannot be guessed.
        resumeAuthority=authority;resumeScope=serverScope
        resumeEvent(PinDiagnostic.RuntimeStage.RESUME_BEGIN,head=frozen)
        images?.clear()
        handler.removeCallbacks(heartbeat)
        if(!retireTransport()){continuation.clear();fail("release");return true}
        if(!mayRetireTransport() || SystemClock.elapsedRealtime()>=continuation.deadline){resumeFailed("network");return true}
        try {
            val next=freshTransport?.invoke() ?: VoiceTransport(http.newBuilder().connectionPool(okhttp3.ConnectionPool()).build(),{})
            http=next.http;closeTransport=next.close
            if(!mayRetireTransport() || SystemClock.elapsedRealtime()>=continuation.deadline){resumeFailed("expired");return true}
            resumeFrame=frame
            openSocket(checkNotNull(connectAddress),checkNotNull(connectCredential),true)
        } catch(error:Exception){resumeFailed("network",TransportRetirement.transientIo(error))}
        return true
    }
    private fun resumeFailed(code:String,allowWake:Boolean=true) {
        val authority=resumeAuthority?.takeIf{allowWake && mayRetireTransport() && resumeScope==serverScope}
        resumeEvent(PinDiagnostic.RuntimeStage.RESUME_REJECTED)
        continuation.clear();resumeFrame=null;resumeAuthority=null;resumeScope=null;continuedDeadline=null
        fail(code,retired=authority)
    }
    private fun finishInputExpiry(error:InputResponseExpired,origin:PinDiagnostic.InputExpiryOrigin) {
        val scope=lastEndpointScope
        waitRetirement=InputWaitRetirement.admit(error,gate.revision,
            scope!=null && scope.epoch==epoch && scope.revision==gate.revision && serverScope?.let{it.session==scope.session && it.turn==scope.turn}==true,
            mayRetireTransport() && isAwake,player.binding!=null && !player.suspended && responseRevision==gate.revision)
        waitEvent(PinDiagnostic.RuntimeStage.INPUT_DEADLINE,origin)
        if(waitRetirement!=null){waitEvent(PinDiagnostic.RuntimeStage.INPUT_WAIT_EXPIRED,origin);fail("input_wait_expired",PinDiagnostic.PumpStep.INPUT_RESPONSE_DEADLINE)}
        else fail("playback",PinDiagnostic.PumpStep.INPUT_RESPONSE_DEADLINE)
    }
    private fun waitEvent(stage:PinDiagnostic.RuntimeStage,origin:PinDiagnostic.InputExpiryOrigin=PinDiagnostic.InputExpiryOrigin.NONE) {
        val decision=when(gate.lastDecision){Completion.COMPLETE->PinDiagnostic.InputDecision.COMPLETE;Completion.INCOMPLETE->PinDiagnostic.InputDecision.INCOMPLETE;Completion.THINKING->PinDiagnostic.InputDecision.THINKING;null->PinDiagnostic.InputDecision.NONE}
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(stage,stopScope,inputDecision=decision,inputExpiryOrigin=origin,inputProbeCount=gate.probeCount,
            inputDeadlineBootMs=gate.responseDeadline,inputLastSpeechBootMs=gate.capturedLastSpeechBootMs,inputRevision=gate.revision))
    }
    private fun resumeEvent(stage:PinDiagnostic.RuntimeStage,deadline:Long=continuation.deadline,head:Long=player.nativeProof().observedHead,phase:String?=continuation.phase) {
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(stage,diagnosticScope,resumeDeadlineBootMs=deadline,resumeHead=head,resumePhase=when(phase){"probe"->PinDiagnostic.ResumePhase.PROBE;"bound"->PinDiagnostic.ResumePhase.BOUND;else->PinDiagnostic.ResumePhase.NONE},
            resumeEpoch=epoch,resumeRevision=gate.revision))
    }
    private fun mayRetireTransport()=active && compatible && requiredContract!=null && permitted() &&
        !childBlocked && !managementPending && managementState.mediaAllowed && !quarantined
    private var serverScope:ManagementScope?=null
    private var deliveringSafety=false // handler-owned: an accepted safety event must still show text if stop fails
    val quarantined get() = player.quarantined || controlQuarantined
    private val childVolume=ChildVolume(playbackSettings.volume)
    private val managementState = ManagementState(SystemClock::elapsedRealtime)
    @Volatile private var childBlocked = false
    private var managementPending = false
    private var stopScope=diagnosticScope
    fun bindDiagnosticCapture(capture:Long) { stopScope=diagnosticScope.copy(capture=capture) }
    private var socket: WebSocket? = null
    // Owner-thread only. A rejected write carries no close code or retry authority.
    private var rejectedWriteDeadline: Long? = null
    private var epoch = 0L
    private var sequence = 0L
    private var active = false
    private var wirePoint=PinDiagnostic.WirePoint.NONE
    private var wireKind=PinDiagnostic.WireKind.NONE
    private var compatible = requiredContract == null
    private var compatibilityDeadline=0L
    @Volatile var isAwake = false; private set
    @Volatile var idleSerial = 0L; private set
    private var sentInputSamples=0 // socket owner only; independent of Capture upload staging
    private var dropUntilQuiet=false
    @Volatile var inputSerial = 0L; private set
    private var outputBusy = false
    private var responseRevision = -1L
    private var nativeTrackSequence=0L
    private var localSequence=0L
    private var localTicket:Long?=null
    private var clarificationStopReceipt: Long? = null
    private fun cancelClarification():Boolean {
        if(localTicket==null)return true
        localTicket=null
        val proof=player.stop()
        outputBusy=false
        if(!proof.stopped || !proof.released){fail("release");return false}
        return true
    }
    private fun clarifyLocally(deadline:Long,expectedEpoch:Long,version:Long,prompt:String) {
        val ticket=++localSequence
        val capturedSpeech=gate.capturedLastSpeechBootMs
        fun current()=isAwake && active && compatible && !childBlocked && permitted() && !quarantined &&
            managementState.mediaAllowed && epoch==expectedEpoch && gate.revision==version && localTicket==ticket
        if(!isAwake || !active || childBlocked || !permitted() || quarantined || !managementState.mediaAllowed ||
            epoch!=expectedEpoch || gate.revision!=version)return
        check(SystemClock.elapsedRealtime()<deadline)
        val pcm=clarification(prompt)
        try {
            check(SystemClock.elapsedRealtime()<deadline) // original admission; loading cannot renew it
            if(!isAwake || !active || childBlocked || !permitted() || quarantined || !managementState.mediaAllowed ||
                epoch!=expectedEpoch || gate.revision!=version)return
            localTicket=ticket;clarificationStopReceipt=ticket;outputBusy=true
            player.clarify(ticket,pcm,
                onHead={if(current())phase(ClientPhase.LOCAL_CLARIFY_HEAD)},
                onFinished={if(current()){
                    phase(ClientPhase.LOCAL_CLARIFY_END);localTicket=null;outputBusy=false;status("listening")
                }},
                onCancelled={
                    if(active && permitted() && !childBlocked && epoch==expectedEpoch)
                        phases?.event(ClientPhase.LOCAL_CLARIFY_CANCEL,expectedEpoch,version,capturedSpeech)
                    if(localTicket==ticket){localTicket=null;outputBusy=false}
                },allowed={current()})
            check(SystemClock.elapsedRealtime()<deadline) // native construction must also fit original admission
            if(!current()){cancelClarification();return}
            phase(ClientPhase.LOCAL_CLARIFY_BEGIN)
        } finally {if(localTicket!=ticket)pcm.fill(0)}
    }
    private val phases=if(ClientPhasePort.enabled())ClientPhases(diagnosticScope,SystemClock::elapsedRealtime) else null
    private val gate: InputGate = InputGate(waits, SystemClock::elapsedRealtime,
        { version -> lastEndpointScope=null;continuation.clear();continuedDeadline=null;phases?.clear();entryGate.clear(); childVolume.clear(); images?.inputChanged(); send("advance", "revision" to version); candidate();status("listening") },
        { version -> val seq=sequence;if(send("probe", "revision" to version)){phase(ClientPhase.PROBE_SENT,version,seq=seq);waitEvent(PinDiagnostic.RuntimeStage.INPUT_PROBE)} },
        { version -> val seq=sequence;if(send("seal", "revision" to version)){phase(ClientPhase.SEAL_SENT,version,seq=seq); sentInputSamples=0; inputSerial++} ; outputBusy = true;status("thinking") },
        { send("wake_solo", "age_ms" to (15000L - (gateDeadline() - SystemClock.elapsedRealtime()))); outputBusy = true;status("thinking") },
        { send("thinking_prompt", "revision" to gateVersion()); status("waiting_thinking") },
        { isAwake = false; idleSerial++; interrupt(diagnosticCause=PinDiagnostic.OutputCause.INPUT_IDLE); status("wake") })
    private fun controlReceipt(cause:PinDiagnostic.OutputCause) {
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.OUTPUT_CONTROL,stopScope,
            outputCause=cause,controlEpoch=epoch,controlRevision=gate.revision,controlSeq=sequence,
            protocolReady=compatible,bindingPresent=player.binding!=null,outputSuspended=player.suspended))
    }
    private fun closeReceipt(code:Int?,callback:PinDiagnostic.CloseCallback) {
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.SOCKET_CLOSE,stopScope,
            closePresent=code!=null,closeKind=PinDiagnostic.closeKind(code),closeCallback=callback,
            protocolReady=compatible,controlEpoch=epoch,controlRevision=gate.revision,controlSeq=sequence))
    }
    private fun gateDeadline(): Long = gate.responseDeadline
    private fun gateVersion(): Long = gate.revision
    private fun inputEyeStatus()=gate.endpointCompletion?.eyeStatus() ?: "listening"
    private val helpScope = LocalHelpScope()
    private val entryGate=ManagementEntryGate(SystemClock::elapsedRealtime)
    private var ackIdentity: JSONObject? = null
    private var ackSequence = 0L
    private var playerName: String? = null
    private val player = Playback({ createTrack() },
        SystemClock::elapsedRealtime) { ack ->
        continuation.heard(ack)
        observed(ack)
        if (ack.completed && responseRevision == gate.revision && ack.binding.epoch == epoch) gate.effectivePlayed()
        if (!allowAck(ack)) return@Playback
        val identity = ackIdentity ?: return@Playback
        val copy = JSONObject(identity.toString()).put("sequence", ackSequence++)
        val sent = send("ack", "identity" to copy, "player" to ack.binding.player,
             "stream" to ack.binding.stream, "segment" to ack.segment, "head" to ack.head)
        if (sent) recordImageAck(ack)
    }.also { it.observeOutput(::outputObserved) }
    private fun phase(kind:ClientPhase,version:Long=gateVersion(),seq:Long=-1,receivedBoot:Long=-1,accepted:Boolean=true) {
        try {if(phases!=null && active && !childBlocked && permitted())
            phases.event(kind,epoch,gate.revision,gate.capturedLastSpeechBootMs,version,seq,receivedBoot,accepted)
        }catch(_:Throwable){}
    }
    @Volatile var renderReference: RenderedEcho? = null
        private set
    private fun createTrack():TrackPort {
        val nativeTicket=++nativeTrackSequence
        val key=phases?.bindingKey ?: ClientPhases.Key(epoch,gate.revision,-1)
        val capturedSpeech=gate.capturedLastSpeechBootMs
        val render=RenderedEcho()
        renderReference=render
        fun create(route:()->Unit):TrackPort=AndroidTrack(handler,com.littlebuddy.v2.parent.ParentPlaybackSettings(childVolume.value,playbackSettings.rate,playbackSettings.durationSeconds),
            phase=if(phases==null)null else {metric->phases.trackOwned(key,metric,capturedSpeech)},phaseAlive={ClientPhasePort.enabled()},render=render) {
            // Android may already have queued the listener when release removes it.
            if(active && nativeTicket==nativeTrackSequence && (player.binding!=null || player.localActive))route()
        }
        return outputSlot?.acquire(OutputSlot.Purpose.NORMAL,{route->create(route)},{if(active)fail("route")}) ?: create {if(active)fail("route")}
    }
    private fun outputObserved(playing:Boolean) {
        val actual=playing && permitted() && !childBlocked
        try{if(actual && localTicket==null && active && responseRevision==gate.revision)player.binding?.let {
            phases?.firstHead(it.epoch,gate.revision,it.stream,gate.capturedLastSpeechBootMs)
        }}catch(_:Throwable){}
        actualOutput(actual)
    }
    private val pump = object : Runnable {
        override fun run() {
            if (!active) return
            if (!permitted()) { fail("lifecycle"); return }
            val deadline = rejectedWriteDeadline
            if (deadline != null && SystemClock.elapsedRealtime() >= deadline) {
                fail("network")
                return
            }
            var step=PinDiagnostic.PumpStep.COMPATIBILITY
            try {
                if(continuation.waiting) {
                    if(SystemClock.elapsedRealtime()>=continuation.deadline){resumeFailed("expired");return}
                    handler.postDelayed(this,10);return
                }
                continuedDeadline?.let{check(SystemClock.elapsedRealtime()<it)}
                if (!compatible) check(SystemClock.elapsedRealtime()<compatibilityDeadline)
                step=PinDiagnostic.PumpStep.MANAGEMENT_DEADLINE; managementState.checkDeadline()
                if (compatible && !childBlocked) {
                    step=PinDiagnostic.PumpStep.INPUT_RESPONSE_DEADLINE;gate.checkResponseDeadline();if(importingCapture)checkImportDeadline()
                    step=PinDiagnostic.PumpStep.PLAYER_TICK;player.tick()
                    step=PinDiagnostic.PumpStep.ENDPOINT_TICK;if(!importingCapture)gate.tick(outputBusy)
                }
            } catch (error: Exception) {
                if(error is InputResponseExpired){finishInputExpiry(error,PinDiagnostic.InputExpiryOrigin.PUMP);return}
                fail("playback",step); return
            }
            handler.postDelayed(this, 10)
        }
    }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!active) return
            send("heartbeat")
            handler.postDelayed(this, 5000)
        }
    }

    fun connect(address: String, token: String) {
        check(!active && !player.quarantined && permitted())
        require(address.startsWith("wss://") && address.endsWith("/v2/voice") &&
                !address.contains('@') && !address.contains('?') && !address.contains('#'))
        require(token.matches(Regex("[a-zA-Z0-9]{32,256}")))
        PinDiagnostic.event(PinDiagnostic.Stage.WSS,PinDiagnostic.Reason.BEGIN)
        active = true;endedByExpiry=false;transportRetirement=null;continuation.reset();continuedDeadline=null
        connectAddress=address;connectCredential=token
        epoch = 0; sequence = 0; helpScope.clear(); serverScope=null
        openSocket(address,token,false)
    }
    private fun openSocket(address:String,token:String,resuming:Boolean) {
        val request = Request.Builder().url(address).header("Authorization", "Bearer $token").header("X-R11",if(resuming)"resume2" else "offer2").build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { handler.post {
                if (socket !== webSocket || !active) return@post
                PinDiagnostic.event(PinDiagnostic.Stage.WSS,PinDiagnostic.Reason.SUCCESS)
                if(resuming) {
                    if(!continuation.waiting || !permitted() || SystemClock.elapsedRealtime()>=continuation.deadline){resumeFailed("network");return@post}
                    val frame=checkNotNull(resumeFrame);resumeFrame=null
                    if(!webSocket.send(frame.toString()))resumeFailed("network")
                    return@post
                }
                if (requiredContract!=null) {
                    compatible=false; compatibilityDeadline=SystemClock.elapsedRealtime()+4000
                    send("scope"); status("compatibility")
                } else { compatible=true; status("wake"); ready() }
                pump.run(); heartbeat.run()
            } }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val receivedBoot=if(phases!=null)SystemClock.elapsedRealtime() else -1L
                handler.post {
                if (socket !== webSocket || !active) return@post
                try { receive(text,receivedBoot) } catch (error: Exception) {
                    if(error is InputResponseExpired && inboundInputScope?.revision==gate.revision && inboundInputScope?.epoch==epoch)
                        finishInputExpiry(error,inboundInputKind)
                    else {PinDiagnostic.runtimeError(PinDiagnostic.Stage.PROTOCOL,error);fail("protocol")}
                }
            } }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handler.post { if (socket === webSocket && active) {
                    closeReceipt(null,PinDiagnostic.CloseCallback.FAILURE)
                    PinDiagnostic.runtimeError(PinDiagnostic.Stage.WSS,t)
                    if(response?.code==401 || response?.code==403)
                        PinDiagnostic.event(PinDiagnostic.Stage.WSS,PinDiagnostic.Reason.AUTH_DENIED)
                    else if(response!=null && response.code>=400)
                        PinDiagnostic.event(PinDiagnostic.Stage.WSS,PinDiagnostic.Reason.HTTP_FAILED)
                    val authority=TransportRetirement.admit(webSocket,socket,active && compatible && requiredContract!=null,mayRetireTransport(),error=t,httpResponse=response!=null)
                    if(continuation.waiting){resumeFailed("network",authority!=null);return@post}
                    if(authority!=null && beginContinuation(authority))return@post
                    transportRetirement=authority
                    fail("network")
                } }
            }
            override fun onClosing(webSocket:WebSocket,code:Int,reason:String) {
                handler.post { if(socket===webSocket && active) {
                    closeReceipt(code,PinDiagnostic.CloseCallback.CLOSING)
                    if(continuation.waiting){resumeFailed("closed",false);return@post}
                    transportRetirement=TransportRetirement.admit(webSocket,socket,active && compatible && requiredContract!=null,mayRetireTransport(),closeCode=code)
                    fail("closed")
                } }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handler.post { if (socket === webSocket && active) {
                    closeReceipt(code,PinDiagnostic.CloseCallback.CLOSED)
                    if(continuation.waiting){resumeFailed("closed",false);return@post}
                    transportRetirement=TransportRetirement.admit(webSocket,socket,active && compatible && requiredContract!=null,mayRetireTransport(),closeCode=code)
                    fail("closed")
                } }
            }
        })
    }
    private fun send(kind: String, vararg values: Pair<String, Any>): Boolean {
        if (!active || !permitted() || rejectedWriteDeadline != null || continuation.waiting || (kind=="probe" && continuation.followingRevision==gate.revision)) return false
        val message = JSONObject().put("v", 2).put("type", kind).put("epoch", epoch).put("seq", sequence++)
        values.forEach { message.put(it.first, it.second) }
        val current = socket ?: return false
        continuation.sent(kind)
        if (current.queueSize() > 64000) { fail("backpressure"); return false }
        if (!current.send(message.toString())) {
            // onFailure/onClosing classifies this socket. No retransmission of this frame.
            rejectedWriteDeadline = SystemClock.elapsedRealtime() + 4000
            return false
        }
        return true
    }
    private fun receive(text: String,receivedBoot:Long=-1) {
        inboundInputScope=null;inboundInputKind=PinDiagnostic.InputExpiryOrigin.NONE
        if (!permitted()) { close(); return }
        wirePoint=PinDiagnostic.WirePoint.ENVELOPE;wireKind=PinDiagnostic.WireKind.UNPARSED
        require(text.length <= 16000 && text.toByteArray(Charsets.UTF_8).size <= 16000)
        wirePoint=PinDiagnostic.WirePoint.JSON_PARSE
        val event = JSONObject(text)
        wirePoint=PinDiagnostic.WirePoint.ENVELOPE
        require(event.getInt("v") == 2)
        if (event.getLong("epoch") != epoch) return
        if(continuation.waiting) {
            if(event.optString("type")=="resumed") {
                val resumed=continuation.accepted(event,sequence,ackSequence)
                check(mayRetireTransport() && serverScope==resumeScope && resumed.revision==gate.revision)
                sequence=resumed.nextSequence;ackSequence=resumed.nextAck
                try{resumed.binding?.let{player.bind(it,resumed.head)}}catch(_:Exception){fail("release");return}
                continuedDeadline=resumed.deadline;resumeAuthority=null;resumeScope=null
                resumeEvent(PinDiagnostic.RuntimeStage.RESUME_ACCEPTED,resumed.deadline,resumed.head,resumed.phase)
                heartbeat.run()
            } else if(event.optString("type")=="failure")resumeFailed("protocol",false)
            else fail("protocol")
            return
        }
        val kind=event.getString("type");wireKind=PinDiagnostic.wireKind(kind);wirePoint=PinDiagnostic.WirePoint.DISPATCH
        if(kind in setOf("endpoint","decision")) {
            if(event.getLong("revision")!=gate.revision)return
            val known=serverScope
            if(known!=null) {
                if((event.has("session") && event.getString("session")!=known.session) || (event.has("turn") && event.getLong("turn")!=known.turn))return
                inboundInputScope=known.copy(epoch=epoch,revision=gate.revision)
                inboundInputKind=if(kind=="endpoint")PinDiagnostic.InputExpiryOrigin.ENDPOINT else PinDiagnostic.InputExpiryOrigin.DECISION
            }
        }
        if (childBlocked && kind !in setOf("scope", "management_state", "revoke", "failure")) return
        if (!compatible && kind!="scope") { if (kind=="failure") fail("incompatible"); return }
        when (kind) {
            "scope" -> {
                wirePoint=PinDiagnostic.WirePoint.SCOPE_BIND
                if (!compatible) {
                    if (event.getLong("epoch")!=epoch || event.getLong("revision")!=gate.revision ||
                        !ReleaseCompatibility.accepts(event.getInt("v"),event.optString("protocol_contract", ""),
                            event.optInt("management_v",-1),event.optString("session",""),event.optLong("turn",-1),
                            event.getLong("epoch"),event.optLong("revision",-1),event.optString("state","")) ||
                        event.optString("protocol_contract","")!=requiredContract) { fail("incompatible"); return }
                    bindNormalScope(managementScope(event)); compatible=true; PinDiagnostic.event(PinDiagnostic.Stage.PROTOCOL,PinDiagnostic.Reason.READY); status("wake"); ready(); return
                }
                if (!managementPending) {
                    if (event.getLong("revision")==gate.revision && ReleaseCompatibility.accepts(event.getInt("v"),
                        event.optString("protocol_contract",""),event.optInt("management_v",-1),event.optString("session",""),
                        event.optLong("turn",-1),epoch,event.optLong("revision",-1),event.optString("state","")))
                        bindNormalScope(managementScope(event))
                    return
                }
                if (event.getInt("management_v") != 1 ||
                    event.getString("state") !in setOf("active", "waiting_wake")) return
                val request = managementState.scoped(managementScope(event)) ?: return
                moveManagementEpoch(request.scope)
                send("management_pause", "session" to request.scope.session, "turn" to request.scope.turn,
                    "revision" to request.scope.revision)
            }
            "management_state" -> {
                if (event.getInt("management_v") != 1) return
                val scope=managementScope(event)
                when (event.getString("state")) {
                    "expired" -> fail("expired")
                    "paused" -> if (managementState.paused(scope,event.getString("pause"))) {
                        managementPending=false; managed(ManagementState.Phase.PAUSED)
                    }
                    "waiting_wake" -> if (event.has("pause") && event.isNull("pause") && managementState.waiting(scope)) {
                        sentInputSamples=0;dropUntilQuiet=false
                        managementPending=false; isAwake=false; idleSerial++
                        managed(ManagementState.Phase.WAITING_WAKE)
                    }
                }
            }
            "r11_pending" -> {
                if(event.getLong("revision")!=gate.revision || !gate.awaitingResponse || !isAwake || !mayRetireTransport())return
                val scope=managementScope(event);bindNormalScope(scope)
                continuation.checkpoint(event,scope,null,gateDeadline(),gate.capturedLastSpeechBootMs)
                resumeEvent(PinDiagnostic.RuntimeStage.RESUME_OFFER)
            }
            "endpoint" -> {
                if(event.has("r11_ticket"))continuation.discardOffer() // No ambiguous seal replay from an endpoint receipt.
                val completion=Completion.valueOf(event.getString("completion").uppercase())
                val version=event.getLong("revision")
                var accepted=false
                try{accepted=gate.decision(version,completion)}finally{
                    phase(ClientPhase.ENDPOINT_RECEIVED,version,receivedBoot=receivedBoot,accepted=accepted)
                }
                if(accepted){
                    lastEndpointScope=inboundInputScope
                    waitEvent(PinDiagnostic.RuntimeStage.ENDPOINT_DECISION);status(completion.eyeStatus())
                }
            }
            "open" -> {
                if (event.getLong("revision") != gate.revision) {phase(ClientPhase.OPEN_RECEIVED,event.getLong("revision"),receivedBoot=receivedBoot,accepted=false);return}
                if (event.has("session") && event.has("turn")) {
                    bindNormalScope(managementScope(event))
                }
                if(!cancelClarification())return
                outputBusy = true
                responseRevision = gate.revision
                check(player.binding == null)
                phase(ClientPhase.OPEN_RECEIVED,receivedBoot=receivedBoot)
                playerName = UUID.randomUUID().toString()
                val seq=sequence
                val sent=if (images != null) send("bind", "player" to checkNotNull(playerName), "features" to org.json.JSONArray().put("images_v2"), "image_contract" to ReleaseCompatibility.CONTRACT)
                else send("bind", "player" to checkNotNull(playerName))
                if(sent)phase(ClientPhase.BIND_SENT,seq=seq)
            }
            "bound" -> {
                wirePoint=PinDiagnostic.WirePoint.PLAYER_BIND
                require(event.getString("player") == playerName)
                if (event.has("revision") && event.getLong("revision") != gate.revision) return
                ackIdentity = event.getJSONObject("identity"); ackSequence = 0
                bindNormalScope(ManagementScope(ackIdentity!!.getString("session"),ackIdentity!!.getLong("turn"),epoch,gate.revision))
                try{if(active && !childBlocked && permitted() && responseRevision==gate.revision && player.binding==null)
                    phases?.bound(epoch,gate.revision,event.getInt("stream"),gate.capturedLastSpeechBootMs,receivedBoot)
                }catch(_:Throwable){}
                val binding=Binding(epoch,checkNotNull(playerName),event.getInt("stream"))
                player.bind(binding)
                continuation.checkpoint(event,checkNotNull(serverScope),binding,gateDeadline(),gate.capturedLastSpeechBootMs)
                if(continuation.canBegin(serverScope,binding))resumeEvent(PinDiagnostic.RuntimeStage.RESUME_OFFER)
                images?.bind(ImageScope(ackIdentity!!.getString("session"), ackIdentity!!.getLong("turn"), epoch, gate.revision))
            }
            "audio" -> {
                wirePoint=PinDiagnostic.WirePoint.AUDIO_VALIDATE
                val data = Base64.decode(event.getString("pcm"), Base64.NO_WRAP)
                require(data.isNotEmpty() && data.size <= 4800 && data.size % 2 == 0)
                val pcm = ShortArray(data.size/2)
                ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                val binding = Binding(epoch, event.getString("player"), event.getInt("stream"))
                wirePoint=PinDiagnostic.WirePoint.AUDIO_ENQUEUE
                val enqueued=player.enqueue(AudioPacket(binding, event.getString("segment"), event.getLong("start"),
                                           event.getLong("end"), pcm))
                val sentence=if(event.has("r11_sentence_end"))event.get("r11_sentence_end").also{require(it is Boolean)} as Boolean else false
                if(enqueued)continuation.queued(binding,event.getLong("end"))
                try{if(enqueued && binding==player.binding && responseRevision==gate.revision && active && !childBlocked && permitted())
                    phases?.firstAudio(epoch,gate.revision,binding.stream,gate.capturedLastSpeechBootMs,receivedBoot)
                }catch(_:Throwable){}
                data.fill(0); status("speaking")
            }
            "decision" -> {
                if (event.getLong("revision") != gate.revision) return
                when (event.getString("meaning")) {
                "noise", "backchannel" -> {
                    gate.noResponseExpected()
                    controlReceipt(PinDiagnostic.OutputCause.SERVER_NOISE)
                    if (player.suspended) player.resumeConfirmedNoise()
                    send("resume_noise"); outputBusy = player.hasPending
                }
                "thinking" -> status("waiting_thinking")
                "unknown" -> {
                    // A delayed classification cannot revoke a response that has already bound.
                    if(player.binding!=null && !player.suspended && responseRevision==gate.revision)return
                    val resolvedEpoch=epoch
                    val resolvedRevision=event.getLong("revision")
                    val originalDeadline=gate.responseDeadline
                    if(gate.unrecognized(resolvedRevision)) {
                        interrupt(diagnosticCause=PinDiagnostic.OutputCause.SERVER_UNKNOWN) // Original mute/stop/release, epoch/sequence migration and server stop.
                        if(active && !childBlocked && permitted() && !quarantined && epoch==resolvedEpoch+1 && gate.revision==resolvedRevision) {
                            try{phases?.event(ClientPhase.INPUT_UNRECOGNIZED,resolvedEpoch,resolvedRevision,
                                gate.capturedLastSpeechBootMs,wireRevision=resolvedRevision)}catch(_:Throwable){}
                            if(System.nanoTime()<PinDiagnostic.inputWindowUntilNs) try {
                                val cause=when(event.optString("clarification")){"empty"->"empty";"simple"->"simple";"meaning"->"meaning";else->"unknown"}
                                PinDiagnostic.inputSummary?.invoke("mono_ms=${System.nanoTime()/1000000} stage=WAKE_INPUT_DECISION activity=${diagnosticScope.activity} transport=${diagnosticScope.transport} capture=${diagnosticScope.capture} epoch=$resolvedEpoch revision=$resolvedRevision cause=$cause")
                            } catch(_:Exception) { }
                            status("clarify")
                            clarifyLocally(originalDeadline,resolvedEpoch+1,resolvedRevision,event.optString("clarification","empty"))
                        }
                    }
                }
                "new_turn" -> interrupt(event.optString("intent", ""),preservePublicImage=true,preserveContinuation=true,diagnosticCause=PinDiagnostic.OutputCause.SERVER_NEW_TURN)
                "stop" -> { gate.noResponseExpected(); interrupt(diagnosticCause=PinDiagnostic.OutputCause.SERVER_STOP) }
                else -> status("clarify") // Unknown recognition never resumes audio.
            }
            }
            "revoke" -> {
                // interrupt already released the old track before sending seq=0 in the new epoch.
                // Only its one authenticated receipt may coexist with this local prompt.
                val stopSeq = if (event.has("stop_seq")) event.get("stop_seq") else null
                val ownReceipt = (stopSeq == 0 || stopSeq == 0L) && localTicket != null &&
                    clarificationStopReceipt == localTicket && player.binding == null && !childBlocked
                clarificationStopReceipt = null
                phases?.clear(); images?.outputRevoked()
                if (!ownReceipt) {controlReceipt(PinDiagnostic.OutputCause.SERVER_REVOKE);player.stop()}
                ackIdentity = null; hideImage()
            }
            "volume" -> {
                if(!imageScopeCurrent(event) || wireInt(event,"control_v")!=1 || !managementState.mediaAllowed ||
                    SystemClock.elapsedRealtime()>=gate.responseDeadline) return
                val level=childVolume.accept(managementScope(event),event.getString("token"),event.getString("direction")) ?: return
                player.setVolume(level);gate.noResponseExpected()
            }
            "image_status" -> {
                if(imageScopeCurrent(event) && wireInt(event,"image_v")==2 && event.getString("state")=="unavailable" &&
                    event.getString("reason")=="image_unavailable") { images?.clear();hideImage() }
            }
            "image_begin" -> {
                val ready=imageReady(event) ?: return
                require(ready.source=="dynamic" && event.getString("encoding")=="base64")
                images?.begin(ready,wireInt(event,"bytes"),wireInt(event,"chunks"),wireInt(event,"chunk_bytes"),event.getLong("retain_ms"))
            }
            "image_chunk" -> {
                val ready=imageReady(event) ?: return
                require(ready.source=="dynamic")
                val encoded=event.getString("data")
                require(encoded.length in 4..10924 && encoded.matches(Regex("[A-Za-z0-9+/]*={0,2}")))
                val data=Base64.decode(encoded,Base64.NO_WRAP)
                require(data.size in 1..8192 && Base64.encodeToString(data,Base64.NO_WRAP)==encoded)
                try { images?.chunk(ready,wireInt(event,"index"),wireInt(event,"offset"),data) } finally { data.fill(0) }
            }
            "image_ready" -> {
                val ready=imageReady(event) ?: return
                if(ready.source=="default" && (!event.isNull("fallback_reason") &&
                    event.getString("fallback_reason") !in setOf("dynamic_unavailable","unknown_asset","asset_invalid"))) return
                images?.readyV2(ready,event.getLong("retain_ms"))
            }
            "image_display" -> {
                val ready=imageReady(event) ?: return
                if(event.getString("action")=="hide" && event.optString("reason")=="expired" &&
                    event.optBoolean("eyes",false) && event.getLong("duration_ms")==0L) {
                    images?.expired(ready,event.getLong("retain_ms"));return
                }
                val binding=player.binding ?: return
                if(player.suspended || event.getString("player")!=binding.player || event.getInt("stream")!=binding.stream)return
                images?.display(ImageReveal(ready,binding.player,binding.stream,event.getString("segment"),event.getLong("end")),
                    event.getString("action"),event.getLong("duration_ms"),event.getLong("retain_ms"))
            }
            "hide" -> {
                if(!imageScopeCurrent(event) || event.getString("reason") !in setOf("requested","input_changed"))return
                images?.inputChanged()
                hideImage()
            }
            "reveal" -> if(images==null && player.binding!=null && !player.suspended) {
                reveal(event.getString("effect"),event.getInt("topic"))
            }
            "thinking_wait" -> status(inputEyeStatus())
            "reply_end" -> { continuation.finish();continuedDeadline=null;player.completed(event.getLong("head"));completed(event.getLong("head"), event.getInt("public_facts")); outputBusy = false; gate.interaction(); status(inputEyeStatus()) }
            "session_end" -> {
                if (!SessionTermination.accepts(event.optString("reason"), active, permitted(), childBlocked,
                    event.optLong("epoch",-1)==epoch && imageScopeCurrent(event))) return
                PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.SESSION_END,diagnosticScope,
                    source=if(event.optString("reason")=="session_expired")PinDiagnostic.FailSource.EXPIRED else PinDiagnostic.FailSource.NONE,
                    wire=PinDiagnostic.WireKind.SESSION_END,point=PinDiagnostic.WirePoint.DISPATCH))
                endedByExpiry=event.optString("reason")=="session_expired"
                close(); sessionEnded()
            }
            "management" -> {
                if (event.getLong("revision") != gate.revision || !helpScope.matches(event.getString("session"),
                    event.getLong("turn"), epoch, gate.revision)) return
                val entry=entryGate.issue(managementScope(event),gate.responseDeadline) ?: return
                management(entry)
            }
            "failure" -> {
                if (childBlocked) { fail("management"); return }
                if (event.has("local_help")) {
                    val help = helpScope.acceptLocalHelpFailure(event, epoch, gate.revision, stopScope)
                        ?: return
                    deliveringSafety=true
                    try { interrupt(diagnosticCause=PinDiagnostic.OutputCause.SAFETY); status("failure"); localHelp(help) }
                    finally { deliveringSafety=false }
                } else {
                    val classification=ServerFailure.classify(event.optString("code"))
                    trustedServiceFailure=classification.wakeRecoveryCandidate && (classification!=ServerFailure.TIMEOUT || gate.awaitingResponse) && failureScopeCurrent(event) && active && permitted() && !childBlocked
                    fail(classification.localCode)
                }
            }
            else -> {wirePoint=PinDiagnostic.WirePoint.UNKNOWN_EVENT;error("unknown event")}
        }
    }
    private fun bindNormalScope(scope: ManagementScope) {
        serverScope=scope
        helpScope.bind(scope.session,scope.turn,scope.epoch,scope.revision)
        managementState.normal(scope)
        childVolume.bind(scope)
        entryGate.bind(scope) // Both normal consumers are ready before any entry/ready callback.
    }
    fun acceptManagementEntry(entry: ManagementEntry, decision: ()->Boolean): Boolean =
        active && permitted() && !childBlocked && entryGate.accept(entry,epoch,gate.revision,decision)
    private fun managementScope(event: JSONObject) = ManagementScope(event.getString("session"), event.getLong("turn"),
        event.getLong("epoch"),event.getLong("revision"))
    private fun moveManagementEpoch(scope: ManagementScope) {
        phases?.clear()
        epoch=scope.epoch; sequence=0; gate.managementWaiting(scope.revision)
        ackIdentity=null; playerName=null; helpScope.clear(); serverScope=null; entryGate.clear(); childVolume.clear(); images?.clear()
    }
    /** Caller has already stopped the children's recorder; no network action until native release confirms. */
    fun stopForManagement(): Boolean {
        phases?.clear()
        childBlocked=true; isAwake=false; idleSerial++; images?.clear(); hideImage()
        val stopped=player.stop(); ackIdentity=null; playerName=null; outputBusy=false
        if (!stopped.stopped || !stopped.released) { fail("release"); return false }
        return true
    }
    fun pauseManagement(): Boolean {
        if (!active || !childBlocked) return false
        return try { managementState.begin(epoch,gate.revision); managementPending=true; send("scope") }
            catch (_: Exception) { fail("management"); false }
    }
    fun resumeManagement(settings: com.littlebuddy.v2.parent.ParentPlaybackSettings, route: ImagePort?): Boolean {
        if (!active) return false
        return try {
            val request=managementState.resume() ?: return false
            images?.clear(); images=route; playbackSettings=settings; childVolume.tighten(settings.volume); managementPending=true; moveManagementEpoch(request.scope)
            send("management_resume", "session" to request.scope.session, "turn" to request.scope.turn,
                "revision" to request.scope.revision, "pause" to checkNotNull(request.receipt))
        } catch (_: Exception) { fail("management"); false }
    }
    private fun recordImageAck(ack: PlaybackAck) {
        if (ack.completed && !player.suspended && ack.binding == player.binding && responseRevision == gate.revision)
            images?.acknowledged(ack.binding.player, ack.binding.stream, ack.segment, ack.head)
    }
    private fun failureScopeCurrent(event:JSONObject):Boolean = serverScope?.let { known ->
        event.getLong("epoch")==epoch && event.getLong("revision")==gate.revision &&
            known.epoch==epoch && event.getString("session")==known.session && event.getLong("turn")==known.turn
    } ?: false
    private fun imageScopeCurrent(event: JSONObject): Boolean =
        event.getLong("revision") == gate.revision && helpScope.matches(event.getString("session"),
            event.getLong("turn"), epoch, gate.revision)
    private fun wireInt(event: JSONObject, name: String): Int {
        val number=event.get(name);require(number is Int || number is Long)
        val value=(number as Number).toLong();require(value in 0..Int.MAX_VALUE.toLong());return value.toInt()
    }
    private fun imageReady(event: JSONObject): ImageReady? {
        if(!imageScopeCurrent(event) || wireInt(event,"image_v")!=2)return null
        val id=event.getString("asset_id");val sha=event.getString("sha256");val source=event.getString("source")
        val width=wireInt(event,"width");val height=wireInt(event,"height")
        if(!id.matches(Regex("[a-z0-9-]{1,64}")) || !sha.matches(Regex("[a-f0-9]{64}")) ||
            source !in setOf("default","dynamic") || width !in 512..2048 || height !in 512..2048 ||
            (source=="default" && (width!=512 || height!=512)))return null
        return ImageReady(ImageScope(event.getString("session"),event.getLong("turn"),epoch,gate.revision),
            wireInt(event,"topic"),event.getString("token"),ImageAsset(id,sha,width,height),event.getString("image_id"),source)
    }
    fun input(samples: ShortArray, count: Int, speech: Boolean = true, capturedAt: Long = SystemClock.elapsedRealtime()) {
        if (continuation.waiting || (continuation.followingRevision==gate.revision || (continuation.freezesInput && !speech)) || !permitted() || !compatible || childBlocked || !managementState.mediaAllowed) { samples.fill(0); return }
        val age = SystemClock.elapsedRealtime() - capturedAt
        require(age in 0..20000) { "capture age" }
        require(count in 1..3200)
        if(dropUntilQuiet){samples.fill(0);return}
        if(sentInputSamples+count>300000){
            samples.fill(0)
            dropUntilQuiet=true
            gate.discardOverlong()
            interrupt(diagnosticCause=PinDiagnostic.OutputCause.INPUT_CAPACITY) // Existing ordered epoch/stop barrier clears the peer capture without a forced seal.
            if(active && permitted() && !childBlocked)status("listening")
            return
        }
        val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) { bytes.putShort(samples[it]) }
        if(send("input", "pcm" to Base64.encodeToString(bytes.array(), Base64.NO_WRAP), "speech" to speech, "age_ms" to age))sentInputSamples+=count
        bytes.array().fill(0)
    }
    fun wake(observedAt: Long = SystemClock.elapsedRealtime(),wakeTailFrame:Long=-1,captureFrame:Long=-1,wakeRelativeMs:Long=-1) {
        if (isAwake || !active || !compatible || !permitted() || !managementState.wake()) return
        childBlocked=false; dropUntilQuiet=false; isAwake = true; gate.wake(observedAt)
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.WAKE_ACCEPTED,diagnosticScope,
            wakeFrame=wakeTailFrame,readFrame=captureFrame,wakeRelativeMs=wakeRelativeMs,
            wakeLagMs=SystemClock.elapsedRealtime()-observedAt))
        val queued = send("wake")
        PinDiagnostic.inputSummary?.invoke("mono_ms=${System.nanoTime()/1000000} stage=WAKE_SEND transport=${diagnosticScope.transport} capture=${diagnosticScope.capture} queued=$queued")
        status("listening")
    }
    fun frame(samples: ShortArray, speech: Boolean, capturedAt: Long = SystemClock.elapsedRealtime()) {
        if (dropUntilQuiet || childBlocked || !managementState.mediaAllowed) { samples.fill(0); return }
        if(continuation.waiting){samples.fill(0);if(speech)resumeFailed("network");return}
        if (speech && !cancelClarification()) {samples.fill(0);return}
        if (speech) gate.speech(capturedAt) else gate.quiet()
        input(samples, samples.size, speech, capturedAt)
        samples.fill(0)
    }
    fun quiet() { if (!childBlocked) { dropUntilQuiet=false;gate.quiet() } }
    fun candidate() {
        if (childBlocked || !cancelClarification()) return
        if (player.binding != null && !player.suspended) {
            controlReceipt(PinDiagnostic.OutputCause.SPEECH_CANDIDATE)
            images?.inputChanged(); player.suspendOutput(); send("suspend")
        }
    }
    fun interrupt(intent: String = "", preservePublicImage: Boolean = false,preserveContinuation:Boolean=false,diagnosticCause:PinDiagnostic.OutputCause=PinDiagnostic.OutputCause.GENERIC) {
        controlReceipt(diagnosticCause)
        if(preserveContinuation && continuation.followingRevision==gate.revision)continuation.discardOffer()
        else {continuation.clear();continuedDeadline=null}
        resumeFrame=null;resumeAuthority=null;resumeScope=null
        if(preservePublicImage)images?.inputChanged() else images?.clear()
        phases?.clear()
        val stopped = player.stop() // First: local mute, generation revoke, flush, stop/release.
        ackIdentity = null; playerName = null; outputBusy = false
        hideImage()
        epoch++; sequence = 0; helpScope.clear(); serverScope=null; entryGate.clear(); childVolume.clear()
        if (!stopped.stopped || !stopped.released) { fail("release"); return }
        if(send("stop", "intent" to intent)){sentInputSamples=0;inputSerial++} // Only after local native calls completed.
    }
    private fun fail(code: String,pumpStep:PinDiagnostic.PumpStep=PinDiagnostic.PumpStep.NONE,retired:TransportRetirement?=null) {
        val incomplete=waitRetirement?.takeIf{code=="input_wait_expired"}
        val retirement=retired ?: transportRetirement?.takeIf{it.belongsTo(socket) && code in setOf("network","closed") && mayRetireTransport()}
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.CLIENT_FAIL,stopScope,
            source=PinDiagnostic.failSource(code),wire=if(code=="protocol" || code.startsWith("server_"))wireKind else PinDiagnostic.WireKind.NONE,
            point=if(code=="protocol" || code.startsWith("server_"))wirePoint else PinDiagnostic.WirePoint.NONE,pump=pumpStep,
            recoveryEligible=incomplete!=null || retirement!=null || (trustedServiceFailure && ServerFailure.entries.any{it.localCode==code && it.wakeRecoveryCandidate})))
        PinDiagnostic.event(PinDiagnostic.Stage.PROTOCOL,when(code) {
            "incompatible"->PinDiagnostic.Reason.INCOMPATIBLE
            "closed"->PinDiagnostic.Reason.CLOSED
            "network"->PinDiagnostic.Reason.NETWORK
            "release"->PinDiagnostic.Reason.RELEASE_FAILED
            "input_wait_expired"->PinDiagnostic.Reason.EXPIRED
            else->PinDiagnostic.Reason.PROTOCOL_FAILED
        })
        val pending=childBlocked
        if (pending && code!="expired") controlQuarantined=true
        val service=ServerFailure.entries.firstOrNull{it.localCode==code}
        close();if(incomplete!=null && !quarantined)inputWaitRetired(incomplete);if(retirement!=null)transportRetired(retirement);failureClassified(if(service?.wakeRecoveryCandidate==true && !trustedServiceFailure)null else service);trustedServiceFailure=false; if (pending) managed(ManagementState.Phase.DEAD); status(code)
        if (!deliveringSafety) failed()
    }
    private fun retireTransport():Boolean {
        rejectedWriteDeadline=null
        val old=socket;socket=null
        val closer=closeTransport;closeTransport={}
        var quiet=true
        for(action in listOf<()->Unit>({old?.cancel()},closer,{http.connectionPool.evictAll()},{http.dispatcher.cancelAll()})) {
            try{action()}catch(_:Exception){quiet=false}
        }
        if(!quiet)controlQuarantined=true
        return quiet
    }
    fun close() {
        controlReceipt(PinDiagnostic.OutputCause.CLIENT_CLOSE)
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.CLIENT_CLOSE_BEGIN,stopScope))
        phases?.clear()
        managementState.close(); entryGate.clear(); childVolume.clear(); childBlocked=true; managementPending=false
        images?.clear()
        continuation.clear();resumeFrame=null;resumeAuthority=null;resumeScope=null;continuedDeadline=null
        connectAddress=null;connectCredential=null;lastEndpointScope=null;waitRetirement=null;inboundInputScope=null
        transportRetirement=null
        active = false; isAwake = false; outputBusy = false; helpScope.clear(); serverScope=null
        player.stop(); ackIdentity = null; hideImage()
        handler.removeCallbacks(pump); handler.removeCallbacks(heartbeat)
        retireTransport()
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.CLIENT_CLOSE_END,diagnosticScope))
    }
}

/** A fresh SSH/socket-factory instance for one resumed authenticated transport. */
internal class VoiceTransport(val http:OkHttpClient,val close:()->Unit)

/** Emit the existing failure row only after the bound session accepts this one-shot help. */
internal fun LocalHelpScope.acceptLocalHelpFailure(event: JSONObject, epoch: Long, revision: Long,
    scope: PinDiagnostic.Scope): LocalHelpReason? {
    if (event.optString("code", "") != "safety" || event.optLong("epoch", -1) != epoch ||
        event.optLong("revision", -1) != revision) return null
    return runCatching {
        val value = event.getJSONObject("local_help")
        if (value.keys().asSequence().toSet() != setOf("v", "prompt_id", "reason")) return null
        val turn = event.getLong("turn")
        val reason = accept(event.getString("session"), turn, epoch, revision,
            value.getInt("v"), value.getString("prompt_id"), value.getString("reason")) ?: return null
        val label = when (reason) {
            LocalHelpReason.CONTENT_BLOCKED -> PinDiagnostic.HelpReason.CONTENT_BLOCKED
            LocalHelpReason.REVIEW_UNAVAILABLE -> PinDiagnostic.HelpReason.REVIEW_UNAVAILABLE
        }
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.CLIENT_FAIL, scope,
            source=PinDiagnostic.FailSource.SERVER_SAFETY, wire=PinDiagnostic.WireKind.FAILURE,
            point=PinDiagnostic.WirePoint.DISPATCH, acceptedHelp=PinDiagnostic.AcceptedHelp(label, epoch, turn, revision)))
        reason
    }.getOrNull()
}
