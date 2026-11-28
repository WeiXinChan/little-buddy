#!/usr/bin/env python3
"""Filesystem publication controls only; no real APK, credential, device or provider."""
import hashlib,importlib.util,json,os,tempfile,unittest
from pathlib import Path
from unittest.mock import patch
spec=importlib.util.spec_from_file_location('publisher',Path(__file__).with_name('publish-v2-private-artifact.py'))
m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
class PublicationTest(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.root=Path(self.tmp.name);self.stage=self.root/'.stage';self.stage.mkdir(mode=0o700);self.dest=self.root/'final'
  raw=b'synthetic artifact';self.apk=self.stage/'code45.apk';self.apk.write_bytes(raw);self.apk.chmod(0o600)
  self.meta=dict(apk_sha256=hashlib.sha256(raw).hexdigest(),size=len(raw),source='a'*40,tree='b'*40,version_code=45,build_id='v2-45-control')
  self.identity=self.stage/'identity.json';self.identity.write_text(json.dumps(self.meta));self.identity.chmod(0o600)
 def tearDown(self):self.tmp.cleanup()
 def test_pair_visible_only_after_one_directory_rename(self):
  actual=os.rename
  def boundary(a,b):
   self.assertFalse(self.dest.exists());self.assertTrue(self.apk.exists() and self.identity.exists());actual(a,b)
  with patch.object(m.os,'rename',side_effect=boundary):m.publish(self.stage,self.dest)
  self.assertFalse(self.stage.exists());self.assertEqual(self.meta,json.loads((self.dest/'identity.json').read_text()))
  self.assertEqual(0o600,(self.dest/'code45.apk').stat().st_mode&0o777)
 def test_mismatch_never_publishes_or_deletes_evidence(self):
  self.apk.write_bytes(b'changed')
  with self.assertRaisesRegex(ValueError,'apk_identity_mismatch'):m.publish(self.stage,self.dest)
  self.assertFalse(self.dest.exists());self.assertTrue(self.apk.exists())
 def test_existing_destination_is_never_replaced(self):
  self.dest.mkdir();(self.dest/'old').write_text('preserve')
  with self.assertRaisesRegex(ValueError,'destination_exists'):m.publish(self.stage,self.dest)
  self.assertTrue(self.apk.exists());self.assertEqual('preserve',(self.dest/'old').read_text())
 def test_failed_rename_preserves_complete_staging(self):
  with patch.object(m.os,'rename',side_effect=OSError('controlled rename failure')):
   with self.assertRaises(OSError):m.publish(self.stage,self.dest)
  self.assertFalse(self.dest.exists());self.assertTrue(self.apk.exists() and self.identity.exists())
 def test_permissions_and_symlinks_are_rejected(self):
  self.apk.chmod(0o644)
  with self.assertRaisesRegex(ValueError,'private_regular'):m.publish(self.stage,self.dest)
  self.apk.chmod(0o600);(self.stage/'link').symlink_to(self.apk)
  with self.assertRaisesRegex(ValueError,'private_regular'):m.publish(self.stage,self.dest)
if __name__=='__main__':unittest.main(verbosity=2)
