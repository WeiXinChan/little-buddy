#!/usr/bin/env python3
"""Publish an ALREADY VERIFIED private APK/identity directory atomically.
Run under scripts/with-build-lock. This is not a signature/resource verifier.
No overwrite, no cleanup on failure, no credentials are printed.
"""
import hashlib,json,os,re,stat
from pathlib import Path

def publish(staging,destination):
    staging=Path(staging).absolute();destination=Path(destination).absolute()
    if staging.parent!=destination.parent or not staging.name.startswith('.'):
        raise ValueError('sibling_hidden_staging_required')
    if staging.is_symlink() or not staging.is_dir() or stat.S_IMODE(staging.stat().st_mode)!=0o700:
        raise ValueError('private_staging_required')
    if destination.exists() or destination.is_symlink():raise ValueError('destination_exists')
    files=list(staging.iterdir())
    for p in files:
        if p.is_symlink() or not p.is_file() or p.stat().st_nlink!=1 or stat.S_IMODE(p.stat().st_mode)!=0o600:
            raise ValueError('private_regular_files_required')
    apks=[p for p in files if p.suffix=='.apk']
    if len(apks)!=1 or not (staging/'identity.json').is_file():raise ValueError('single_apk_identity_required')
    apk=apks[0];identity=json.loads((staging/'identity.json').read_text())
    with apk.open('rb') as f:digest=hashlib.file_digest(f,'sha256').hexdigest()
    if identity.get('apk_sha256')!=digest or identity.get('size')!=apk.stat().st_size:
        raise ValueError('apk_identity_mismatch')
    for field in ('source','tree'):
        if not isinstance(identity.get(field),str) or not re.fullmatch('[0-9a-f]{40}',identity[field]):raise ValueError('source_identity')
    code=identity.get('version_code')
    if type(code)!=int or code<=0 or not identity.get('build_id','').startswith(f'v2-{code}-'):
        raise ValueError('version_identity')
    # The global build lock serializes publishers; destination never contains an empty intermediate directory.
    for p in files:
        with p.open('rb') as f:os.fsync(f.fileno())
    descriptor=os.open(staging,os.O_RDONLY|os.O_DIRECTORY)
    try:os.fsync(descriptor)
    finally:os.close(descriptor)
    os.rename(staging,destination)
    descriptor=os.open(destination.parent,os.O_RDONLY|os.O_DIRECTORY)
    try:os.fsync(descriptor)
    finally:os.close(descriptor)
    return {'directory':str(destination),'apk_sha256':digest,'source':identity['source'],'build_id':identity['build_id']}

if __name__=='__main__':
    import argparse
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('staging');parser.add_argument('destination')
    args=parser.parse_args();print(json.dumps(publish(args.staging,args.destination),sort_keys=True))
