import runpy
from pathlib import Path

reader = runpy.run_path(str(Path(__file__).with_name("read-retire-cause.py")))
row = ("mono_ms=123 stage=RUNTIME_TRANSPORT_RETIRE source=NONE activity=1 transport=0 capture=1 "
       "scope_known=true wire=NONE point=NONE retire_cause=SESSION_EXPIRED technical_reason=NONE")
parse = reader["parse"]
for cause in reader["CAUSES"] - {"TECHNICAL"}:
    assert parse(row.replace("SESSION_EXPIRED", cause))["retire_cause"] == cause
for reason in reader["FAULTS"]:
    assert parse(row.replace("SESSION_EXPIRED", "TECHNICAL").replace("reason=NONE", "reason=" + reason))
for bad in ("SESSION_EXPIRED arbitrary=text", "TECHNICAL", "UNKNOWN"):
    assert parse(row.replace("SESSION_EXPIRED", bad)) is None
assert parse(row + " private=secret") is None
assert parse(row.replace("reason=NONE", "reason=NETWORK")) is None
assert parse(row.replace("activity=1", "activity=0")) is None
assert parse(row.replace("capture=1", "capture=9223372036854775808")) is None
print("retirement reader: all caller and fault enums, invalid scopes and unexpected fields checked")
