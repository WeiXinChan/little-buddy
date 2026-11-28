"""Authenticated V2-only endpoint. Construct explicitly; never modifies V1."""
import hmac
import logging
import asyncio
import time
from http import HTTPStatus
from websockets.asyncio.server import serve
from backend.v2.voice import VoicePeer
from backend.v2.continuation import Continuation


def voice_server(host, port, tls, token, providers, policy, *, expires_at=None, clock=time.time, feedback=None, failure_observation=None, stream_asr=False, animal_cards_enabled=False, wide_audio_window=False, fixed_solo_greeting=False, continuation=False):
    if tls is None or not isinstance(token, str) or not 32 <= len(token) <= 256 or not token.isascii() or not token.isalnum():
        raise ValueError('TLS and random device credential required')
    active = False
    link = None
    handshaking = False
    logger = logging.Logger('little_buddy.v2')
    logger.addHandler(logging.NullHandler())

    async def authenticate(socket, request):
        if request.path != '/v2/voice' and not (feedback is not None and request.path == '/v2/feedback'):
            return socket.respond(HTTPStatus.NOT_FOUND, 'not found\n')
        values = request.headers.get_all('Authorization')
        if ((expires_at is not None and clock()>=expires_at) or len(values) != 1 or
                not hmac.compare_digest(values[0].encode(), ('Bearer ' + token).encode())):
            return socket.respond(HTTPStatus.UNAUTHORIZED, 'unauthorized\n')

    async def handler(socket):
        nonlocal active,link,handshaking
        if socket.request.path == '/v2/feedback':
            try:
                if expires_at is None:await feedback.run(socket)
                else:
                    async with asyncio.timeout(max(0,expires_at-clock())):await feedback.run(socket)
            except TimeoutError:await socket.close(1008,'device credential expired')
            except Exception:await socket.close(1011,'feedback closed')
            return
        modes=socket.request.headers.get_all('X-R11')
        if modes in (['resume'],['resume2']) and continuation:
            if handshaking or link is None:
                await socket.close(1008,'continuation closed')
                return
            current=link
            handshaking=True
            try:
                try:
                    async with asyncio.timeout(1):
                        raw=await socket.recv()
                        ok=(current is link and current.version==(2 if modes==['resume2'] else 1)
                            and (expires_at is None or clock()<expires_at) and await current.resume(socket,raw))
                finally:handshaking=False
                if ok:await socket.wait_closed()
            finally:await socket.close(1008,'continuation closed')
            return
        if modes and modes not in (['offer'],['offer2']):
            await socket.close(1008,'unsupported continuation')
            return
        if active:
            await socket.close(1013, 'busy')
            return
        active = True
        options={}
        if fixed_solo_greeting:options['fixed_solo_greeting']=True
        if wide_audio_window:options['wide_audio_window']=True
        if animal_cards_enabled:options['animal_cards_enabled']=True
        if stream_asr:options['stream_asr']=True
        link = Continuation(socket,2 if modes==['offer2'] else 1) if continuation and modes in (['offer'],['offer2']) else None
        peer = VoicePeer(link or socket, providers, policy, **options)
        if link is not None:
            link.peer=peer
            peer.continuation=link
        if failure_observation is not None:
            try:failure_observation.attach(peer)
            except BaseException:pass
        try:
            if expires_at is None:await peer.run()
            else:
                async with asyncio.timeout(max(0,expires_at-clock())):await peer.run()
        except TimeoutError:
            await socket.close(1008,'device credential expired')
        except Exception:
            await socket.close(1011, 'voice closed')
        finally:
            if link is not None:
                try:await link.close()
                finally:link=None
            # An unconfirmed native/provider release disables this server instance.
            if not peer.quarantined:
                active = False
    return serve(handler, host, port, ssl=tls, process_request=authenticate,
                 max_size=400000 if feedback is not None else 16000, max_queue=4, write_limit=16000,close_timeout=1, logger=logger)
