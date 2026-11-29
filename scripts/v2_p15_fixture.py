"""Run the scalar-only offline accounting fixture: python3 -m scripts.v2_p15_fixture."""
from collections import Counter, defaultdict
from fractions import Fraction
import json

from scripts.v2_synthetic_receipts import Attempt


def union_ms(intervals):
    """Verified effective interaction spans on one fixture monotonic clock."""
    total = end = 0
    for start, stop in sorted(intervals):
        if not 0 <= start < stop:
            raise ValueError('invalid interval')
        total += max(0, stop - max(end, start))
        end = max(end, stop)
    return total


def reconcile(rows, dispatch):
    roles = defaultdict(Counter)
    meters = {}
    seen = {}
    for row in rows:
        key = row['request_id']
        if key in seen:
            if row != seen[key]:
                raise ValueError('conflicting receipt')
            continue
        seen[key] = row
        event = dispatch[key]
        if (row['run_id'], row['attempt_id']) != event['owner']:
            raise ValueError('wrong attempt')
        role = event['role']
        counts = roles[role]
        counts[row['status']] += 1
        parent = event['retry_of']
        if parent is not None:
            original = dispatch[parent]
            if original['owner'] != event['owner'] or original['role'] != role or original['stop'] > event['start']:
                raise ValueError('invalid retry')
            counts['retries'] += 1
        fields = {'llm': ('prompt_tokens', 'completion_tokens'),
                  'asr': ('asr_billed_seconds',),
                  'tts': ('tts_unicode_characters', 'tts_billed_characters')}[row['kind']]
        for field in fields:
            meter = meters.setdefault(role + '.' + field, dict(observed_sum=None, missing=0))
            value = row[field]
            if value is None:
                meter['missing'] += 1
            elif type(value) is int and value >= 0:
                meter['observed_sum'] = (meter['observed_sum'] or 0) + value
            else:
                raise ValueError('invalid scalar')
    if seen.keys() != dispatch.keys():
        raise ValueError('missing terminal receipt')
    return dict(roles=dict(roles), meters=meters)


def fixture():
    attempt = Attempt('offline-p15', 1, '')
    dispatch = {}

    def add(role, kind, times, status, retry_of=None, **units):
        row = attempt.start(kind, 'fixture')
        dispatch[row['request_id']] = dict(owner=(row['run_id'], row['attempt_id']), role=role,
                                           start=times[0], stop=times[1], retry_of=retry_of)
        row.update(status=status, **units)
        return row['request_id']

    add('asr', 'asr', (0, 300), 'completed')
    first = add('plan', 'llm', (300, 500), 'failed', prompt_tokens=5)
    add('facts', 'llm', (300, 750), 'completed', prompt_tokens=7, completion_tokens=2)
    add('plan', 'llm', (510, 700), 'completed', first, prompt_tokens=11, completion_tokens=3)
    add('whole', 'llm', (710, 800), 'completed', prompt_tokens=13, completion_tokens=1)
    add('segment', 'llm', (805, 850), 'cancelled')
    # Another attempt delivered audio; the cancelled segment produced none.
    attempt_one = attempt.requests
    attempt = Attempt('offline-p15', 2, '')
    add('tts', 'tts', (1000, 1600), 'completed', tts_unicode_characters=6)
    rows = attempt_one + attempt.requests
    report = reconcile([*reversed(rows), rows[0]], dispatch)
    # Explicitly synthetic settlement, integer fen; no entitlement inferred.
    effective = union_ms([(1000, 1400), (1300, 1600)])
    gross_fen, applied_credit_fen, net_fen = 5, 2, 3
    assert gross_fen - applied_credit_fen == net_fen
    report.update(source='offline_fixture', distinct_requests=len(dispatch),
                  submitted_asr_seconds=float(Fraction(49413, 16000)),
                  effective_ms=effective, wall_ms=2000, fixture_gross_fen=gross_fen,
                  fixture_applied_credit_fen=applied_credit_fen, fixture_invoice_fen=net_fen,
                  fixture_cny_per_effective_hour=float(Fraction(net_fen * 36000, effective)),
                  actual_invoice_cny=None, actual_free_deduction=None,
                  actual_cny_per_effective_hour=None)
    return report


if __name__ == '__main__':
    print(json.dumps(fixture(), sort_keys=True, indent=2))
