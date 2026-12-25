"""Build from pinned source only. All generated code and licenses stay in build/ or cache."""
import hashlib,json,os,pathlib,shutil,subprocess,tarfile,re
P=pathlib.Path
here=P(__file__).resolve().parent
root=here.parents[1]
cache=P(os.environ.get('MAILBOX_CF_CACHE',root/'app/build/cloudflare-cache')).resolve()
cache.mkdir(parents=True,exist_ok=True)
os.chdir(cache)
sha="73fc76dfd2d2af8e9714d0b31fbb81b95e4f40df"
version="2026.12.2"
def run(*args):return subprocess.check_output(args,text=True).strip()
def hashfile(f):return hashlib.sha256(P(f).read_bytes()).hexdigest()
def fetch(name,url,sha256):
    if not P(name).exists():subprocess.run(['curl','--fail','--location','--retry','3','-o',name,url],check=True)
    if hashfile(name)!=sha256:raise ValueError(name)
def unpack(f):
    with tarfile.open(f) as source:source.extractall(filter="data")
fetch('src.tgz','https://codeload.github.com/cloudflare/cloudflared/tar.gz/'+sha,'27867a1032400efa3df42efdece0f86f1f46302066054501a1b4f7944e6e817a')
fetch('go.tgz','https://dl.google.com/go/go1.27.5.linux-amd64.tar.gz','174b28eaedab04ef98bf14ee72d24122d14f66fcde618c76028b61d9f88fff91')
if not P("go/bin/go").exists():unpack("go.tgz")
ndk=P(os.environ.get('ANDROID_NDK_HOME',cache/'android-ndk-r28c'))
if not ndk.exists():
    fetch('ndk.zip','https://dl.google.com/android/repository/android-ndk-r28c-linux.zip','dfb20d396df28ca02a8c708314b814a4d961dc9074f9a161932746f815aa552f')
    subprocess.run(['unzip','-q','ndk.zip'],check=True)
if '28.2.13676358' not in (ndk/'source.properties').read_text():raise ValueError('Use NDK r28c')
compiler=ndk/'toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang'
os.environ.update(GOARCH='arm64',GOOS='android',CGO_ENABLED='1',GOTOOLCHAIN='local',GOFLAGS='',GOWORK='off',
 CC=str(compiler),CXX=str(compiler)+'++',GOPATH=str(cache/'gopath'),GOCACHE=str(cache/'buildcache'),GOMAXPROCS='5',
 PATH=str(cache/'go/bin')+':'+os.environ['PATH'])
src=cache/('cloudflared-'+sha)
if src.exists():shutil.rmtree(src)
unpack("src.tgz")
os.chdir(src)
P('mailboxguard').mkdir()
shutil.copy(here/'guard.go','mailboxguard/guard.go')
def patch(file,*edits):
    p=P(file+'.go')
    s=p.read_text()
    if 'import (' not in s:raise ValueError(file)
    s=s.replace('import (','import (\n "github.com/cloudflare/cloudflared/mailboxguard"',1)
    for a,b in edits:
        if s.count(a)!=1:raise ValueError((file,a))
        s=s.replace(a,b)
    p.write_text('// Modified for Mailbox Android: constrained local tunnel.\n'+s)
