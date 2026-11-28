package com.littlebuddy.v2

import java.io.IOException
import java.net.ProtocolException
import java.net.UnknownServiceException
import javax.net.ssl.SSLException

/** Handler-owned, identity-bound authority to retire an established transport, never retry its request. */
internal class TransportRetirement private constructor(private val owner:Any) {
    fun belongsTo(current:Any?)=owner===current
    companion object {
        fun admit(owner:Any,current:Any?,ready:Boolean,allowed:Boolean,closeCode:Int?=null,
                  error:Throwable?=null,httpResponse:Boolean=false):TransportRetirement? {
            if(owner!==current || !ready || !allowed || httpResponse)return null
            if(error==null)return if(closeCode==1001 || closeCode==1012)TransportRetirement(owner) else null
            if(error !is IOException)return null
            var cause:Throwable?=error
            repeat(8){
                val observed=cause ?: return TransportRetirement(owner)
                if(observed is SSLException || observed is ProtocolException || observed is UnknownServiceException || observed is SecurityException)return null
                cause=observed.cause
            }
            return null // Cyclic or unusually deep cause chains have no recovery authority.
        }
    }
}
