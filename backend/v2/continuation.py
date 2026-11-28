"""One volatile transport handoff for the already authenticated device endpoint."""
import asyncio
import base64
import hmac
import json
import secrets

from websockets.exceptions import ConnectionClosedError


class ContinuationClosed(Exception):
    pass


class Continuation:
    def __init__(self, socket, version):
        self.socket = socket
        self.version = version
        self.peer = None
        self.ticket = self.owner = self.phase = self.spent_request = None
        self.deadline = self.boundary = 0
        self.deadline_key = None
        self.attached = asyncio.Event()
        self.attached.set()
        self.dead = False
        self.resumed_request = None
        self.packets = {}  # subset of Session.pending, <=4 frames of <=4800 bytes

    def request_key(self):
        p=self.peer
        return (p.input_budget,p.input_budget.anchor,p.revision)

    def scope(self):
        p = self.peer
        s = p.session
        return (s.session, s.connection, s.turn, p.epoch, p.revision, s.private_mode,
                s.output, s.player, s.stream, p.input_budget,p.input_budget.anchor)

    def valid(self):
        p = self.peer
        s = p.session
        if (self.dead or p.closed or p.quarantined or p.waiting_wake or s.management_paused
                or s.private_mode or p.prepared_visual or p.display_scope or self.owner!=self.scope()
                or s.clock()>=self.deadline or not s._live() or s.response_expired):
            return False
        if self.phase in ('probe','endpoint'):
            return p.awaiting_input and bool(p.capture) and p.recognition_handoff is None
        if self.phase=='decision':return p.prepared is not None
        if self.phase=='open':return p.generation is not None and not p.generation.done() and s.player is None
        return (self.phase=='bound' and not p.suspended and not p.capture and not p.awaiting_input
                and s._output_live() and p.generation is not None and not p.generation.done())

    def invalidate(self):
        self.ticket = self.owner = self.phase = None
        self.packets.clear()
        self.attached.set()

    def cancel(self):
        if self.owner:self.spent_request=self.request_key()
        self.invalidate()

    def issue(self,phase,e):
        p=self.peer;s=p.session
        original=p.input_budget.deadline
        if not original or s.private_mode or s.management_paused or p.prepared_visual:return
        self.phase=phase
        self.owner=self.scope()
        prior=self.deadline if self.deadline_key==self.request_key() else original
        if self.deadline_key!=self.request_key():self.ticket=None
        self.deadline_key=self.request_key()
        self.deadline=min(prior,original,s.expires,s.heartbeat_deadline)
        if s.deadline and phase in ('open','bound'):self.deadline=min(self.deadline,s.deadline)
        # A transition never authorizes a second reconnect.
        if self.spent_request==self.request_key() or self.deadline<=s.clock():return
        if not self.ticket:self.ticket=secrets.token_urlsafe(32)
        e.update(r11_ticket=self.ticket,r11_wait_ms=max(0,int((self.deadline-s.clock())*1000)))
        if self.version==2:
            e.update(r11_phase=phase,session=s.session,turn=s.turn,epoch=p.epoch,revision=p.revision)

    async def probe(self):
        if self.version!=2:return
        p=self.peer
        if p.session.pending or p.session.private_mode or (p.generation and not p.generation.done()):return
        e=dict(v=2,type='r11_pending',stream=-1,head=0)
        self.issue('probe',e)
        if self.ticket:await self.socket.send(json.dumps(e))

    def proof(self):
        p=self.peer;s=p.session
        return dict(session=s.session,turn=s.turn,epoch=p.epoch,revision=p.revision,
                    stream=s.stream if self.phase=='bound' else -1,head=s.head if self.phase=='bound' else 0)

    def replayable(self):
        s=self.peer.session
        if self.phase!='bound':return not s.pending
        if self.version==1:return not s.pending and s.head==s.sent_end==self.boundary
        if s.pending and not s.head:return False  # no verified playback evidence for outstanding packets
        cursor=s.head
        for item in s.pending:
            pkt=self.packets.get(item.name)
            if (pkt is None or item.effect or not pkt['start']<=cursor<pkt['end']==item.end):
                return False
            cursor=item.end
        return cursor==s.sent_end

    def check_deadline(self):
        if (self.owner is not None and self.spent_request==self.request_key() and
                self.peer.session.clock()>=self.deadline):raise ContinuationClosed()

    def validate_event(self,event):
        # A resumed logical request may finish the existing control sequence. It
        # may never upload another snapshot to the operation already in flight.
        if (self.resumed_request==self.request_key() and event['epoch']==self.peer.epoch
                and event['type'] in ('input','probe','wake','wake_solo')):
            raise ContinuationClosed()

    async def recv(self):
        try:
            raw=await self.socket.recv()
        except ConnectionClosedError as exc:
            if (exc.rcvd is not None or exc.sent is not None or not self.ticket or
                    not self.valid() or not self.replayable()):raise
            self.socket=None
            self.attached.clear()
            await self.wait_attached()
            raw=await self.socket.recv()
        self.check_deadline()
        return raw

    async def wait_attached(self):
        if self.socket is None:
            async with asyncio.timeout(max(0.,self.deadline-self.peer.session.clock())):
                await self.attached.wait()
            if self.socket is None or not self.valid():raise ContinuationClosed()

    async def before_audio(self):
        await self.wait_attached()
        self.check_deadline()

    async def send(self,raw):
        e=json.loads(raw);kind=e['type'];p=self.peer;s=p.session
        if kind=='bound':
            self.boundary=0
            self.packets.clear()
            self.issue('bound',e)
        elif self.version==2 and kind in ('endpoint','decision','open'):
            if ((kind=='endpoint' and (self.phase!='probe' or e.get('completion')!='complete' or not p.analysis or p.analysis[3]!='new_turn'))
                    or (kind=='decision' and e.get('meaning')!='new_turn')):
                self.invalidate()
            else:self.issue(kind,e)
        elif kind=='audio' and self.owner==self.scope():
            last=s.pending[-1]
            e['r11_sentence_end']=bool(last.public)
            if last.public:self.boundary=last.end
            if self.version==2:
                live={item.name for item in s.pending}
                self.packets={k:v for k,v in self.packets.items() if k in live}
                self.packets[last.name]=e
        elif kind in ('failure','session_end','reply_end','revoke','management_state') or kind in ('hide','reveal') or kind.startswith('image'):
            self.invalidate()
        if self.socket is None:
            self.invalidate()
            raise ContinuationClosed()
        try:await self.socket.send(json.dumps(e))
        except ConnectionClosedError as exc:
            # A write can race the receiver observing the reset. The sole copy
            # is still represented in Session.pending. Never re-run synthesis.
            if (kind!='audio' or self.version!=2 or exc.rcvd is not None or exc.sent is not None
                    or not self.ticket or not self.valid() or not self.replayable()):raise

    async def resume(self,socket,raw):
        if not isinstance(raw,str) or len(raw)>1024:return False
        def unique(pairs):
            d=dict(pairs)
            if len(d)!=len(pairs):raise ValueError()
            return d
        try:e=json.loads(raw,object_pairs_hook=unique)
        except (ValueError,RecursionError):return False
        if (type(e) is not dict or type(e.get('ticket')) is not str or not e['ticket'].isascii()
                or not self.ticket or not hmac.compare_digest(e['ticket'],self.ticket)):return False
        if self.socket is not None or self.spent_request==self.request_key():return False
        self.spent_request=self.request_key()
        self.ticket=None
        s=self.peer.session
        proof=self.proof()
        if self.version==2:proof['phase']=self.phase
        if (self.peer.input_budget.read_retry_revision==self.peer.revision or s.retry_used
                or not self.valid() or not self.replayable()
                or set(e)!=set(proof)|{'v','type','ticket','released'}
                or type(e['v']) is not int or e['v']!=2 or e['type']!='resume' or e['released'] is not True
                or any(type(e[k]) is not type(v) or e[k]!=v for k,v in proof.items())):
            self.invalidate()
            return False
        self.peer.input_budget.read_retry_revision=self.peer.revision
        try:
            async with asyncio.timeout(min(1.,max(0.,self.deadline-s.clock()))):
                await socket.send(json.dumps(dict(v=2,type='resumed',**proof,next_seq=self.peer.sequence+1,
                                                  next_ack_seq=s.tasks.get('ack',-1)+1 if self.phase=='bound' else 0)))
                cursor=proof['head']
                for item in s.pending:
                    if not self.valid():return False
                    pkt=self.packets[item.name]
                    offset=2*(cursor-pkt['start'])
                    frame=dict(pkt,start=cursor,pcm=base64.b64encode(base64.b64decode(pkt['pcm'])[offset:]).decode())
                    await socket.send(json.dumps(frame))
                    cursor=pkt['end']
            if not self.valid():return False
            self.socket=socket
            self.resumed_request=self.request_key()
            return True
        finally:self.attached.set()

    async def close(self,*args):
        self.dead=True
        self.invalidate()
        if self.socket is not None:await self.socket.close(*args)
