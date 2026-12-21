import subprocess, json, time, sys
p = subprocess.Popen([sys.executable, '-I', '/tmp/ytsrv/app/ytserver.py', sys.argv[1]], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
t=time.time(); print('start', p.stdout.readline().strip(), round(time.time()-t,2))
base=['-f','bv*[height<=480][ext=mp4]+ba[ext=m4a]/bv*[height<=480]+ba/b[height<=480]/b','--no-playlist','--dump-json','--cache-dir','/tmp/ytsrv/cache','--socket-timeout','15','--proxy','','--js-runtimes','quickjs:/nope/libqjs.so','--ffmpeg-location','/nope/ffmpeg']
for i,(o,u) in enumerate([(base,'http://127.0.0.1:8765/a.mp4'),(base,'http://127.0.0.1:8765/missing.mp4'),(base,'http://127.0.0.1:8765/a.mp4'),(base+['--bogus-opt'],'http://127.0.0.1:8765/a.mp4'),(base,'http://127.0.0.1:8765/a.mp4')]):
    t=time.time(); p.stdin.write(json.dumps({'n':i,'opts':o,'url':u})+'\n'); p.stdin.flush()
    r=json.loads(p.stdout.readline()); 
    out=r['out']
    print(i, r['code'], round(time.time()-t,3), (json.loads(out)['url'] if r['code']==0 and out.strip() else ''), repr(r['err'][-160:]))
p.stdin.close(); p.wait(); print('exit', p.returncode, p.stderr.read()[-300:])
