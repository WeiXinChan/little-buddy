#!/usr/bin/env python3
"""Actual persisted FeedbackCore/Vault deletion terminal regressions; JCE, not AndroidKeyStore."""
import os,subprocess,tempfile,hashlib
from pathlib import Path
root=Path(__file__).resolve().parents[1];cache=Path.home()/'.gradle/caches/modules-2/files-2.1'
def jar(g,a,v):return str(next((cache/g/a/v).glob('*/*.jar')))
compiler=[jar('org.jetbrains.kotlin',a,v) for a,v in [('kotlin-compiler-embeddable','2.2.21'),('kotlin-stdlib','2.2.21'),('kotlin-script-runtime','2.2.21'),('kotlin-reflect','1.6.10')]]+[jar('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm','1.8.0'),jar('org.jetbrains','annotations','13.0')]
runtime=[compiler[1],jar('junit','junit','4.13.2'),jar('org.hamcrest','hamcrest-core','1.3')]
base=Path(os.environ.get('FEEDBACK_CORE_SOURCE',root/'app/src/main/java/com/littlebuddy/v2/feedback/FeedbackCore.kt'))
print('FEEDBACK_CORE_SHA256',hashlib.sha256(base.read_bytes()).hexdigest(),flush=True)
sources=[root/'app/src/main/java/com/littlebuddy/v2/feedback'/(n+'.kt') for n in ['Contracts','FeedbackKeys','Vault']]
names=['FeedbackDeletionTerminalTest'] + ([] if os.environ.get('FEEDBACK_TERMINAL_ONLY') else ['FeedbackCoreTest'])
sources += [base]+[root/'app/src/test/java/com/littlebuddy/v2/feedback'/(n+'.kt') for n in names]
with tempfile.TemporaryDirectory(dir=root,prefix='feedback-delete-tests-') as out:
 subprocess.run(['java','-Xmx512m','-cp',os.pathsep.join(compiler),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',os.pathsep.join(runtime),'-d',out,*map(str,sources)],check=True)
 subprocess.run(['java','-Xmx256m','-cp',os.pathsep.join([out,*runtime]),'org.junit.runner.JUnitCore',*['com.littlebuddy.v2.feedback.'+n for n in names]],check=True)
