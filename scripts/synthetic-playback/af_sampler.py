"""Reuse pinned A36 sample(sh,pid) only. No state/mic/read_events callback and no raw dumps retained."""
import pathlib,json,hashlib,time,threading,re,subprocess
FIELDS=('track','rate','server_frame','underrun','ready','flushed','active','session')
class Sampler:
 def __init__(self,cfg_path,serial,run,log,out):
  cfg=json.loads(pathlib.Path(cfg_path).read_text());raw=pathlib.Path(cfg['preflight_path']).read_bytes()
  if hashlib.sha256(raw).hexdigest()!=cfg['preflight_sha256']:raise ValueError('MAC_PORT_PIN')
  if pathlib.Path.cwd().resolve()!=pathlib.Path(cfg['working_directory']).resolve():raise ValueError('MAC_PORT_WORKING_DIRECTORY')
  self.h={};exec(compile(raw.decode().split('if __name__==')[0],cfg['preflight_path'],'exec'),self.h)
  if not callable(self.h.get('sample')):raise ValueError('MAC_SAMPLE_INTERFACE')
  self.serial,self.run,self.log,self.out=serial,run,pathlib.Path(log),pathlib.Path(out)
  self.h['serial']=serial;self.h['sh']=self.sh
  self.stop=threading.Event();self.thread=None;self.rows=0;self.error=None
 def sh(self,*args,t=3):
  p=subprocess.run(['adb','-s',self.serial,'shell',*args],capture_output=True,text=True,timeout=min(t,3))
  if p.returncode:raise ValueError('ADB_SAMPLE_FAILURE')
  return p.stdout
 def identity(self,pid):
  if self.sh('pidof','com.littlebuddy.sim.v2').strip()!=str(pid):raise ValueError('PID_SCOPE')
  return self.sh('cat',f'/proc/{pid}/stat').rsplit(')',1)[1].split()[19]
 def once(self,context):
  start=time.monotonic_ns();row=dict(run=self.run,case=context['case'],pid=context['pid'],sample_start_ns=start,status='unknown')
  try:
   before=self.identity(context['pid']);sample=self.h['sample'](self.sh,context['pid']);after=self.identity(context['pid'])
   if before!=after:raise ValueError('PROCESS_CHANGED')
   tracks=[]
   for t in sample['tracks']:
    if t.get('rate')!=24000:continue
    tracks.append({k:t[k]for k in FIELDS if k in t and type(t[k])in (int,bool)})
   row.update(status='observed'if tracks else'unknown',start_ticks=before,tracks=tracks,os_app_track_crosswalk='unknown')
   if not tracks:row['error']='NO_MATCHING_TRACKS'
  except Exception:row.update(error='AF_SAMPLE_UNAVAILABLE')
  row['sample_end_ns']=time.monotonic_ns();return row
 def context(self):
  context=None
  if self.log.exists():
   if self.log.stat().st_size>8*1024*1024:raise ValueError('LOG_CAP')
   text=self.log.read_text();text=text[:text.rfind('\n')+1]
   for line in text.splitlines():
    marker='INSTRUMENTATION_STATUS: synthetic_playback='
    if line.startswith(marker):
     r=json.loads(line[len(marker):])
     if r.get('run')!=self.run:continue
     if r.get('kind')=='case_begin':context=r
     if r.get('kind')in ('summary','error'):context=None
  return context
 def loop(self):
  try:
   last=None
   while not self.stop.is_set():
    if self.rows>=1024:raise ValueError('AF_ROW_CAP')
    context=self.context()
    if context and type(context.get('pid'))is int:
     row=self.once(context)
     if self.context()!=context:row=dict(run=self.run,case=context['case'],pid=context['pid'],status='unknown',error='CASE_WINDOW_CHANGED')
     with self.out.open('a')as f:f.write(json.dumps(row)+'\n')
     self.rows+=1
    self.stop.wait(.25)
  except Exception:self.error='AF_OBSERVER_FAILED'
 def start(self):self.thread=threading.Thread(target=self.loop,name='synthetic-af-scalar');self.thread.start()
 def close(self):
  self.stop.set()
  if self.thread:self.thread.join(20)
  if self.thread and self.thread.is_alive():raise ValueError('AF_OBSERVER_NOT_JOINED')
