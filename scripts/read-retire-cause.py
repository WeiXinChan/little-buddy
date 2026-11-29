"""Project bounded retirement messages from adb logcat -v raw -s V2PinInitDiag (stdin)."""
import json
import re
import sys

CAUSES = set("""PAUSE FOCUS_LOSS DESTROY PERMISSION_DENIED MANAGEMENT_RETURN MANAGEMENT_DEAD
    SECURITY_REVOKED EXIT_CAPTURE_FAILURE SESSION_END SESSION_EXPIRED DURATION_LIMIT INPUT_WAIT
    TECHNICAL LOCAL_HELP""".split())
FAULTS = set("""OTHER_ERROR SSH_ERROR RELEASE_FAILED CAPTURE_FAILED NETWORK CLOSED INCOMPATIBLE
    PROTOCOL_FAILED""".split())
ROW = re.compile(
    r"mono_ms=([0-9]{1,19}) stage=RUNTIME_TRANSPORT_RETIRE source=NONE "
    r"activity=([0-9]{1,19}) transport=([0-9]{1,19}) capture=([0-9]{1,19}) "
    r"scope_known=true wire=NONE point=NONE retire_cause=([A-Z_]+) technical_reason=([A-Z_]+)"
)


def parse(line):
    match = ROW.fullmatch(line.rstrip("\r\n")) if len(line) <= 512 else None
    if not match:
        return None
    mono, activity, transport, capture = map(int, match.group(1, 2, 3, 4))
    cause, fault = match.group(5, 6)
    if not activity or max(mono, activity, transport, capture) >= 2**63 or cause not in CAUSES:
        return None
    if (cause == "TECHNICAL" and fault not in FAULTS) or (cause != "TECHNICAL" and fault != "NONE"):
        return None
    return dict(stage="RUNTIME_TRANSPORT_RETIRE", mono_ms=mono, activity=activity,
                transport=transport, capture=capture, retire_cause=cause, technical_reason=fault)


if __name__ == "__main__":
    for message in sys.stdin:
        event = parse(message)
        if event:
            print(json.dumps(event))
