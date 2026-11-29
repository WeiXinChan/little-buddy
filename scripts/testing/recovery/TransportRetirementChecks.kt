package com.littlebuddy.v2

/** No socket/body introspection; checks the authority factory against hostile classifications. */
internal fun checkTransportRetirementPolicy(){
    val current=Any();val stale=Any()
    fun admit(owner:Any=current,ready:Boolean=true,allowed:Boolean=true,code:Int?=null,error:Throwable?=null,http:Boolean=false)=
        TransportRetirement.admit(owner,current,ready,allowed,code,error,http)
    check(admit(code=1001)?.belongsTo(current)==true)
    check(admit(code=1012)?.belongsTo(stale)==false)
    check(admit(error=java.io.EOFException())!=null)
    check(admit(error=java.net.SocketException())!=null)
    for(code in listOf(1000,1002,1003,1007,1008,1009,1011))check(admit(code=code)==null)
    check(admit(owner=stale,code=1001)==null)
    check(admit(ready=false,code=1001)==null)
    check(admit(allowed=false,code=1001)==null)
    check(admit(http=true,error=java.io.IOException())==null)
    for(error in listOf(javax.net.ssl.SSLHandshakeException("fixture"),java.net.ProtocolException(),java.net.UnknownServiceException(),SecurityException())){
        check(admit(error=error)==null)
        check(admit(error=java.io.IOException(error))==null)
    }
    var nested:Throwable=java.io.EOFException()
    repeat(9){nested=java.io.IOException(nested)}
    check(admit(error=nested)==null)
    println("TRANSPORT_RETIREMENT_POLICY PASS")
}

/** Hold the listener callback while a production send observes a rejected write. */
internal fun checkRejectedWriteAndQueueLimit() {
    for (queued in listOf(0L, 64001L)) {
        val handler = android.os.Handler()
        val statuses = mutableListOf<String>()
        var writes = 0
        val eligibility = mutableListOf<Boolean>()
        com.littlebuddy.v2.parent.PinDiagnostic.installRuntime {
            if (it.stage == com.littlebuddy.v2.parent.PinDiagnostic.RuntimeStage.CLIENT_FAIL) eligibility += it.recoveryEligible
        }
        val client = VoiceClient(handler, { statuses.add(it) }, {}, { _, _ -> })
        val socket = java.lang.reflect.Proxy.newProxyInstance(okhttp3.WebSocket::class.java.classLoader,
            arrayOf(okhttp3.WebSocket::class.java)) { _, method, _ ->
            when (method.name) {
                "queueSize" -> queued
                "send" -> { writes++; false }
                "cancel" -> null
                else -> error("unexpected socket operation")
            }
        }
        fun field(name: String) = client.javaClass.getDeclaredField(name).apply { isAccessible = true }
        field("active").set(client, true)
        field("socket").set(client, socket)
        val send = client.javaClass.declaredMethods.single { it.name == "send" }.apply { isAccessible = true }
        try {
            repeat(2) { check(send.invoke(client,"heartbeat",emptyArray<Pair<String,Any>>()) == false) }
            if (queued == 0L) {
                check(writes == 1 && statuses.isEmpty())
                field("rejectedWriteDeadline").set(client,0L)
                (field("pump").get(client) as Runnable).run()
                check(statuses == listOf("network"))
            } else check(writes == 0 && statuses == listOf("backpressure"))
            check(eligibility == listOf(false))
        } finally { client.close(); handler.close(); com.littlebuddy.v2.parent.PinDiagnostic.installRuntime(null) }
    }
    println("REJECTED_WRITE_AND_QUEUE_LIMIT PASS")
}
