#!/usr/bin/env python3
"""Private, reproducible fixed speech bank. No engine or source waveform shipped.
All clips are rendered twice (ordinary source and audit data muting non-legacy WAV)
and only byte-identical outputs may proceed to exact review."""
import hashlib, json, math, os, struct, subprocess, sys, wave
from pathlib import Path
root=Path(__file__).resolve().parent
orig=root/'host-build'
audit=root/'legacy-wave-audit'
engine=orig/'src/espeak-ng'
out=root/'private-bank'
out.mkdir(exist_ok=True)
(out/'raw').mkdir(exist_ok=True)
(out/'audit').mkdir(exist_ok=True)
(out/'pcm').mkdir(exist_ok=True)
ones_m=['ноль','один','два','три','четыре','пять','шесть','семь','восемь','девять']
ones_f=['ноль','одна','две',*ones_m[3:]]
teens=['десять','одиннадцать','двенадцать','тринадцать','четырнадцать','пятнадцать','шестнадцать','семнадцать','восемнадцать','девятнадцать']
tens=['','','двадцать','тридцать','сорок','пятьдесят']
def word(n,f=False,acc=False):
 a=ones_f[:] if f else ones_m
 if f and acc: a[1]='одну'
 if n<10: return a[n]
 if n<20: return teens[n-10]
 return tens[n//10]+(' '+a[n%10] if n%10 else '')
def plural(n,forms):
 return forms[2] if 11<=n%100<=14 else forms[0] if n%10==1 else forms[1] if 2<=n%10<=4 else forms[2]
phrases={}
for n in range(24):
 phrases[f'hour-{n:02}']='Сейчас '+word(n)+' '+plural(n,('час','часа','часов'))
for n in range(1,60):
 phrases[f'minute-{n:02}']=word(n,True)+' '+plural(n,('минута','минуты','минут'))
 phrases[f'second-{n:02}']=word(n,True)+' '+plural(n,('секунда','секунды','секунд'))
 if n%10==1 and n%100!=11:
  phrases[f'second-acc-{n:02}']=word(n,True,True)+' секунду'
  if n<=10: phrases[f'minute-acc-{n:02}']=word(n,True,True)+' минуту'
phrases.update({
 'exactly':'ровно.',
 'timer-status':'До конца таймера',
 'timer-propose':'Таймер на',
 'confirm-screen':'Подтвердите на экране.',
 'timer-started':'Таймер запущен на',
 'timer-end-expired':'Время таймера вышло.',
 'timer-end-cancelled':'Таймер отменён.',
 'timer-end-stopped':'Таймер остановлен.',
 'cancel-proposal':'Отменить таймер? Подтвердите на экране.',
 'timer-already-expired':'Время таймера уже вышло.',
 'no-timer':'Таймер не запущен.',
 'timer-busy':'Таймер уже работает. Сначала отмените его на экране.',
 'proposal-expired':'Подтверждение устарело. Повторите команду.',
 'not-supported':'Эта команда пока не поддерживается.',
 'not-executed':'Команда не выполнена.',
 'repeat-command':'Повторите команду целиком.'
})
def sha(b): return hashlib.sha256(b).hexdigest()
def render(path,data,text):
 env=dict(os.environ,HOME=str(root/'isolated-home'),ESPEAK_DATA_PATH=str(data),PATH='/usr/bin:/bin')
 subprocess.run([str(engine),'--path='+str(data),'-D','-b','1','-v','ru','-s','160','-p','50','-a','60','-w',str(path),text],check=True,env=env,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
def read_pcm(f):
 with wave.open(str(f),'rb') as w:
  assert (w.getnchannels(),w.getsampwidth(),w.getframerate(),w.getcomptype())==(1,2,22050,'NONE'), f
  b=w.readframes(w.getnframes())
  return struct.unpack('<'+'h'*(len(b)//2),b)
def convert(values):
 # deterministic rational integer interpolation: input position i*147/160 (22.05k to 24k).
 length=(len(values)*160+146)//147
 res=[]
 for i in range(length):
  q,r=divmod(i*147,160)
  if q>=len(values)-1: v=values[-1]
  else: v=(values[q]*(160-r)+values[q+1]*r +80)//160
  res.append(v)
 return struct.pack('<'+'h'*len(res),*res)
manifest={'engine_commit':'dd0b123d39750baf8935893ee0b63220ddaa4abb','engine_sha256':sha(engine.read_bytes()),'legacy_archive_sha256':sha((root/'legacy-1.47.11.tar.gz').read_bytes()),'wave_audit_muted_count':52,'format':'PCM16LE mono 24000','license_evidence':['https://sourceforge.net/p/espeak/discussion/538920/thread/c6944a60/','https://sourceforge.net/p/espeak/discussion/538920/thread/58c2e481/'],'entries':[]}
failed=[]
for id,text in sorted(phrases.items()):
 f=out/'raw'/f'{id}.wav'; g=out/'audit'/f'{id}.wav'
 render(f,orig,text); render(g,audit,text)
 r=f.read_bytes(); a=g.read_bytes()
 if r!=a:
  failed.append(id); print('NOT IDENTICAL',id,text); continue
 vals=read_pcm(f)
 pcm=convert(vals)
 assert 0<len(pcm)<=576000 and max(map(abs,vals))>0
 (out/'pcm'/f'{id}.pcm').write_bytes(pcm)
 manifest['entries'].append({'id':id,'text':text,'wav_sha256':sha(r),'audit_wav_sha256':sha(a),'pcm_sha256':sha(pcm),'frames':len(pcm)//2,'peak':max(map(abs,vals))})
manifest['failed_ids']=failed
(out/'manifest.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n')
print('PASS clips',len(manifest['entries']),'FAILED',failed,'PCM bytes',sum(x['frames']*2 for x in manifest['entries']))
if failed: sys.exit(1)
