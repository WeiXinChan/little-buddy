import unittest,tempfile,pathlib,types,zipfile,json,hashlib,subprocess
from unittest.mock import patch
from test_oracle import fixture
import run_usb
class Wrapper(unittest.TestCase):
 def exercise(self,raise_start=False,cleanup_fail=False):
  with tempfile.TemporaryDirectory()as t:
   d=pathlib.Path(t);apk=d/'target.apk';test=d/'test.apk';
   with zipfile.ZipFile(test,'w'):pass
   (d/'build-receipt.json').write_text(json.dumps(dict(test_apk_sha256=hashlib.sha256(test.read_bytes()).hexdigest())))
   with zipfile.ZipFile(apk,'w')as z:z.writestr('assets/v2-source-inventory.json','{}')
   h=hashlib.sha256(apk.read_bytes()).hexdigest();sign='a'*64
   (d/'source-contract.json').write_text(json.dumps(dict(target_apk_sha256=h,signer_sha256=sign,production_files={})))
   args=types.SimpleNamespace(enable=True,serial='offline',run='offline',target_apk=apk,test_apk=test,apksigner='SIGNER',aapt='AAPT',device_lock=str(d/'LOCK'),out=str(d/'out'),mac_port='offline')
   commands=[]
   def command(cmd,timeout=15):
    commands.append(cmd)
    if cmd[0]=='SIGNER':return 'Signer #1 certificate SHA-256 digest: '+sign
    if cmd[:3]==['AAPT','dump','badging']:return "package: name='com.littlebuddy.sim.v2.test'"
    if cmd[:3]==['AAPT','dump','xmltree']:return 'android:targetPackage="com.littlebuddy.sim.v2"'
    if cmd[3:6]==['shell','pm','path']:return 'package:/FAKE/base.apk\n'
    if cmd[3:5]==['shell','sha256sum']:return h+' /FAKE/base.apk'
    if cmd[3:7]==['shell','pm','list','packages']:return ''
    if cmd[3]=='install':return 'Success'
    if cmd[3]=='uninstall':return 'Failure'if cleanup_fail else'Success'
    raise AssertionError(cmd)
   def instrument(cmd,stdout,**kw):
    self.assertEqual(cmd[3:6],['shell','am','instrument'])
    for r in fixture():stdout.write('INSTRUMENTATION_STATUS: synthetic_playback='+json.dumps(r)+'\n')
    stdout.write('OK (1 test)\n');stdout.flush();return subprocess.CompletedProcess(cmd,0,stderr='')
   class Sampler:
    error=None
    def __init__(self,*a):self.path=d/'out/audio-flinger.jsonl'
    def start(self):
     if raise_start:raise ValueError('SIMULATED_OBSERVER_FAILURE')
     self.path.write_text(''.join(json.dumps(dict(status='observed',case=m))+'\n'for m in run_usb.MODES))
    def close(self):pass
   with patch.object(run_usb,'ROOT',d),patch.object(run_usb,'run',side_effect=command),patch.object(run_usb,'Sampler',Sampler),patch.object(run_usb.subprocess,'run',side_effect=instrument):
    result=run_usb.execute(args)
   self.assertFalse((d/'LOCK').exists());self.assertTrue((d/'out/receipt.json').exists());self.assertTrue(any(c[3]=='uninstall'for c in commands if len(c)>3))
   self.assertFalse(any('RECORD_AUDIO'in ' '.join(c)or'clear'in c for c in commands));return result
 def test_end_to_end_fixture_no_device(self):self.assertEqual(self.exercise()['status'],'PASS_DIGITAL_CONTROLS_ONLY')
 def test_start_failure_cleans_own_test_package(self):self.assertEqual(self.exercise(raise_start=True)['status'],'FAIL')
 def test_cleanup_failure_not_green(self):self.assertEqual(self.exercise(cleanup_fail=True)['status'],'FAIL')
if __name__=='__main__':unittest.main()
