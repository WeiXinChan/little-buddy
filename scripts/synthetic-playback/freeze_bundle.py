#!/usr/bin/env python3
"""Freeze the dedicated androidTest APK only. Never exports the private target APK or recordings."""
import argparse,json,pathlib,hashlib,zipfile,subprocess,shutil,re
ROOT=pathlib.Path(__file__).resolve().parent;REPO=ROOT.parents[1]
H=lambda p:hashlib.sha256(pathlib.Path(p).read_bytes()).hexdigest()
def freeze(test_apk,tools,out):
 test=pathlib.Path(test_apk);out=pathlib.Path(out);contract=json.loads((ROOT/'source-contract.json').read_text())
 for n,v in contract['production_files'].items():
  if H(REPO/n)!=v['sha256']or (REPO/n).stat().st_size!=v['size']:raise ValueError('PRODUCTION_SOURCE_DRIFT_REVIEW_REQUIRED')
 with zipfile.ZipFile(test)as z:
  if len(z.namelist())!=len(set(z.namelist()))or any(n.startswith('assets/')for n in z.namelist()):raise ValueError('TEST_ASSETS_OR_DUPLICATES')
  if not any(b'SyntheticPlaybackInstrumentedTest;'in z.read(n)for n in z.namelist()if re.fullmatch(r'classes\d*\.dex',n)):raise ValueError('TEST_CLASS_MISSING')
 signed=subprocess.run([str(pathlib.Path(tools)/'apksigner'),'verify','--print-certs',str(test)],capture_output=True,text=True,check=True).stdout
 if 'Signer #1 certificate SHA-256 digest: '+contract['signer_sha256']not in signed:raise ValueError('SIGNATURE_MISMATCH')
 manifest=subprocess.run([str(pathlib.Path(tools)/'aapt'),'dump','xmltree',str(test),'AndroidManifest.xml'],capture_output=True,text=True,check=True).stdout
 if not re.search(r'android:targetPackage[^\n]*"com.littlebuddy.sim.v2"',manifest):raise ValueError('TARGET_PACKAGE_MISMATCH')
 if 'android.permission.RECORD_AUDIO'in manifest:raise ValueError('TEST_MIC_PERMISSION_DECLARED')
 out.mkdir(exist_ok=False)
 for p in ROOT.iterdir():
  if p.is_file()and p.name not in ('build-receipt.json',):shutil.copy2(p,out/p.name)
 shutil.copy2(test,out/'synthetic-playback-androidTest.apk')
 source_files={str(p.relative_to(REPO)):H(p)for p in (REPO/'app/src/androidTest/java/com/littlebuddy/v2').glob('SyntheticPlayback*.kt')}
 (out/'build-receipt.json').write_text(json.dumps(dict(test_apk_sha256=H(test),target_apk_sha256=contract['target_apk_sha256'],signer_sha256=contract['signer_sha256'],source_contract_sha256=H(ROOT/'source-contract.json'),test_source_files=source_files,recorded_audio_assets_in_test_apk=0,microphone_permissions_in_test_apk=0,usb_execution='NOT_RUN',production_apk_in_bundle=False,production_modified=False),indent=2)+'\n')
 m={p.name:H(p)for p in out.iterdir()if p.is_file()};(out/'manifest.json').write_text(json.dumps(m,indent=2)+'\n')
 return out
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--test-apk',required=True);p.add_argument('--build-tools',required=True);p.add_argument('--out',required=True);a=p.parse_args();print(freeze(a.test_apk,a.build_tools,a.out))
