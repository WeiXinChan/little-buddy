package com.littlebuddy.v2

import org.json.JSONObject

/** Memory-only offer2 capability; never log the ticket or scope strings. */
internal class OriginalContinuation(private val boot:()->Long) {
    private class Offer(val token:String,val scope:ManagementScope,val binding:Binding?,val deadline:Long,val phase:String,val anchor:Long) {
        var end=0L;var heard=0L
    }
    class Accepted(val binding:Binding?,val head:Long,val nextSequence:Long,val nextAck:Long,val deadline:Long,val phase:String,val revision:Long)
    private var offer:Offer?=null
    private var pending:Offer?=null
    private var usedSession:String?=null;private var usedRevision=-1L;private var usedAnchor=-1L
    private var ceilingSession:String?=null;private var ceilingRevision=-1L;private var ceilingAnchor=-1L;private var ceiling=Long.MAX_VALUE
    var followingRevision:Long?=null;private set
    val waiting get()=pending!=null
    val deadline get()=pending?.deadline ?: offer?.deadline ?: 0L
    val phase get()=pending?.phase ?: offer?.phase
    val freezesInput get()=followingRevision!=null || offer?.phase=="probe"
    fun discardOffer(){offer=null}
    fun finish(){offer=null;pending=null}
    fun clear(){finish();followingRevision=null}
    fun reset(){clear();usedSession=null;usedRevision=-1;usedAnchor=-1;ceilingSession=null;ceilingRevision=-1;ceilingAnchor=-1;ceiling=Long.MAX_VALUE}
    private fun number(e:JSONObject,name:String,minimum:Long=0):Long {
        val value=e.get(name);require(value is Int || value is Long)
        return (value as Number).toLong().also{require(it in minimum..Int.MAX_VALUE.toLong())}
    }
    private fun spent(scope:ManagementScope,anchor:Long)=usedSession==scope.session && usedRevision==scope.revision && usedAnchor==anchor
    fun checkpoint(e:JSONObject,scope:ManagementScope,binding:Binding?,requestDeadline:Long,anchor:Long) {
        offer=null
        if(!e.has("r11_ticket") && !e.has("r11_wait_ms"))return
        val token=e.get("r11_ticket");require(token is String && token.matches(Regex("[A-Za-z0-9_-]{43}")))
        val wait=number(e,"r11_wait_ms");require(wait in 1..15000)
        val phase=e.getString("r11_phase");require(phase in setOf("probe","endpoint","decision","open","bound"))
        require(e.getString("session")==scope.session && number(e,"turn")==scope.turn && number(e,"epoch")==scope.epoch && number(e,"revision")==scope.revision)
        if(phase !in setOf("probe","bound"))return // Other receive/send gaps remain deliberately non-resumable.
        if(phase=="probe")require(binding==null && number(e,"stream",-1)==-1L && number(e,"head")==0L)
        else require(binding!=null && number(e,"stream")==binding.stream.toLong())
        val priorDeadline=if(ceilingSession==scope.session && ceilingRevision==scope.revision && ceilingAnchor==anchor)ceiling else Long.MAX_VALUE
        val until=minOf(requestDeadline,boot()+wait,priorDeadline)
        ceilingSession=scope.session;ceilingRevision=scope.revision;ceilingAnchor=anchor;ceiling=until
        if(spent(scope,anchor) || until<=boot())return
        offer=Offer(token,scope,binding,until,phase,anchor)
    }
    /** Control sent after a checkpoint is ambiguous until another checkpoint confirms it. */
    fun sent(kind:String){if(kind in setOf("advance","seal","stop","bind","end","suspend","resume_noise","management_pause","management_resume"))offer=null}
    fun queued(binding:Binding,end:Long){offer?.takeIf{it.binding==binding}?.let{require(end>it.end);it.end=end}}
    fun heard(ack:PlaybackAck){offer?.takeIf{it.binding==ack.binding}?.let{require(ack.head>=it.heard && ack.head<=it.end);it.heard=ack.head}}
    fun canBegin(scope:ManagementScope?,binding:Binding?)=offer?.let{!waiting && it.scope==scope && it.binding==binding && !spent(it.scope,it.anchor) && boot()<it.deadline}==true
    fun begin(scope:ManagementScope?,binding:Binding?,actualHead:Long):JSONObject? {
        val current=offer ?: return null
        if(!canBegin(scope,binding) || actualHead!=current.heard || (actualHead==0L && current.end>0))return null
        offer=null;pending=current;usedSession=current.scope.session;usedRevision=current.scope.revision;usedAnchor=current.anchor
        return JSONObject().put("v",2).put("type","resume").put("ticket",current.token).put("released",true)
            .put("session",current.scope.session).put("turn",current.scope.turn).put("epoch",current.scope.epoch)
            .put("revision",current.scope.revision).put("phase",current.phase).put("stream",current.binding?.stream ?: -1).put("head",actualHead)
    }
    fun accepted(e:JSONObject,sentSequence:Long,sentAck:Long):Accepted {
        val current=checkNotNull(pending);require(boot()<current.deadline)
        require(e.keys().asSequence().toSet()==setOf("v","type","session","turn","epoch","revision","stream","head","phase","next_seq","next_ack_seq"))
        require(number(e,"v")==2L && e.getString("type")=="resumed" && e.getString("session")==current.scope.session && e.getString("phase")==current.phase &&
            number(e,"turn")==current.scope.turn && number(e,"epoch")==current.scope.epoch && number(e,"revision")==current.scope.revision &&
            number(e,"stream",-1)==(current.binding?.stream?.toLong() ?: -1L) && number(e,"head")==current.heard)
        val seq=number(e,"next_seq");val ack=number(e,"next_ack_seq");require(seq<=sentSequence && ack<=sentAck)
        if(current.binding==null)require(ack==0L)
        pending=null;followingRevision=current.scope.revision
        return Accepted(current.binding,current.heard,seq,ack,current.deadline,current.phase,current.scope.revision)
    }
}
