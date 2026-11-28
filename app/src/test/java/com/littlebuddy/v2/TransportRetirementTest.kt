package com.littlebuddy.v2

import org.junit.Assert.*
import org.junit.Test

class TransportRetirementTest {
    @Test fun onlyCurrentReadyPermittedOwnerCanRetire(){
        val owner=Any();val other=Any()
        assertTrue(TransportRetirement.admit(owner,owner,true,true,1001)!!.belongsTo(owner))
        assertNull(TransportRetirement.admit(other,owner,true,true,1001))
        assertNull(TransportRetirement.admit(owner,owner,false,true,1001))
        assertNull(TransportRetirement.admit(owner,owner,true,false,1001))
        assertFalse(TransportRetirement.admit(owner,owner,true,true,1012)!!.belongsTo(other))
    }
    @Test fun authTlsPolicyAndProtocolHaveNoAuthority(){
        val owner=Any()
        for(code in listOf(1000,1002,1003,1007,1008,1009,1011))assertNull(TransportRetirement.admit(owner,owner,true,true,code))
        assertNull(TransportRetirement.admit(owner,owner,true,true,error=java.io.EOFException(),httpResponse=true))
        for(error in listOf(javax.net.ssl.SSLException("fixture"),java.net.ProtocolException(),java.net.UnknownServiceException(),SecurityException())){
            assertNull(TransportRetirement.admit(owner,owner,true,true,error=error))
            assertNull(TransportRetirement.admit(owner,owner,true,true,error=java.io.IOException(error)))
        }
    }
    @Test fun eofIsFreshRequestAuthorityNotServerClassification(){
        val owner=Any()
        assertNotNull(TransportRetirement.admit(owner,owner,true,true,error=java.io.EOFException()))
        assertEquals(setOf(ServerFailure.VOICE,ServerFailure.TIMEOUT),ServerFailure.entries.filter{it.wakeRecoveryCandidate}.toSet())
        var error:Throwable=java.io.EOFException();repeat(9){error=java.io.IOException(error)}
        assertNull(TransportRetirement.admit(owner,owner,true,true,error=error))
    }
}
