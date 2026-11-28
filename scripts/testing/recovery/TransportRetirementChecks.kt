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
