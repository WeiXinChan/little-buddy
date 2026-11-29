"""Scalar-only independent reference/write oracle. No mic, device, or arbitrary audio input."""
import hashlib,struct
MODES=('normal','short_write','reordered_pcm','missing_frames','interior_supply_gap','natural_tail')
def reference():
 x=4217;a=[]
 for _ in range(24000):
  x^=(x<<13)&0xffffffff;x^=x>>17;x^=(x<<5)&0xffffffff;x&=0xffffffff
  a.append(((x>>16)%12001)-6000)
 return a
def sha(a):return hashlib.sha256(struct.pack('<'+'h'*len(a),*a)).hexdigest()
def payload(mode):
 a=reference()
 if mode=='missing_frames':return a[:9600]+a[10080:]
 if mode=='reordered_pcm':return a[:9600]+a[10560:11520]+a[9600:10560]+a[11520:]
 return a
def assess(rows,run):
 errors=[];unknown=[];results=[]
 if not rows:return dict(status='UNKNOWN',errors=[],unknown=['no_data'],acoustics_verified=False)
 if any(r.get('run')!=run or r.get('case')not in MODES for r in rows):errors.append('RUN_CASE_SCOPE')
 for r in rows:
  if r.get('kind')=='error':errors.append(str(r.get('case'))+':EXPLICIT_CASE_FAILURE')
 for mode in MODES:
  group=[r for r in rows if r.get('case')==mode];summary=[r for r in group if r.get('kind')=='summary'];writes=[r for r in group if r.get('kind')=='write'];metrics=[r for r in group if r.get('kind')=='metric']
  if len(summary)!=1:unknown.append(mode+':missing_or_duplicate_summary');continue
  s=summary[0];p=payload(mode);cursor=0
  if s.get('pcm_matches')is not(sha(p)==sha(reference()))or s.get('expected_frames')!=24000:errors.append(mode+':DECLARED_REFERENCE_CONTRADICTION')
  if s.get('reference_sha256')!=sha(reference())or s.get('accepted_sha256')!=sha(p)or s.get('accepted_frames')!=len(p):errors.append(mode+':REFERENCE_OR_PAYLOAD_DIGEST')
  for w in writes:
   keys=('accepted','requested','offered','cumulative','before_boot','after_boot','packet','offset','head')
   if any(type(w.get(k))is not int for k in keys):errors.append(mode+':WRITE_SCHEMA');continue
   n=w['accepted']
   if not(0<=n<=w['offered']<=w['requested'] and w['after_boot']>=w['before_boot']>=0 and w['cumulative']==cursor+n and 0<=w['head']<=w['cumulative'] and w['packet']*960+w['offset']==cursor):errors.append(mode+':WRITE_LEDGER')
   if w.get('accepted_sha256')!=sha(p[cursor:cursor+n]):errors.append(mode+':WRITE_DIGEST')
   cursor+=n
  if cursor!=len(p):errors.append(mode+':MISSING_WRITES')
  if s.get('head')!=len(p)or s.get('ack_head')!=len(p)or s.get('release_confirmed')is not True:errors.append(mode+':HEAD_OR_RELEASE')
  for phase in ('TRACK_BUILT','TRACK_PLAY','TRACK_CONTENT_END','TRACK_END','TRACK_RELEASE'):
   v=[r for r in metrics if r.get('phase')==phase]
   if len(v)!=1 or v[0].get('native_track')!=s.get('native_track')or v[0].get('success')is not True:errors.append(mode+':'+phase)
  if mode=='short_write' and not any(0<w.get('accepted',0)<w.get('requested',0) for w in writes):errors.append('SHORT_WRITE_CONTROL_NOT_OBSERVED')
  if mode=='interior_supply_gap':
   if type(s.get('injected_gap_ms'))is not int or not 300<=s['injected_gap_ms']<15000:errors.append('SUPPLY_GAP_INJECTION_UNCONFIRMED')
   proven=[r for r in metrics if r.get('supply_valid')is True and type(r.get('delta'))is int and r['delta']>0 and type(r.get('head_from'))is int and 0<r['head_from']<=r.get('head_to',-1)<len(p) and r.get('suspended')is False and type(r.get('window_from'))is int and 0<=r['window_from']<=r.get('window_to',-1)]
   if not proven:unknown.append('INTERIOR_UNDERRUN_NOT_PROVEN')
  results.append(dict(case=mode,reference_pcm_match=sha(p)==sha(reference()),accepted_frames=len(p),declared_counter_calibration=s.get('counter_calibration'),acoustics_verified=False))
 return dict(ack_scope='local_PlaybackAck_callback_not_server_ack',attempted_cases=sorted({r.get('case')for r in rows if r.get('case')in MODES}),not_run_cases=[m for m in MODES if not any(r.get('case')==m for r in rows)],status='FAIL'if errors else'UNKNOWN'if unknown else'PASS_DIGITAL_CONTROLS_ONLY',errors=errors,unknown=unknown,cases=results,acoustics_verified=False,full_product_acceptance=False)
