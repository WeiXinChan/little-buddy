"""Isolated Beijing Realtime text adapter and bounded synthetic three-role probe."""
import argparse
import asyncio
import json
import os
from pathlib import Path
import time

from backend.v2.realtime_text import RealtimeText, ProtocolFault, require, MODEL
from backend.v2.voice import VoiceFault

from backend.dashscope import http_client
from backend.v2.companion import UnifiedProviders
from backend.v2.runtime import providers
from backend.v2.session import Session

async def run(ledger_path):
    async with http_client() as http:
        speech=providers(http,service_env='/etc/little-buddy-v2/service.env',
                         credential_directory='/etc/little-buddy-v2').speech
        with ledger_path.open('x') as ledger:
            def record(**fields):
                ledger.write(json.dumps(fields)+'\n')
                ledger.flush()
                os.fsync(ledger.fileno())
            admitted=set()
            def admit(action):
                require((stage,action) not in admitted,'duplicate_admission')
                admitted.add((stage,action))
                record(stage=stage,admit=action)
            record(model=MODEL,cap={'endpoint':1,'plan':1,'review':1},bill=None)
            p=UnifiedProviders(speech,RealtimeText(speech,admit,lambda **fields: record(stage=stage,**fields)))
            query='请介绍一下你自己。'
            context=Session(time.monotonic).context(query=query)
            stage='endpoint'
            try:
                async with asyncio.timeout(20):
                    verdict=await p.endpoint(query,context)
                    require(verdict==dict(completion='complete',meaning='new_turn'),'endpoint_verdict')
                    record(stage=stage,valid=True)
                    stage='plan'
                    plan=await p.plan(query,context)
                    require(plan['mode']=='chat' and not plan['tools'],'unexpected_plan')
                    record(stage=stage,valid=True)
                    stage='review'
                    verdict=await p.review(''.join(plan['sentences']),context)
                    record(stage=stage,safety=verdict.safety_allowed,quality=verdict.quality_allowed)
                    return int(not (verdict.safety_allowed and verdict.quality_allowed))
            except Exception as error:
                record(stage=stage,failure=str(error) if type(error) is ProtocolFault else error.code if isinstance(error,VoiceFault) else 'request_failed')
                return 1


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--verified-free-only-ledger',type=Path)
    args=parser.parse_args()
    if args.verified_free_only_ledger:
        raise SystemExit(asyncio.run(run(args.verified_free_only_ledger)))
    print('disabled; zero requests')
