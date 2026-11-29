"""Filter private V2PinInitDiag (-v raw) offline; keep only known scalar rows."""
import json
import re
import sys


def decode(line):
    prefix = r'mono_ms=(\d{1,16}) stage=WAKE_INPUT_'
    scope = r' activity=(\d{1,16}) transport=(\d{1,16}) capture=(\d{1,16})'
    for stage, tail, names in (
        ('SOURCE', r' tail=(\d{1,16}) source=(cached_positive|cached_negative|first_live_positive) offset=(-1|\d{1,16})', ('tail', 'source', 'offset')),
        ('DECISION', r' epoch=(\d{1,16}) revision=(\d{1,16}) cause=(empty|simple|meaning|unknown)', ('epoch', 'revision', 'cause')),
    ):
        m = re.fullmatch(prefix + stage + scope + tail, line.strip(), re.ASCII)
        if m:
            return dict(stage=stage, **{k: v if k in ('source', 'cause') else int(v) for k, v in zip(('mono_ms', 'activity', 'transport', 'capture', *names), m.groups())})


if __name__ == '__main__':
    for line in sys.stdin:
        row = decode(line)
        if row is not None:
            print(json.dumps(row))
