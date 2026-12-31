# Plays the owner of a new installation with throwaway keys: scripts/new-site.sh
# from nothing, mistakes included. python3 tests/new-site.py EMPTY_FOLDER
# The system signing keys are taken as made already.
import glob,os,pty,re,select,shutil,subprocess,sys,time
R=os.path.abspath(sys.argv[1]); os.makedirs(R+'/keys/caiman'); open(R+'/keys/caiman/avb.pem','w').write('x')
here=os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
env=dict(os.environ,SITE=R+'/presto-site',PKI=R+'/pki',KEYS_TOP=R+'/keys',TERM='xterm')
class Run:
    def __init__(self):
        self.buf=''; self.pid,self.fd=pty.fork()
        if self.pid==0: os.execve(here+'/scripts/new-site.sh',['new-site.sh'],env)
    def wait(self,pat,t=30):
        end=time.time()+t
        while True:
            m=re.search(pat,self.buf,re.S)
            if m: self.buf=self.buf[m.end():]; return m
            if time.time()>end: sys.exit(f'TIMEOUT waiting for {pat} | last: {self.buf[-600:]}')
            if select.select([self.fd],[],[],1)[0]:
                try: d=os.read(self.fd,65536).decode(errors='replace')
                except OSError: sys.exit(f'ENDED waiting for {pat} | last: {self.buf[-600:]}')
                self.buf+=d
    def send(self,s): time.sleep(.3); os.write(self.fd,s.encode())
    def end(self):
        while True:
            try:
                if not os.read(self.fd,65536): break
            except OSError: break
        return os.waitstatus_to_exitcode(os.waitpid(self.pid,0)[1])
def conf(v,key='CONTROLS_ADDRESS'):
    p=R+'/presto-site/site.conf'; s=open(p).read(); open(p,'w').write(re.sub(key+r'=\S*',key+'='+v,s))
r=Run(); r.wait('Fill it in'); assert r.end()==0
r=Run(); r.wait('still has the example address'); assert r.end()!=0
conf('10.9.8'); r=Run(); r.wait("isn't an IP address"); assert r.end()!=0
conf('10.9.8.7')
for z in ('','Mars/Olympus'): conf(z,'TIME_ZONE'); r=Run(); r.wait("isn't a time zone"); assert r.end()!=0
conf('Europe/Paris','TIME_ZONE'); r=Run(); f=r.wait(r'with this file:\s+(\S+)').group(1); d=r.wait(r'into this folder:\s+(\S+)').group(1)
r.wait('downloaded file: '); r.send(f+'\n'); r.wait('That is the original'); r.wait('downloaded file: ')
r.send('/etc/hostname\n'); r.wait('not the same file'); r.wait('downloaded file: '); r.send('\x03')
assert r.end()!=0 and not os.path.exists(R+'/pki/controls') and not glob.glob('/dev/shm/make-certs.*')
r=Run(); f=r.wait(r'with this file:\s+(\S+)').group(1); d=r.wait(r'into this folder:\s+(\S+)').group(1)
r.wait('downloaded file: '); shutil.copy(f,d+'/a b'); r.send(d+'/a b\n'); r.wait('The saved copy is good'); r.wait('Done already'); r.wait('Done. Commit'); assert r.end()==0
assert not glob.glob('/dev/shm/make-certs.*')
made=sorted(os.path.relpath(p,R+'/presto-site') for p in glob.glob(R+'/presto-site/**',recursive=True) if os.path.isfile(p))
assert made==['site.conf','vendor/presto-os/apps/System/app/assets/root.crt','vendor/presto-os/config/server.mk'],made
assert open(R+'/presto-site/vendor/presto-os/config/server.mk').read().endswith('PRESTO_SERVER := https://10.9.8.7\nPRESTO_TIME_ZONE := Europe/Paris\n')
assert not subprocess.run(['grep','-rl','PRIVATE',R+'/presto-site','--exclude-dir=.git'],capture_output=True).stdout
conf('10.9.8.6'); r=Run(); r.wait("isn't for 10.9.8.6"); assert r.end()!=0
print('new-site.sh: ok')
