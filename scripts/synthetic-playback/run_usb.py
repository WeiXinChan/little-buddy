#!/usr/bin/env python3
"""Explicit serial-only instrumentation; test APK only, no recording, app install/config or providers."""
import argparse,pathlib,json,hashlib,re,subprocess,time,threading,os,zipfile
from oracle import assess,MODES
from af_sampler import Sampler
ROOT=pathlib.Path(__file__).resolve().parent
PKG='com.littlebuddy.sim.v2';TESTPKG=PKG+'.test'
def run(cmd,timeout=15):
 p=subprocess.run(cmd,capture_output=True,text=True,timeout=timeout)
 if p.returncode:raise ValueError('COMMAND_FAILED')
 return p.stdout

def extract(text):
 rows=[]
 for line in text.splitlines():
  marker='INSTRUMENTATION_STATUS: synthetic_playback='
  if line.startswith(marker):
   r=json.loads(line[len(marker):])
   if len(line)>16384:raise ValueError('ROW_CAP')
   rows.append(r)
 if len(rows)>26000:raise ValueError('ROW_COUNT_CAP')
 return rows

def execute(a):
 if not a.enable:return dict(status='DISABLED',device_access=False)
 if not re.fullmatch('[A-Za-z0-9._:-]{1,100}',a.serial)or not re.fullmatch('[A-Za-z0-9_-]{1,64}',a.run):raise ValueError('SCOPE')
 contract=json.loads((ROOT/'source-contract.json').read_text());build=json.loads((ROOT/'build-receipt.json').read_text());apk=pathlib.Path(a.target_apk);test=pathlib.Path(a.test_apk)
 if hashlib.sha256(apk.read_bytes()).hexdigest()!=contract['target_apk_sha256']:raise ValueError('TARGET_APK_MISMATCH')
 with zipfile.ZipFile(apk)as z:
  inv=json.loads(z.read('assets/v2-source-inventory.json'))
  if any(inv.get(k)!=v for k,v in contract['production_files'].items()):raise ValueError('PLAYER_SOURCE_MISMATCH')
 if hashlib.sha256(test.read_bytes()).hexdigest()!=build['test_apk_sha256']:raise ValueError('TEST_APK_BUILD_MISMATCH')
 with zipfile.ZipFile(test)as z:
  if any(n.startswith('assets/')for n in z.namelist()):raise ValueError('TEST_ASSETS_NOT_ALLOWED')
 def fingerprint(p):
  out=run([a.apksigner,'verify','--print-certs',str(p)])
  m=re.findall(r'Signer #1 certificate SHA-256 digest: ([a-fA-F0-9]{64})',out)
  if len(m)!=1:raise ValueError('SIGNATURE_UNKNOWN')
  return m[0].lower()
 if fingerprint(apk)!=contract['signer_sha256']or fingerprint(test)!=contract['signer_sha256']:raise ValueError('TEST_TARGET_SIGNER_MISMATCH')
 badging=run([a.aapt,'dump','badging',str(test)])
 if not re.search(r"package: name='"+re.escape(TESTPKG)+r"'",badging):raise ValueError('TEST_PACKAGE')
 xml=run([a.aapt,'dump','xmltree',str(test),'AndroidManifest.xml'])
 if not re.search(r'android:targetPackage[^\n]*"'+re.escape(PKG)+r'"',xml):raise ValueError('INSTRUMENTATION_TARGET')
 lock=pathlib.Path(a.device_lock)
 if not lock.is_absolute():raise ValueError('LOCK_PATH')
 out=pathlib.Path(a.out);out.mkdir(exist_ok=False)
 lock.mkdir(mode=0o700) # Same device mutex used by Mac queue; never remove someone else's lock.
 wall_began=time.monotonic()
 receipt=dict(run=a.run,status='UNKNOWN',microphone_used=False,cloud_calls=0,target_apk_sha256=contract['target_apk_sha256'],test_apk_sha256=hashlib.sha256(test.read_bytes()).hexdigest(),forced_stop=False)
 test_installed=False;sampler=None
 adb=lambda *cmd,timeout=15:run(['adb','-s',a.serial,*cmd],timeout)
 try:
  paths=adb('shell','pm','path',PKG).strip().splitlines()
  if len(paths)!=1 or not paths[0].startswith('package:'):raise ValueError('INSTALLED_PACKAGE_SCOPE')
  installed=adb('shell','sha256sum',paths[0][8:]).split()[0]
  if installed!=contract['target_apk_sha256']:raise ValueError('INSTALLED_APK_MISMATCH')
  sampler=Sampler(a.mac_port,a.serial,a.run,out/'instrumentation-test-only.txt',out/'audio-flinger.jsonl')
  # Install only androidTest APK. Existing application/data/network/volume settings remain untouched.
  if adb('shell','pm','list','packages',TESTPKG).strip():raise ValueError('TEST_PACKAGE_ALREADY_PRESENT')
  if 'Success'not in adb('install','-r',str(test),timeout=40):raise ValueError('TEST_APK_INSTALL_FAILED')
  test_installed=True
  began=time.monotonic();output=None
  log=out/'instrumentation-test-only.txt';sampler.start()
  try:
   with log.open('w')as raw:
    p=subprocess.run(['adb','-s',a.serial,'shell','am','instrument','-w','-r','-e','class','com.littlebuddy.v2.SyntheticPlaybackInstrumentedTest','-e','syntheticRun',a.run,TESTPKG+'/com.littlebuddy.SimUiRunner'],stdout=raw,stderr=subprocess.PIPE,text=True,timeout=150)
   sampler.close();output=log.read_text()
   if len(output.encode())>8*1024*1024:raise ValueError('OUTPUT_CAP')
   # Log contains only this dedicated synthetic instrumentation, never logcat.
   rows=extract(output);(out/'rows.json').write_text(json.dumps(rows,indent=2)+'\n')
   result=assess(rows,a.run)
   if p.returncode or 'FAILURES!!!'in output or not re.search(r'OK \(1 test\)',output):result['status']='FAIL';result.setdefault('errors',[]).append('INSTRUMENTATION_TERMINAL')
   receipt.update(result,elapsed_seconds=time.monotonic()-began,af_observer_error=sampler.error)
   af=[json.loads(x)for x in (out/'audio-flinger.jsonl').read_text().splitlines()]if (out/'audio-flinger.jsonl').exists()else[]
   receipt['af_valid_per_case']={m:sum(r.get('status')=='observed'and r.get('case')==m for r in af)for m in MODES}
   receipt['af_missing_cases']=[m for m,n in receipt['af_valid_per_case'].items()if n==0]
   if (receipt['af_missing_cases']or sampler.error)and receipt['status']=='PASS_DIGITAL_CONTROLS_ONLY':receipt['status']='UNKNOWN'
  except subprocess.TimeoutExpired:
   # Cleanup is explicit failure, never native stop/release proof, never auto relaunch.
   receipt.update(status='FAIL',error='INSTRUMENTATION_TIMEOUT',elapsed_seconds=time.monotonic()-began)
   adb('shell','am','force-stop',PKG);receipt['forced_stop']=True
  finally:
   sampler.close()
   # Package cleanup remains in the outer finally, including setup/observer failure.
 except Exception as e:receipt.update(status='FAIL',error=str(e)if isinstance(e,ValueError)else'TOOL_FAILURE')
 finally:
  if sampler is not None:
   try:sampler.close()
   except Exception:receipt.update(status='FAIL',observer_cleanup='unknown')
  if test_installed:
   try:
    receipt['test_package_cleanup']='Success'in adb('uninstall',TESTPKG,timeout=30)
    if not receipt['test_package_cleanup']:receipt['status']='FAIL'
   except Exception:receipt.update(status='FAIL',test_package_cleanup=False)
  receipt['wall_elapsed_seconds']=time.monotonic()-wall_began
  (out/'receipt.json').write_text(json.dumps(receipt,indent=2)+'\n');lock.rmdir()
 return receipt
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--enable',action='store_true');p.add_argument('--serial',required=True);p.add_argument('--run',required=True);p.add_argument('--target-apk',required=True);p.add_argument('--test-apk',required=True);p.add_argument('--apksigner',required=True);p.add_argument('--aapt',required=True);p.add_argument('--device-lock',required=True);p.add_argument('--mac-port',required=True);p.add_argument('--out',required=True);a=p.parse_args()
 r=execute(a);print(json.dumps(r,indent=2));raise SystemExit(0 if r['status']in ('DISABLED','PASS_DIGITAL_CONTROLS_ONLY')else 2)
