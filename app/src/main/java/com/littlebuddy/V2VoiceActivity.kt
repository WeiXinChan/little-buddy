package com.littlebuddy

import com.littlebuddy.v2.parent.PinDiagnostic.RetireCause
import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import com.littlebuddy.v2.*
import com.littlebuddy.v2.parent.*
import java.util.concurrent.Executors

/** V2-only host. Existing issued credentials stay in the encrypted parent domain, never Intent extras. */
class V2VoiceActivity : Activity() {
    private val audioThread = HandlerThread("v2-audio").apply { start() }
    private val owner = Handler(audioThread.looper)
    private val configurationWorker = Executors.newSingleThreadExecutor()
    @Volatile internal var releaseState: String = "idle"; private set
    private var voice: VoiceClient? = null
    private var imageRoute: AndroidImageRoute? = null
    private var eyesAttached = false
    @Volatile private var eyeRevision=0L
    private val captureRevision=java.util.concurrent.atomic.AtomicLong()
    private val diagnosticActivity=PinDiagnostic.nextActivity()
    private fun diagnosticScope(transport:Long=transportRevision,capture:Long=captureRevision.get())=
        PinDiagnostic.Scope(diagnosticActivity,transport,capture)
    private fun lifecycleDiagnostic(stage:PinDiagnostic.RuntimeStage,restored:Boolean=false,launcher:Boolean=false) {
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(stage,diagnosticScope(),restored=restored,launcher=launcher))
    }
    private var eyeView:V2EyesView?=null
    private val eyeState=EyeState()
    private fun resetEyes() {
        val token=EyeToken(transportRevision,++eyeRevision)
        eyeState.activate(token);eyeView?.show(eyeState.mood)
    }
    private fun publishEyes(ticket:Long,change:(EyeState,EyeToken)->Unit) {
        val page=eyeRevision
        runOnUiThread {
            if(ticket!=transportRevision || page!=eyeRevision || !foreground || !hasWindowFocus() ||
                !eyesAttached || managementRequested || managementVisible || helpVisible)return@runOnUiThread
            change(eyeState,EyeToken(ticket,page));eyeView?.show(eyeState.mood)
        }
    }
    private fun silenceEyes() {
        eyeState.revoke();eyeRevision++;eyeView?.show(EyeMood.IDLE)
    }
    private fun cancelRecorders() {
        captureRevision.incrementAndGet()
        capture?.requestCancel();exitCapture?.requestCancel()
    }
    @Volatile private var capture: Capture? = null
    @Volatile private var exitCapture: ManagementCapture? = null
    @Volatile private var transportRevision=0L
    @Volatile private var managementRevision=0L
    private var releasedRecorder = RecorderProof()
    private var releasedExitRecorder = RecorderProof()
    private var releasedPlayer = PlayerProof()
    private var execution = ParentPlaybackSettings()
    private var budget: PlaybackBudget? = null
    private var panel: AndroidParentPanel? = null
    private val publicKeyFile by lazy { AndroidPublicKeyFile(this) }
    private var help: LocalHelpOutput? = null
    private val pageRequests=ManagementPageRequests()
    private var managementRequested: Boolean
        get()=pageRequests.requested(managementRevision)
        set(value) { if (value) pageRequests.immediate(managementRevision) else pageRequests.clear() }
    @Volatile private var managementVisible = false
    private var helpVisible = false
    private val retryGate = RuntimeRetryGate()
    private val staleRestart = StaleCaptureRestart()
    private val expiryCaptureRestart=ExpiryCaptureRestart()
    private val recovery=RecoveryEpisode()
    private val outputSlot=OutputSlot()
    @Volatile private var recoveryTicket:RecoveryEpisode.Ticket?=null
    @Volatile private var handoff:RecoveryHandoff?=null
    private var recoveryCue:Playback?=null
    private var pendingWake:WakeBoundary?=null
    private var recoveryPhysicalScope:PinDiagnostic.Scope?=null
    private fun recoveryAllowed()=foreground && focused && !managementRequested && !managementVisible && !helpVisible &&
        checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked && !outputSlot.quarantined &&
        getSystemService(android.media.AudioManager::class.java).getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).isNotEmpty() &&
        getSystemService(android.media.AudioManager::class.java).getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).isNotEmpty()
    private fun recoveryCurrent(ticket:RecoveryEpisode.Ticket)=recovery.current(ticket) && recoveryTicket==ticket && recoveryAllowed()
    private fun recoveryEvent(stage:PinDiagnostic.RuntimeStage){PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(stage,diagnosticScope()))}
    private fun playRecoveryCue(ticket:RecoveryEpisode.Ticket){
        if(!recovery.cue(ticket))return
        configurationWorker.execute {
            val pcm=runCatching{ServiceFailureAsset.load(assets)}.getOrNull()
            owner.post {
                if(!recoveryCurrent(ticket) || (handoff?.state!=RecoveryHandoff.State.LOCAL || handoff?.cuePermitted!=true)){pcm?.fill(0);return@post}
                if(pcm==null){recoveryFailed();return@post}
                try {
                    val player=Playback({outputSlot.acquire(OutputSlot.Purpose.SERVICE_CUE,
                        {route->
                            val scope=diagnosticScope();val phase=com.littlebuddy.v2.ClientPhases(scope,android.os.SystemClock::elapsedRealtime)
                            AndroidTrack(owner,execution,phase=if(!com.littlebuddy.v2.ClientPhasePort.enabled())null else {metric->
                                phase.trackOwned(com.littlebuddy.v2.ClientPhases.Key(-1,-1,-1),metric,-1)
                            },phaseAlive={com.littlebuddy.v2.ClientPhasePort.enabled()},routeLost=route)
                        },
                        {if(recoveryCurrent(ticket))recoveryFailed()})},android.os.SystemClock::elapsedRealtime){error("local cue cannot ACK")}
                    recoveryCue=player
                    player.clarify(ticket.generation,pcm,
                        onHead={if(recoveryCurrent(ticket))recoveryEvent(PinDiagnostic.RuntimeStage.SERVICE_CUE_HEAD)},
                        onFinished={if(recoveryCurrent(ticket)){recoveryCue=null;recoveryEvent(PinDiagnostic.RuntimeStage.SERVICE_CUE_END)}},
                        onCancelled={if(recoveryCurrent(ticket))recoveryEvent(PinDiagnostic.RuntimeStage.SERVICE_CUE_CANCEL)},
                        allowed={recoveryCurrent(ticket) && handoff?.state==RecoveryHandoff.State.LOCAL && handoff?.cuePermitted==true})
                    recoveryEvent(PinDiagnostic.RuntimeStage.SERVICE_CUE_BEGIN)
                    val pump=object:Runnable {override fun run(){
                        if(recoveryCue!==player)return
                        try{player.tick();if(recoveryCue===player)owner.postDelayed(this,10)}catch(_:Exception){recoveryFailed()}
                    }}
                    owner.post(pump)
                }catch(_:Exception){pcm.fill(0);recoveryFailed()}
            }
        }
    }
    private fun stopRecoveryCue():Boolean {
        val old=recoveryCue ?: return !outputSlot.quarantined
        recoveryCue=null
        val proof=old.stop()
        return proof.stopped && proof.released && !outputSlot.quarantined
    }
    private fun recoveryFailed(failureScope:PinDiagnostic.Scope=diagnosticScope()){
        val dispatchTransport=transportRevision;val dispatchCapture=captureRevision.get();val dispatchTicket=recoveryTicket;val dispatchPage=managementRevision
        recoveryEvent(PinDiagnostic.RuntimeStage.RECOVERY_HOLD)
        recovery.block();handoff?.cancel();pendingWake=null
        CaptureFailureGate.deliver(dispatchTransport,dispatchCapture,{action->runOnUiThread{action()}},
            {transportRevision},{captureRevision.get()},
            {recoveryTicket===dispatchTicket && dispatchPage==managementRevision && foreground && focused && !managementRequested && !managementVisible},
            {PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.FAILURE_UI_APPLY,failureScope,
                currentTransport=transportRevision,currentCapture=captureRevision.get()));showTechnicalFailure(PinDiagnostic.Reason.OTHER_ERROR)},
            {PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.FAILURE_UI_RETIRED,failureScope,
                currentTransport=transportRevision,currentCapture=captureRevision.get()))})
    }
    /** New local generation only after the entire old recorder lease is complete. No socket here. */
    private fun resumeLocalRecovery(){
        if(!recovery.hasEpisode() || !recoveryAllowed())return
        val transport=transportRevision
        owner.post {
            if(transport!=transportRevision || !recoveryAllowed() || capture!=null || voice!=null ||
                exitCapture!=null || releaseState=="quarantined" || !ProcessRecorders.released() || !outputSlot.idle)return@post
            val grant=recovery.grant(true,true) ?: return@post
            recoveryTicket=grant
            val recordTicket=captureRevision.incrementAndGet()
            val port=RecoveryHandoff(android.os.SystemClock::elapsedRealtime,{owner.post(it)},
                {recoveryCurrent(grant) && recordTicket==captureRevision.get()},
                connect={boundary->
                    if(recovery.consumeWake(grant)){
                        recoveryEvent(PinDiagnostic.RuntimeStage.RECOVERY_CONNECT)
                        pendingWake=boundary
                        runOnUiThread {if(recoveryCurrent(grant))startRecoveryConnection(grant)}
                    }
                },cancelCue={if(!stopRecoveryCue())recoveryFailed()},failed={
                    if(recovery.current(grant) && recoveryTicket==grant && recordTicket==captureRevision.get() && foreground && focused && !managementRequested && !managementVisible)recoveryFailed()
                },
                imported={
                    val promoted=recovery.succeeded(grant)
                    if(promoted==null){recoveryFailed()}else{retryGate.recoverySucceeded(promoted)
                    recoveryEvent(PinDiagnostic.RuntimeStage.RECOVERY_IMPORTED)
                    handoff=null;pendingWake=null}
                })
            handoff=port
            recoveryPhysicalScope=diagnosticScope(transport,recordTicket)
            publishEyes(transport){state,key->state.beginRecorder(key,recordTicket)}
            capture=Capture(assets,owner,port,
                allowed={recoveryCurrent(grant) && recordTicket==captureRevision.get()},
                recording={active->if(recoveryCurrent(grant))publishEyes(transportRevision){state,key->state.recording(key,recordTicket,active)}},
                diagnosticScope=diagnosticScope(transport,recordTicket),currentScope={diagnosticScope()},modelDirectory=codeCacheDir,
                failed={if(recovery.current(grant) && recoveryTicket==grant && recordTicket==captureRevision.get() && foreground && focused) {
                    val live = voice
                    if (port.state != RecoveryHandoff.State.LIVE || live == null ||
                        !replaceStaleCapture(live, transportRevision, recordTicket)) recoveryFailed(diagnosticScope(transport,recordTicket))
                }}).also{it.start()}
            releaseState="local_wake"
            publishEyes(transport){state,key->state.status(key,"wake")}
            recoveryEvent(PinDiagnostic.RuntimeStage.RECOVERY_LOCAL)
            playRecoveryCue(grant)
        }
    }
    private fun startRecoveryConnection(ticket:RecoveryEpisode.Ticket){
        val revision=managementRevision
        configurationWorker.execute {
            val configuration=AndroidParentRuntime.configuration(this).configuration
            runOnUiThread {
                if(!recoveryCurrent(ticket) || revision!=managementRevision)return@runOnUiThread
                if(configuration==null || pendingWake==null){recoveryFailed();return@runOnUiThread}
                execution=configuration.playback
                val connection=configuration.connection
                if(connection==null){recoveryFailed();return@runOnUiThread}
                transportRevision++ // New socket authority; the physical Capture keeps its original diagnostic scope.
                resetEyes()
                val record=recoveryPhysicalScope?.capture
                if(record!=null)publishEyes(transportRevision){state,key->
                    state.beginRecorder(key,record);state.recording(key,record,capture?.nativeProof?.recording==true)
                }
                startVoice(connection.address,connection.credential,connection.sshUser,ticket)
            }
        }
    }
    private var managementReturning=false
    @Volatile private var foreground = false
    @Volatile private var focused = false
    private var permissionRequested = false
    @Volatile private var connectionNotice="正在检查连接。"
    private fun eyes() {
        if (eyesAttached) return
        imageRoute?.clear()
        val frame = android.widget.FrameLayout(this)
        val eyes = V2EyesView(this) { requestParentManagement() }
        eyeView=eyes;resetEyes()
        frame.addView(eyes)
        val picture = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.BLACK); visibility = android.view.View.GONE
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // Same hidden management gesture remains available over a revealed picture.
            setOnTouchListener { _, event -> eyes.onTouchEvent(event) }
        }
        frame.addView(picture, android.widget.FrameLayout.LayoutParams(-1, -1))
        imageRoute = AndroidImageRoute(this, configurationWorker, picture)
        setContentView(frame)
        eyesAttached = true
    }
    internal fun observeNative(result: (NativeEvidence) -> Unit) { owner.post {
        result(NativeEvidence(capture?.nativeProof ?: releasedRecorder, voice?.nativeProof() ?: releasedPlayer))
    } }
    internal fun withVoice(action: (VoiceClient) -> Unit) { owner.post { voice?.let(action) } }
    internal fun observeManagementRecorder(result: (RecorderProof) -> Unit) { owner.post {
        result(exitCapture?.nativeProof ?: releasedExitRecorder)
    } }
    private fun leaveManagement() {
        publicKeyFile.cancel()
        recovery.block();handoff?.cancel();handoff=null;recoveryTicket=null
        retryGate.explicitParentRetry()
        PinDiagnostic.event(PinDiagnostic.Stage.TECHNICAL, PinDiagnostic.Reason.PARENT_RETRY)
        val ticket=++managementRevision
        managementVisible=false; managementRequested=true; managementReturning=true
        panel?.close(); panel=null; eyes()
        val resumedImages=imageRoute
        // Exit needs no PIN. It is a current page action, not a restoration of its revoked Grant.
        configurationWorker.execute {
            val configuration=runCatching { AndroidParentRuntime.load(this).childConfiguration() }.getOrNull()
            owner.post {
                val released=closeExitCapture()
                if (ticket!=managementRevision || !foreground) return@post
                val client=voice
                if (!released) { client?.close(); releaseState="quarantined"
                    runOnUiThread { if (ticket==managementRevision) { managementRequested=false; managementReturning=false; showTechnicalFailure(PinDiagnostic.Reason.RELEASE_FAILED) } }; return@post }
                if (configuration!=null && client!=null) {
                    budget?.tighten(configuration.playback.durationSeconds)
                    if (client.resumeManagement(configuration.playback,resumedImages)) return@post
                }
                // Lost/expired connection never borrows the receipt for a replacement session.
                runOnUiThread { if (ticket==managementRevision) {
                    managementRequested=false; managementReturning=false; releaseAudio(RetireCause.MANAGEMENT_RETURN) { quiet -> if (quiet && ticket==managementRevision) resumeConfigured() }
                } }
            }
        }
    }
    private fun openManagementPage(ticket: Long) {
        if (ticket!=managementRevision || !foreground || !hasWindowFocus() || !managementRequested) return
        managementRequested=false; managementVisible=true; eyesAttached=false
        eyeState.revoke();eyeView?.show(EyeMood.IDLE);eyeRevision++
        panel=AndroidParentPanel(this, { leaveManagement() }, { releaseAudio(RetireCause.SECURITY_REVOKED) }, { connectionNotice },
            savePublicKey = { model -> publicKeyFile.begin { publish, failed ->
                model.exportTransportKey({ com.littlebuddy.v2.transport.V2SshIdentity.load(create=true).registrationKey() }, publish, failed)
            } },
            pageChanged = { state -> if (state.mode != PanelMode.SETTINGS || state.busy) publicKeyFile.pageUnavailable() },
            configurationSaved = {
                connectionNotice="连接已保存，退出管理后连接。"
                PinDiagnostic.event(PinDiagnostic.Stage.CONFIG, PinDiagnostic.Reason.SAVED_LOCAL)
            }
        ).also { it.open() }
        startExitCapture(ticket)
    }
    private fun startExitCapture(ticket: Long) { owner.post {
        if (ticket!=managementRevision || !foreground || !focused || !managementVisible || exitCapture!=null ||
            releaseState=="quarantined" || voice?.quarantined==true || checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) return@post
        exitCapture=ManagementCapture(assets,owner,
            { foreground && focused && managementVisible && ticket==managementRevision },
            { runOnUiThread { if (ticket==managementRevision && managementVisible && foreground && hasWindowFocus()) panel?.exit() } },
            { runOnUiThread { if (ticket==managementRevision) releaseAudio(RetireCause.EXIT_CAPTURE_FAILURE) } }).also { it.start() }
    } }
    private fun closeExitCapture(): Boolean {
        val old=exitCapture ?: return true
        old.close(); releasedExitRecorder=old.nativeProof
        if (old.quarantined) return false
        exitCapture=null; return true
    }
    private fun managementChanged(phase: ManagementState.Phase) {
        when (phase) {
            ManagementState.Phase.PAUSED -> openManagementPage(managementRevision)
            ManagementState.Phase.WAITING_WAKE -> {
                if (!managementRequested || managementVisible || !foreground || !hasWindowFocus()) return
                managementRequested=false; managementReturning=false; eyes()
                val ticket=transportRevision
                owner.post { if (foreground && ticket==transportRevision && !managementRequested && !managementVisible) {
                    voice?.let { startChildCapture(it,ticket) }
                } }
            }
            ManagementState.Phase.DEAD -> {
                if (managementReturning) {
                    managementRequested=false; managementReturning=false
                    val ticket=managementRevision
                    releaseAudio(RetireCause.MANAGEMENT_DEAD) { quiet -> if (quiet && ticket==managementRevision) { eyes(); resumeConfigured() } }
                    return
                }
                if (managementRequested && !managementVisible) {
                    // Local settings remain available after a failed control handshake; no receipt is synthesized.
                    openManagementPage(managementRevision)
                }
            }
            else -> Unit
        }
    }
    /** Stop child hardware first, retain only the authenticated transport while requesting pause. */
    internal fun requestParentManagement(entry: ManagementEntry?=null) {
        if (!foreground || !hasWindowFocus() || managementRequested || managementVisible) return
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        expiryCaptureRestart.cancel()
        recovery.pause();recoveryTicket=null;handoff?.cancel()
        managementReturning=false
        val ticket=++managementRevision
        val reservation=if (entry!=null) pageRequests.reserve(ticket) else null
        if (entry==null) { helpVisible=false; help?.stop(); managementRequested=true; managementReturning=false;silenceEyes();imageRoute?.clear() }
        owner.post {
            if (ticket!=managementRevision || !foreground) return@post
            val client=voice
            if (entry!=null && (client==null || !client.acceptManagementEntry(entry) {
                reservation!=null && pageRequests.claim(reservation)
            })) return@post
            if(entry!=null)runOnUiThread {if(ticket==managementRevision && managementRequested)silenceEyes()}
            val cueQuiet=stopRecoveryCue()
            val playerQuiet=(client?.stopForManagement() ?: true) && cueQuiet
            captureRevision.incrementAndGet();capture?.requestCancel()
            capture?.close(); capture?.let { releasedRecorder=it.nativeProof }
            val recorderQuiet=capture?.quarantined!=true
            if (recorderQuiet) capture=null
            if (!playerQuiet || !recorderQuiet) {
                client?.close(); releaseState="quarantined"
                retryGate.technicalFailure()
                PinDiagnostic.event(PinDiagnostic.Stage.TECHNICAL,PinDiagnostic.Reason.RELEASE_FAILED)
                runOnUiThread { if (ticket==managementRevision) {
                    connectionNotice="收音暂不可用，已安全暂停。"
                    openManagementPage(ticket)
                } }; return@post
            }
            releaseState="management"
            if (client==null || !client.pauseManagement()) runOnUiThread { openManagementPage(ticket) }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        AndroidPinDiagnostic.enable()
        lifecycleDiagnostic(PinDiagnostic.RuntimeStage.ACTIVITY_CREATE,savedInstanceState!=null,intent?.action==Intent.ACTION_MAIN)
        help = LocalHelpOutput(this) {
            PinDiagnostic.event(PinDiagnostic.Stage.HELP, PinDiagnostic.Reason.RETURN)
            helpVisible = false; eyes(); resumeConfigured()
        }
        eyes()
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
    }
    private var quietLifecycleRelease = -1L
    private fun releaseForLifecycle(cause:RetireCause) {
        val expected = transportRevision + 1
        releaseAudio(cause) { quiet ->
            if (quiet && expected == transportRevision) {
                quietLifecycleRelease = expected
                if (consumeFaultReentry()) resumeConfigured()
            }
        }
    }
    private fun consumeFaultReentry() = retryGate.consumeReentry(
        foreground && focused && hasWindowFocus() && !managementVisible && !managementRequested &&
            !helpVisible && !recovery.hasEpisode() && !getSystemService(KeyguardManager::class.java).isKeyguardLocked,
        quietLifecycleRelease == transportRevision && releaseState == "released"
    )
    private fun resumeConfigured() {
        consumeFaultReentry()
        if(recovery.hasEpisode()){resumeLocalRecovery();return}
        if (!retryGate.automaticAllowed || !foreground || !hasWindowFocus() || managementVisible || managementRequested || helpVisible) return
        val ticket = managementRevision
        configurationWorker.execute {
            val configResult = AndroidParentRuntime.configuration(this)
            val configuration = configResult.configuration
            runOnUiThread {
                if (!retryGate.automaticAllowed || ticket != managementRevision || !foreground || !hasWindowFocus() || managementVisible || managementRequested || helpVisible) return@runOnUiThread
                if (configuration != null) execution = configuration.playback
                val connection = configuration?.connection
                PinDiagnostic.event(PinDiagnostic.Stage.CONFIG, when(configResult.status) {
                    ConfigurationStatus.LOAD_FAILED -> PinDiagnostic.Reason.CONFIG_LOAD_FAILED
                    ConfigurationStatus.MIGRATION_FAILED -> PinDiagnostic.Reason.CONFIG_MIGRATION_FAILED
                    ConfigurationStatus.CHILD_MISSING -> PinDiagnostic.Reason.CONFIG_CHILD_MISSING
                    ConfigurationStatus.NO_CONNECTION -> PinDiagnostic.Reason.CONFIG_CONNECTION_MISSING
                    ConfigurationStatus.READY -> PinDiagnostic.Reason.READY
                })
                if (connection==null) {
                    connectionNotice=if (configuration==null) "连接配置暂不可用，请长按右下角查看管理状态。"
                        else "本机连接尚未准备好，请长按右下角查看管理状态。"
                    return@runOnUiThread
                }
                if (BuildConfig.CONFIGURATION_DIAGNOSTIC_ONLY) {
                    connectionNotice="本次连接配置检查已完成，诊断版本暂不启动语音。"
                    return@runOnUiThread
                }
                connectionNotice="正在连接。"
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    if (!permissionRequested) { permissionRequested = true; requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 804) }
                    return@runOnUiThread
                }
                if (runCatching { connection.requireRunnable() }.isFailure) {
                    connectionNotice="现有连接格式不可运行，请在管理中查看状态。"; return@runOnUiThread
                }
                execution = configuration.playback
                startVoice(connection.address, connection.credential, connection.sshUser)
            }
        }
    }
    /** Internal native regression seam; production calls this only after encrypted provisioning. */
    internal fun startVoice(address: String, credential: String, sshUser: String? = null, recoveryGrant:RecoveryEpisode.Ticket?=null) {
        check(!managementRequested && !managementVisible && !helpVisible)
        check(hasWindowFocus() && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        check(!getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val ticket = transportRevision; val settings = execution; val images = imageRoute
        owner.post {
            if ((if(recoveryGrant==null)!retryGate.automaticAllowed else !recoveryCurrent(recoveryGrant)) || ticket != transportRevision || !foreground || !focused || voice != null || (capture != null && recoveryGrant==null) || releaseState == "quarantined") return@post
            PinDiagnostic.beginRuntime()
            releaseState = "active"; budget = PlaybackBudget(android.os.SystemClock::elapsedRealtime, settings.durationSeconds)
            val profile=try {sshUser?.let{com.littlebuddy.v2.transport.V2SshProfile.load(this@V2VoiceActivity,it)}}
                catch(error:Exception){PinDiagnostic.runtimeError(PinDiagnostic.Stage.SSH,error);runOnUiThread{if(ticket==transportRevision)showTechnicalFailure(PinDiagnostic.Reason.SSH_ERROR)};return@post}
            fun newTransport():com.littlebuddy.v2.VoiceTransport {
                val ssh=profile?.let{com.littlebuddy.v2.transport.V2Ssh(it)}
                try {
                    val base=okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
                    return com.littlebuddy.v2.VoiceTransport(ssh?.client(base) ?: base,{ssh?.close()})
                } catch(error:Exception){ssh?.close();throw error}
            }
            val initial=try{newTransport()}
                catch(error:Exception){PinDiagnostic.runtimeError(PinDiagnostic.Stage.WSS,error);runOnUiThread{if(ticket==transportRevision)showTechnicalFailure(PinDiagnostic.Reason.OTHER_ERROR)};return@post}
            var lastLog: com.littlebuddy.v2.feedback.LogStage?=null
            var lastFailure=PinDiagnostic.Reason.OTHER_ERROR
            var serverFailure:ServerFailure?=null
            var transportRetired=false
            var inputWaitRetired=false
            val client = VoiceClient(owner, statusCallback@ { status ->
                if(ticket!=transportRevision || !foreground || !focused)return@statusCallback
                lastFailure=when(status) {
                    "network" -> PinDiagnostic.Reason.NETWORK
                    "closed" -> PinDiagnostic.Reason.CLOSED
                    "incompatible" -> PinDiagnostic.Reason.INCOMPATIBLE
                    "protocol" -> PinDiagnostic.Reason.PROTOCOL_FAILED
                    "release" -> PinDiagnostic.Reason.RELEASE_FAILED
                    else -> PinDiagnostic.Reason.OTHER_ERROR
                }
                publishEyes(ticket){state,key->state.status(key,if(status=="input_wait_expired")"wake" else status)}
                val stage=when(status) { "compatibility","wake"->com.littlebuddy.v2.feedback.LogStage.CONNECT
                    "listening"->com.littlebuddy.v2.feedback.LogStage.RECOGNIZE;else->null }
                if(stage!=null && stage!=lastLog) { lastLog=stage;com.littlebuddy.v2.feedback.AndroidFeedbackRuntime.record(this@V2VoiceActivity,stage) }
                connectionNotice=when(status) {
                    "incompatible" -> "服务暂不可用，收音已暂停。"
                    "compatibility" -> "正在连接。"
                    "wake", "listening", "speaking", "thinking", "waiting_complete", "waiting_incomplete", "waiting_thinking", "clarify" -> "已连接，退出管理后等待唤醒。"
                    else -> "连接暂不可用。"
                }
                if (status == "listening" && voice?.isAwake == true) budget?.begin()
            }, { images?.inputChanged() }, { _, _ -> error("unsupported visual effect") }, { runOnUiThread { if (ticket == transportRevision) {
                if(inputWaitRetired)retireIncompleteWait()
                else showTechnicalFailure(lastFailure,(recoveryGrant==null || !recovery.hasEpisode()) && (serverFailure?.wakeRecoveryCandidate==true || transportRetired))
            } } },
                playbackSettings = settings,
                localHelp = { runOnUiThread { if (ticket == transportRevision) showLocalHelp() } },
                management = { entry -> runOnUiThread { if (ticket == transportRevision) requestParentManagement(entry) } },
                permitted = { foreground && focused && ticket == transportRevision &&
                    (recoveryGrant==null || (recoveryCurrent(recoveryGrant) && handoff?.admitted()!=false)) }, images = images,
                managed = { phase -> runOnUiThread { if (ticket==transportRevision) managementChanged(phase) } },
                sessionEnded = { val expired=voice?.endedByExpiry==true;runOnUiThread { if (ticket==transportRevision && foreground && focused && !managementRequested && !managementVisible && !helpVisible) {
                    val page=++managementRevision
                    releaseAudio(if (expired) RetireCause.SESSION_EXPIRED else RetireCause.SESSION_END) { quiet -> if (quiet && ticket+1==transportRevision && page==managementRevision && foreground && focused &&
                        !managementRequested && !managementVisible && !helpVisible) {
                            if(expired)expiryCaptureRestart.arm(transportRevision)
                            eyes(); resumeConfigured() } }
                } } }, requiredContract=ReleaseCompatibility.CONTRACT,
                clarification={com.littlebuddy.v2.ClarificationAsset.load(assets,it)},
                outputSlot=outputSlot,captureImport=recoveryGrant!=null,failureClassified={serverFailure=it},transportRetired={transportRetired=true},inputWaitRetired={inputWaitRetired=true},
                http=initial.http, closeTransport=initial.close, freshTransport={newTransport()}, diagnosticScope=diagnosticScope(ticket,0), actualOutput={playing->
                    if(playing && foreground && focused && ticket==transportRevision && lastLog!=com.littlebuddy.v2.feedback.LogStage.PLAY) {
                        lastLog=com.littlebuddy.v2.feedback.LogStage.PLAY
                        com.littlebuddy.v2.feedback.AndroidFeedbackRuntime.record(this@V2VoiceActivity,com.littlebuddy.v2.feedback.LogStage.PLAY)
                    }
                    publishEyes(ticket){state,key->state.output(key,playing)}
                }, ready={ if (ticket==transportRevision && foreground && !managementRequested && !managementVisible) {
                    if(recoveryGrant==null)startChildCapture(checkNotNull(voice),ticket)
                    else if(recoveryCurrent(recoveryGrant) && handoff?.ready(checkNotNull(voice))==true) {
                        val physical=recoveryPhysicalScope;val boundary=pendingWake
                        if(physical!=null)voice?.bindDiagnosticCapture(physical.capture)
                        if(physical!=null && boundary!=null)recovery.binding(recoveryGrant,physical,ticket,boundary)?.let(PinDiagnostic::runtime)
                    }
                } })
            voice = client
            try { client.connect(address, credential)
                // Capture starts only from the authenticated, compatible scope callback.
            } catch (error: Exception) { PinDiagnostic.runtimeError(PinDiagnostic.Stage.WSS,error); runOnUiThread { if (ticket == transportRevision) showTechnicalFailure(PinDiagnostic.Reason.OTHER_ERROR) } }
        }
    }
    // Owner thread only. The socket and its original session budget must survive the barrier.
    private fun replaceStaleCapture(client: VoiceClient, ticket: Long, record: Long): Boolean {
        val old = capture ?: return false
        val failure = old.lastClockFailure
        fun current() = voice === client && capture === old && ticket == transportRevision &&
            record == captureRevision.get() && recoveryAllowed() && budget?.expired() == false
        if (!current() || !staleRestart.eligible(failure, record)) return false
        old.close()
        if (!staleRestart.consume(failure, record, current(),
                old.nativeProof.released && !old.quarantined && ProcessRecorders.released())) return false
        if (!client.retireStaleInput() || !current()) return false
        capture = null
        startChildCapture(client, ticket, afterStale = true)
        return capture != null
    }
    private fun startChildCapture(client: VoiceClient, ticket: Long, afterStale: Boolean = false) {
        if (!foreground || !focused || ticket!=transportRevision || managementRequested || managementVisible || capture!=null || exitCapture!=null || releaseState=="quarantined") return
        val recorderTicket=captureRevision.incrementAndGet()
        expiryCaptureRestart.started(ticket,recorderTicket)
        publishEyes(ticket){state,key->state.beginRecorder(key,recorderTicket)}
        capture=Capture(assets,owner,client,
            allowed={ (!afterStale || (recoveryAllowed() && budget?.expired()==false && voice===client)) && foreground && focused && ticket==transportRevision && recorderTicket==captureRevision.get() && !managementRequested && !managementVisible },
            recording={active->publishEyes(ticket){state,key->state.recording(key,recorderTicket,active)}},
            diagnosticScope=diagnosticScope(ticket,recorderTicket),currentScope={diagnosticScope()},modelDirectory=codeCacheDir) {
            runOnUiThread {
                val currentTransport=transportRevision;val currentCapture=captureRevision.get()
                val apply=CaptureFailureGate.current(ticket,recorderTicket,currentTransport,currentCapture,
                    foreground && focused && !managementRequested && !managementVisible && !helpVisible && voice===client)
                if(!apply)PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.FAILURE_UI_RETIRED,
                    diagnosticScope(ticket,recorderTicket),currentTransport=currentTransport,currentCapture=currentCapture))
                if(apply) {
                    val failedCapture=capture
                    owner.post {
                        // Close/confirm before consuming the one retry; the lease includes both workers.
                        if (capture === failedCapture && replaceStaleCapture(client,ticket,recorderTicket)) return@post
                        failedCapture?.close()
                        val current=CaptureFailureGate.current(ticket,recorderTicket,transportRevision,captureRevision.get(),
                            recoveryAllowed() && voice===client && capture===failedCapture)
                        val released=failedCapture!=null && !failedCapture.quarantined && failedCapture.nativeProof.released &&
                            ProcessRecorders.released() && outputSlot.idle
                        if(expiryCaptureRestart.consume(ticket,recorderTicket,failedCapture?.lastClockFailure?.reason,
                                current,client.idleForCaptureRestart,released)) {
                            capture=null
                            PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.EXPIRY_CAPTURE_RETRY,
                                diagnosticScope(ticket,recorderTicket)))
                            startChildCapture(client,ticket)
                        } else runOnUiThread {
                            if(CaptureFailureGate.current(ticket,recorderTicket,transportRevision,captureRevision.get(),
                                    foreground && focused && voice===client && !managementRequested && !managementVisible)) {
                                PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.FAILURE_UI_APPLY,
                                    diagnosticScope(ticket,recorderTicket),currentTransport=transportRevision,currentCapture=captureRevision.get()))
                                showTechnicalFailure(PinDiagnostic.Reason.CAPTURE_FAILED)
                            }
                        }
                    }
                }
            }
        }.also { replacement ->
            if (afterStale) replacement.onClockReady = {
                if (voice === client && capture === replacement && ticket == transportRevision &&
                    recorderTicket == captureRevision.get() && recoveryAllowed() && budget?.expired() == false)
                    client.staleRecorderReady()
            }
            client.bindDiagnosticCapture(recorderTicket)
            replacement.start()
        }
        owner.removeCallbacks(durationLimit); owner.postDelayed(durationLimit,250)
        releaseState="active"
    }
    private val durationLimit = object : Runnable {
        override fun run() {
            if (voice == null) return
            if (budget?.expired() == true) {
                runOnUiThread {
                    val ticket = ++managementRevision
                    if (managementVisible || managementRequested) {
                        releaseAudio(RetireCause.DURATION_LIMIT) { if (ticket==managementRevision && managementRequested && !managementVisible) openManagementPage(ticket) }
                        return@runOnUiThread
                    }
                    releaseAudio(RetireCause.DURATION_LIMIT) { quiet -> if (quiet && ticket == managementRevision && foreground && hasWindowFocus()) {
                        Toast.makeText(this@V2VoiceActivity, "这一轮先休息一下，再玩时重新唤醒。", Toast.LENGTH_LONG).show()
                        eyes(); resumeConfigured()
                    } }
                }
            } else owner.postDelayed(this, 250)
        }
    }
    private fun releaseAudio(cause:RetireCause, technicalReason:PinDiagnostic.Reason?=null, done: (Boolean) -> Unit = {}) {
        expiryCaptureRestart.cancel()
        PinDiagnostic.runtime(PinDiagnostic.RuntimeEvent(PinDiagnostic.RuntimeStage.TRANSPORT_RETIRE,
            diagnosticScope(capture=capture?.diagnosticScope?.capture ?: captureRevision.get()),retireCause=cause,technicalReason=technicalReason))
        recovery.pause();recoveryTicket=null;handoff?.cancel();handoff=null;pendingWake=null
        transportRevision++;cancelRecorders();resetEyes();imageRoute?.clear()
        owner.post {
        owner.removeCallbacks(durationLimit)
        voice?.close(); voice?.let { releasedPlayer = it.nativeProof() }
        if (voice?.quarantined != true) voice = null
        capture?.close(); capture?.let { releasedRecorder = it.nativeProof }
        if (capture?.quarantined != true) capture = null
        budget = null
        val cueQuiet=stopRecoveryCue()
        val exitQuiet=closeExitCapture()
        val quiet = voice == null && capture == null && exitQuiet && cueQuiet && ProcessRecorders.released() && !outputSlot.quarantined
        releaseState = if (quiet) "released" else "quarantined"
        runOnUiThread { done(quiet) }
    } }
    /** Expected terminal of one incomplete expression, not a technical FAULT or an effective response. */
    private fun retireIncompleteWait() {
        val previous=capture
        if(previous?.terminalFailureObserved==true || previous?.quarantined==true || voice?.quarantined==true || outputSlot.quarantined){showTechnicalFailure(PinDiagnostic.Reason.CAPTURE_FAILED);return}
        retryGate.technicalFailure();recovery.begin()
        connectionNotice="这次等待已结束，可以再叫瓦力继续。"
        helpVisible=false;help?.stop();++managementRevision
        releaseAudio(RetireCause.INPUT_WAIT) {quiet->
            if(!quiet){showTechnicalFailure(PinDiagnostic.Reason.RELEASE_FAILED);return@releaseAudio}
            if(previous?.terminalFailureObserved==true){showTechnicalFailure(PinDiagnostic.Reason.CAPTURE_FAILED);return@releaseAudio}
            if(recovery.hasEpisode() && recoveryAllowed())resumeLocalRecovery()
            else if(foreground && focused && !managementVisible && !managementRequested)eyes()
        }
    }
    private fun showTechnicalFailure(reason: PinDiagnostic.Reason,recoverable:Boolean=false) {
        val first=retryGate.technicalFailure()
        if(recoverable)recovery.begin() else recovery.block()
        if(!first && releaseState=="quarantined")return
        PinDiagnostic.event(PinDiagnostic.Stage.TECHNICAL, reason)
        PinDiagnostic.event(PinDiagnostic.Stage.TECHNICAL, PinDiagnostic.Reason.HOLD)
        connectionNotice="连接或收音暂不可用，已暂停。退出管理可重试一次。"
        helpVisible=false; help?.stop()
        val ticket=++managementRevision
        releaseAudio(RetireCause.TECHNICAL,reason) { quiet ->
            if(quiet && recoverable && recovery.hasEpisode() && recoveryAllowed()){resumeLocalRecovery();return@releaseAudio}
            if (ticket==managementRevision && foreground && hasWindowFocus() && !managementVisible && !managementRequested) {
                eyes(); eyeState.status(EyeToken(transportRevision,eyeRevision),"technical_failure");eyeView?.show(eyeState.mood)
                Toast.makeText(this, "技术准备未完成，已暂停自动重试。可从隐藏入口进入家长管理。", Toast.LENGTH_LONG).show()
            }
        }
    }
    private fun showLocalHelp() {
        PinDiagnostic.event(PinDiagnostic.Stage.HELP, PinDiagnostic.Reason.BEGIN)
        if (!foreground || !hasWindowFocus() || managementVisible || managementRequested || helpVisible) return
        helpVisible = true; val ticket = ++managementRevision
        eyesAttached = false
        help?.show(ParentPlaybackSettings(volume = 0), audible = false, released = false)
        releaseAudio(RetireCause.LOCAL_HELP) { quiet ->
            configurationWorker.execute {
                val settings = runCatching { AndroidParentRuntime.helpSettings(this) }.getOrNull()
                runOnUiThread {
                    if (ticket == managementRevision && foreground && hasWindowFocus() && helpVisible)
                        help?.show(settings ?: ParentPlaybackSettings(volume = 0), quiet && settings != null, quiet)
                }
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        lifecycleDiagnostic(PinDiagnostic.RuntimeStage.ACTIVITY_NEW_INTENT,launcher=intent.action==Intent.ACTION_MAIN)
    }
    override fun onResume() {
        super.onResume()
        lifecycleDiagnostic(PinDiagnostic.RuntimeStage.ACTIVITY_RESUME); foreground = true
        if (managementVisible && hasWindowFocus()) { panel?.open(); startExitCapture(managementRevision) }
        else if (!managementVisible && !helpVisible) { eyes(); resumeConfigured() }
    }
    override fun onPause() {
        lifecycleDiagnostic(PinDiagnostic.RuntimeStage.ACTIVITY_PAUSE)
        foreground = false;cancelRecorders(); managementRevision++; managementRequested = false
        com.littlebuddy.v2.feedback.AndroidFeedbackRuntime.record(this,com.littlebuddy.v2.feedback.LogStage.CANCEL)
        publicKeyFile.focusLost(); panel?.pause(); helpVisible = false; help?.stop(); releaseForLifecycle(RetireCause.PAUSE); super.onPause()
    }
    override fun onStop() {
        retryGate.activityStopped()
        super.onStop()
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) panel?.localTouch()
        return super.dispatchTouchEvent(event)
    }
    private fun back() {
        if (managementVisible) panel?.exit()
        else if (helpVisible) { helpVisible = false; help?.stop(); eyes(); resumeConfigured() }
        else finish()
    }
    @Deprecated("Deprecated in Java") override fun onBackPressed() { back() }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        lifecycleDiagnostic(if(hasFocus)PinDiagnostic.RuntimeStage.ACTIVITY_FOCUS_GAIN else PinDiagnostic.RuntimeStage.ACTIVITY_FOCUS_LOSS)
        super.onWindowFocusChanged(hasFocus)
        focused=hasFocus
        if (!hasFocus) {
            cancelRecorders()
            managementRevision++; managementRequested = false
            publicKeyFile.focusLost(); panel?.focusLost(); helpVisible = false; help?.stop(); releaseForLifecycle(RetireCause.FOCUS_LOSS)
        } else if (foreground) {
            publicKeyFile.focusGained()
            if (managementVisible) { panel?.open(); startExitCapture(managementRevision) }
            else if (!helpVisible) { eyes(); resumeConfigured() }
        }
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.any { it != PackageManager.PERMISSION_GRANTED }) releaseAudio(RetireCause.PERMISSION_DENIED) else resumeConfigured()
    }
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        if (!publicKeyFile.result(requestCode, resultCode, data)) super.onActivityResult(requestCode, resultCode, data)
    }
    override fun onDestroy() {
        publicKeyFile.close()
        foreground = false;cancelRecorders(); managementRevision++; managementRequested = false
        panel?.close(); panel = null; help?.close(); help = null
        releaseAudio(RetireCause.DESTROY); owner.post { audioThread.quitSafely() }; configurationWorker.shutdown()
        super.onDestroy()
    }
}
