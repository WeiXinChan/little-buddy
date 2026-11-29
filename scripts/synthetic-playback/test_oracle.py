import unittest,copy,types
from unittest.mock import patch
from oracle import *
from run_usb import execute,extract
from af_sampler import Sampler

def fixture():
 rows=[]
 for mode in MODES:
  p=payload(mode);rows.append(dict(run='offline',case=mode,kind='summary',pid=42,reference_sha256=sha(reference()),accepted_sha256=sha(p),accepted_frames=len(p),expected_frames=24000,pcm_matches=sha(p)==sha(reference()),head=len(p),ack_head=len(p),release_confirmed=True,native_track=1,counter_calibration='detected',injected_gap_ms=300 if mode=='interior_supply_gap'else 0))
  for start in range(0,len(p),120):
   n=min(120,len(p)-start);rows.append(dict(run='offline',case=mode,kind='write',packet=start//960,offset=start%960,requested=min(960-start%960,len(p)-start),offered=n,accepted=n,cumulative=start+n,head=start,before_boot=start,after_boot=start,accepted_sha256=sha(p[start:start+n])))
  for phase in ('TRACK_BUILT','TRACK_PLAY','TRACK_CONTENT_END','TRACK_END','TRACK_RELEASE'):
   rows.append(dict(run='offline',case=mode,kind='metric',phase=phase,native_track=1,success=True))
  if mode=='interior_supply_gap':rows.append(dict(run='offline',case=mode,kind='metric',phase='TRACK_SUPPLY',native_track=1,success=True,supply_valid=True,delta=1,head_from=9600,head_to=9600,suspended=False,window_from=400,window_to=700))
 return rows
class Oracle(unittest.TestCase):
 @classmethod
 def setUpClass(cls):cls.good=fixture()
 def test_positive_all_cases(self):self.assertEqual(assess(self.good,'offline')['status'],'PASS_DIGITAL_CONTROLS_ONLY')
 def test_independent_reference(self):self.assertEqual(sha(reference()),'8bb882fe49ec5ffec2cf6998f48b06332560b288c7b621a4c1cbf68fccc4faf5')
 def test_no_data_unknown(self):self.assertEqual(assess([],'offline')['status'],'UNKNOWN')
 def test_full_head_wrong_pcm_fails(self):
  r=copy.deepcopy(self.good);r[0]['accepted_sha256']='0'*64;self.assertEqual(assess(r,'offline')['status'],'FAIL')
 def test_duplicate_write_fails(self):
  r=self.good+[next(x for x in self.good if x['kind']=='write')];self.assertEqual(assess(r,'offline')['status'],'FAIL')
 def test_missing_write_fails(self):
  r=copy.deepcopy(self.good);r.pop(1);self.assertEqual(assess(r,'offline')['status'],'FAIL')
 def test_request_not_actual_count(self):
  r=copy.deepcopy(self.good);r[1]['cumulative']=r[1]['requested'];self.assertEqual(assess(r,'offline')['status'],'FAIL')
 def test_missing_release_not_pass(self):
  r=[x for x in self.good if not(x.get('case')=='normal'and x.get('phase')=='TRACK_RELEASE')];self.assertEqual(assess(r,'offline')['status'],'FAIL')
 def test_tail_counter_not_interior(self):
  r=copy.deepcopy(self.good);e=next(x for x in r if x.get('phase')=='TRACK_SUPPLY');e.update(head_from=24000,head_to=24000);self.assertEqual(assess(r,'offline')['status'],'UNKNOWN')
 def test_absent_counter_not_zero(self):
  r=[x for x in self.good if x.get('phase')!='TRACK_SUPPLY'];self.assertEqual(assess(r,'offline')['status'],'UNKNOWN')
 def test_unobserved_hold_not_accepted(self):
  r=copy.deepcopy(self.good);next(x for x in r if x.get('case')=='interior_supply_gap'and x.get('kind')=='summary')['injected_gap_ms']=0;self.assertEqual(assess(r,'offline')['status'],'FAIL')
 def test_real_clock_overshoot_is_not_planned_exact_value(self):
  r=copy.deepcopy(self.good);next(x for x in r if x.get('case')=='interior_supply_gap'and x.get('kind')=='summary')['injected_gap_ms']=301;self.assertEqual(assess(r,'offline')['status'],'PASS_DIGITAL_CONTROLS_ONLY')
 def test_wrong_run_fails(self):self.assertEqual(assess(self.good,'other')['status'],'FAIL')
 def test_disabled_has_no_device_command(self):
  with patch('run_usb.run',side_effect=AssertionError('device called')):self.assertEqual(execute(types.SimpleNamespace(enable=False))['status'],'DISABLED')
 def test_extract_dedicated_only(self):self.assertEqual(extract('home text must not become evidence\n'),[])
 def test_sampler_read_failure_unknown(self):
  s=Sampler.__new__(Sampler);s.run='offline';s.identity=lambda _:(_ for _ in ()).throw(ValueError());r=s.once(dict(case='normal',pid=42));self.assertEqual(r['status'],'unknown');self.assertNotIn('tracks',r)
 def test_empty_track_not_observed(self):
  s=Sampler.__new__(Sampler);s.run='offline';s.identity=lambda _:'1';s.h={'sample':lambda sh,pid:{'tracks':[]}};s.sh=lambda *a:None
  self.assertEqual(s.once(dict(case='normal',pid=42))['status'],'unknown')
if __name__=='__main__':unittest.main()
