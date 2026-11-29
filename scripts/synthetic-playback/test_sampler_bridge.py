import unittest,tempfile,pathlib,json,hashlib,os,threading
from af_sampler import Sampler
class Bridge(unittest.TestCase):
 def fixture(self,root):
  p=root/'port.py';p.write_text("def sample(sh,pid):\n return {'tracks':[{'track':7,'rate':24000,'server_frame':123,'underrun':0,'active':True,'household_text':'DO_NOT_EXPORT'}]}\ndef mic():\n raise AssertionError('must not call')\n")
  cfg=root/'cfg.json';cfg.write_text(json.dumps(dict(preflight_path=str(p),preflight_sha256=hashlib.sha256(p.read_bytes()).hexdigest(),working_directory=os.getcwd())))
  return Sampler(cfg,'OFFLINE','r',root/'log',root/'samples')
 def test_real_pinned_interface_no_mic_and_raw_filter(self):
  with tempfile.TemporaryDirectory()as t:
   s=self.fixture(pathlib.Path(t));s.identity=lambda pid:'123';r=s.once(dict(case='normal',pid=42));self.assertEqual(r['status'],'observed');self.assertEqual(r['tracks'][0]['track'],7);self.assertNotIn('household_text',str(r));self.assertEqual(r['os_app_track_crosswalk'],'unknown')
 def test_partial_line_and_summary_close_context(self):
  with tempfile.TemporaryDirectory()as t:
   root=pathlib.Path(t);s=self.fixture(root);s.log.write_text('INSTRUMENTATION_STATUS: synthetic_playback='+json.dumps(dict(run='r',case='normal',kind='case_begin',pid=42))+'\n'+'INSTRUMENTATION_STATUS: synthetic_playback={')
   self.assertEqual(s.context()['case'],'normal');s.log.write_text('INSTRUMENTATION_STATUS: synthetic_playback='+json.dumps(dict(run='r',case='normal',kind='summary'))+'\n');self.assertIsNone(s.context())
 def test_bad_pin_never_executes(self):
  with tempfile.TemporaryDirectory()as t:
   root=pathlib.Path(t);s=self.fixture(root);cfg=root/'cfg.json';v=json.loads(cfg.read_text());v['preflight_sha256']='0'*64;cfg.write_text(json.dumps(v))
   with self.assertRaisesRegex(ValueError,'MAC_PORT_PIN'):Sampler(cfg,'OFFLINE','r',root/'l',root/'o')
 def test_cross_case_sample_never_relabelled(self):
  with tempfile.TemporaryDirectory()as t:
   root=pathlib.Path(t);s=self.fixture(root);ctx=iter([dict(case='normal',pid=42),dict(case='short_write',pid=42)]);s.context=lambda:next(ctx)
   def once(context):s.stop.set();return dict(status='observed',tracks=[dict(track=7)])
   s.once=once;s.loop();r=json.loads(s.out.read_text());self.assertEqual(r['status'],'unknown');self.assertEqual(r['error'],'CASE_WINDOW_CHANGED');self.assertNotIn('tracks',r)
if __name__=='__main__':unittest.main()
