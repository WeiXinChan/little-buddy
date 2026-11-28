package com.littlebuddy.v2.feedback

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator

/** Actual persisted core and JCE vault. No AndroidKeyStore or provider calls. */
class FeedbackDeletionTerminalTest {
    private class Provider:FeedbackProvider {
        var enabled=true;var deleted=true;var fail=false
        val calls=AtomicInteger();var beforeDelete:(()->Unit)?=null
        override fun available()=enabled
        override fun submit(idempotencyKey:String,payload:FeedbackPayload,admit:()->Boolean):SubmitReceipt {
            check(admit());return SubmitReceipt(1000)
        }
        override fun withdraw(idempotencyKey:String):DeleteReceipt {
            calls.incrementAndGet();beforeDelete?.invoke()
            if(fail)throw FeedbackFailure(Failure.NETWORK)
            return DeleteReceipt(1000,deleted)
        }
    }
    private class Rig:AutoCloseable {
        val dir=Files.createTempDirectory("feedback-terminal-").toFile()
        val key=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey()
        val files=PrivateVaultFiles(dir);val provider=Provider()
        val auth=object:ParentAuthorizer {
            override fun prepare(operation:Operation,digest:String)=object:ParentIntent{}
            override fun accept(intent:ParentIntent,operation:Operation,digest:String,acceptance:()->Unit):Boolean {acceptance();return true}
        }
        var core=FeedbackCore(FeedbackVault(files,key),FeedbackClock{1000},auth,provider)
        fun submit():String {core.startDraft(Category.OTHER,"fixed synthetic");return core.submit(core.preview())}
        fun restart(){core=FeedbackCore(FeedbackVault(files,key),FeedbackClock{1000},auth,provider)}
        fun state()=core.list().single().state
        override fun close(){dir.deleteRecursively()}
    }
    @Test fun confirmedDeletionSurvivesOfflineMaintenanceAndRestart()=Rig().use {r->
        val id=r.submit();r.core.withdraw(id);r.core.drainDeletions()
        assertEquals(FeedbackState.DELETED,r.state());assertEquals(1,r.provider.calls.get())
        r.provider.enabled=false;r.core.drainDeletions();r.restart();r.core.drainDeletions()
        assertEquals(FeedbackState.DELETED,r.state());assertEquals(1,r.provider.calls.get())
        assertNull(r.core.list().single().description)
    }
    @Test fun concurrentDrainsHaveOneProviderOperationPerRecord()=Rig().use {r->
        val id=r.submit();r.core.withdraw(id)
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val failure=AtomicReference<Throwable?>()
        r.provider.beforeDelete={entered.countDown();check(release.await(3,TimeUnit.SECONDS))}
        fun worker()=Thread{try{r.core.drainDeletions()}catch(t:Throwable){failure.set(t)}}.apply{start()}
        val first=worker();var second:Thread?=null
        try {
            assertTrue(entered.await(1,TimeUnit.SECONDS));second=worker();second.join(300)
            assertFalse("duplicate drain waited for remote operation",second.isAlive)
            assertEquals(1,r.provider.calls.get())
        } finally {release.countDown();first.join(2000);second?.join(2000)}
        assertFalse(first.isAlive);assertNull(failure.get());assertEquals(FeedbackState.DELETED,r.state())
        r.core.drainDeletions();assertEquals(1,r.provider.calls.get())
    }
    @Test fun falseReceiptRemainsDeletingAndRetriesAfterRestart()=Rig().use {r->
        val id=r.submit();r.core.withdraw(id);r.provider.deleted=false;r.core.drainDeletions()
        assertEquals(FeedbackState.DELETING,r.state());r.restart();r.core.drainDeletions()
        assertEquals(FeedbackState.DELETING,r.state());assertEquals(2,r.provider.calls.get())
        r.provider.deleted=true;r.core.drainDeletions();assertEquals(FeedbackState.DELETED,r.state());assertEquals(3,r.provider.calls.get())
    }
    @Test fun failureRemainsRetryableButSuccessIsTerminal()=Rig().use {r->
        val id=r.submit();r.core.withdraw(id);r.provider.fail=true;r.core.drainDeletions()
        assertEquals(FeedbackState.DELETE_FAILED,r.state())
        r.provider.fail=false;r.core.drainDeletions();assertEquals(FeedbackState.DELETED,r.state())
        r.provider.fail=true;r.core.drainDeletions();assertEquals(FeedbackState.DELETED,r.state());assertEquals(2,r.provider.calls.get())
    }
    @Test fun repeatedExplicitWithdrawalDoesNotReopenConfirmedDeletion()=Rig().use {r->
        val id=r.submit();r.core.withdraw(id);r.core.drainDeletions();r.core.withdraw(id)
        assertEquals(FeedbackState.DELETED,r.state());r.provider.enabled=false;r.core.drainDeletions()
        assertEquals(FeedbackState.DELETED,r.state());assertEquals(1,r.provider.calls.get())
    }
    @Test fun legacySchemasKeepConfirmedTombstonesWithoutRemoteRetry(){
        for(schema in 1..3)Rig().use {r->
            val bytes=ByteArrayOutputStream().also{buffer->DataOutputStream(buffer).use {out->
                out.writeInt(schema);out.writeLong(1000);out.writeInt(0);out.writeInt(1)
                out.writeUTF("00000000-0000-0000-0000-000000000001");out.writeUTF(Category.OTHER.name);out.writeUTF("");out.writeInt(0)
                out.writeLong(1000);out.writeLong(1000+WEEK);out.writeLong(1000);out.writeLong(1000)
                out.writeUTF(FeedbackState.DELETED.name);out.writeUTF("")
                if(schema>=2)out.writeBoolean(true)
                if(schema>=3){out.writeUTF("");out.writeLong(-1)}
            }}.toByteArray()
            FeedbackVault(r.files,r.key).save(bytes);bytes.fill(0);r.restart();r.provider.enabled=false;r.core.drainDeletions()
            assertEquals("schema=$schema",FeedbackState.DELETED,r.state());assertEquals(0,r.provider.calls.get())
        }
    }
}