patch('cmd/cloudflared/main',('func main() {','func main() {\n mailboxguard.Boot()'))
patch('cmd/cloudflared/tunnel/subcommands',('tokenStr := c.String(TunnelTokenFlag)','tokenStr := mailboxguard.Token'),('return cliutil.UsageError("Provided Tunnel token is not valid.")','mailboxguard.Auth(); return cliutil.UsageError("Invalid credential")'))
patch('cmd/cloudflared/tunnel/quick_tunnel',('cliutil.LogTable(sc.log, quickTunnelStartupLines','mailboxguard.Quick(quickTunnelURL)\n cliutil.LogTable(sc.log, quickTunnelStartupLines'))
patch('connection/control',('return serverRegistrationErrorFromRPC(err)','mailboxguard.Reject(err); return serverRegistrationErrorFromRPC(err)'),('c.observer.metrics.regSuccess.WithLabelValues','mailboxguard.Edge(); c.observer.metrics.regSuccess.WithLabelValues'))
patch('orchestration/orchestrator',('var newConf newRemoteConfig','config=mailboxguard.Config(config)\n var newConf newRemoteConfig'),('o.currentVersion = version','o.currentVersion = version\n mailboxguard.Route()'))
patch('proxy/proxy',('roundTripReq := tr.Clone(ctx)','''roundTripReq := tr.Clone(ctx)
 if isWebsocket || roundTripReq.Header.Get("X-Forwarded-Proto")!="https" {return fmt.Errorf("HTTPS required")}
 roundTripReq.Header.Set("X-Mailbox-Pipe",mailboxguard.Key)
 if roundTripReq.ContentLength<0 && roundTripReq.Body!=nil {
   b,e:=io.ReadAll(io.LimitReader(roundTripReq.Body,139265))
   if e!=nil || len(b)>139264 {return fmt.Errorf("body limit")}
   roundTripReq.Body=io.NopCloser(bytes.NewReader(b))
   roundTripReq.ContentLength=int64(len(b))
   roundTripReq.TransferEncoding=nil
 }'''),('"context"','"context"\n "bytes"'),('if p.httpRequestAuthorizer != nil {\n\t\tp.log.Debug().','if mailboxguard.Key!="" {return fmt.Errorf("no tcp")}\n if p.httpRequestAuthorizer != nil {\n\t\tp.log.Debug().'))
for path in ['cmd/cloudflared/tunnel/cmd.go','cmd/cloudflared/access/cmd.go']:
    p=P(path)
    p.write_text('// Modified for Mailbox Android: no crash uploads.\n'+re.sub('sentryDSN = "[^"]+"','sentryDSN = ""',p.read_text()))
out=root/'app/build/cloudflare'
lib=out/'jni/arm64-v8a/libcloudflared.so'
lib.parent.mkdir(parents=True,exist_ok=True)
assets=out/'assets'
assets.mkdir(parents=True,exist_ok=True)
listing=run('go','list','-mod=readonly','-buildvcs=false','-deps','-f','{{if .Module}}{{.Module.Path}}|{{.Module.Version}}|{{.Module.Dir}}|{{if .Module.Replace}}{{.Module.Replace.Path}}@{{.Module.Replace.Version}}{{end}}{{end}}','./cmd/cloudflared')
assert run('go','mod','verify')=='all modules verified'
notice=['Mailbox modifies the CLI, ingress, observer and proxy for Android. Upstream cloudflared '+sha,
        'Go standard library 1.27.5', (cache/'go/LICENSE').read_text()]
modules=[]
for row in sorted(set(listing.splitlines())-{''}):
    name,v,folder,replaced=row.split('|')
    files=sorted(p for p in P(folder).iterdir() if p.is_file() and p.name.lower().startswith(('license','copying','notice','patents')))
    licenses={}
    for p in files:
        t=p.read_text()
        notice.extend([name+' '+p.name,t])
        if p.name.lower().startswith(('license','copying')):
            typ=next((b for a,b in [('apache license','Apache-2.0'),('redistribution and use','BSD-family'),('permission is hereby granted','MIT-family')] if a in t.lower()),None)
            if not typ:raise ValueError(name)
            licenses[p.name]=[typ,hashfile(p)]
    if not licenses:raise ValueError(name)
    modules.append(dict(name=name,version=v or version,replacement=replaced,licenses=licenses))
locked=json.dumps(modules,indent=1)+'\n'
lock=here/'modules.json'
if os.environ.get('REVIEW_MODULES')=='1':
    (cache/'candidate.json').write_text(locked)
    raise SystemExit(0)
if lock.read_text()!=locked:raise ValueError('Dependency or license drift. Review before linking.')
subprocess.run(['go','build','-mod=readonly','-buildvcs=false','-buildmode=pie','-trimpath','-ldflags','-s -w -X main.Version='+version+' -extldflags=-Wl,-z,max-page-size=16384','-o',str(lib),'./cmd/cloudflared'],check=True)
(assets/'cloudflared-notices.txt').write_text('\n'.join(notice))
(assets/'cloudflared-sbom.json').write_text(json.dumps(dict(upstream=sha,ndk='28.2.13676358',go='1.27.5',binary=hashfile(lib),modules=modules,build=run('go','version','-m',str(lib)).splitlines()[1:]),indent=1))
print('libcloudflared.so',hashfile(lib))
