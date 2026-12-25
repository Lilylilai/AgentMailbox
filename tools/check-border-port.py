"""Run from repo root: python tools/check-border-port.py app.apk output-dir.
Append --public for the isolated TLS relay (openssl and Python mcp 1.29.0).
Requires JDK 17+, Python Playwright and Chromium. Serves only APK assets in memory.
The temporary server and accounts never use a phone or issue a print command.
"""
import json
import mimetypes
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from urllib.parse import urlsplit
from zipfile import ZipFile

from playwright.sync_api import sync_playwright

apk, output = map(Path, sys.argv[1:3])
public = sys.argv[3:] == ["--public"]
compiler = ["javac", "--release", "17"] if shutil.which("javac") else [
    "java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-source", "17", "-target", "17"
]
sources = list(Path("app/src/main/java/org/agentmailbox/app/core").glob("*.java"))
sources += list(Path("tools").glob("*Test.java")) + [Path("tools/TestDirectory.java")]
with tempfile.TemporaryDirectory() as classes, ZipFile(apk) as bundle, sync_playwright() as pw:
    subprocess.run([*compiler, "-encoding", "UTF-8", "-d", classes, *sources], check=True)
    assert bundle.read("assets/raster.js") == Path("ui-spike-editor/raster.js").read_bytes()
    manifest = json.loads(bundle.read("assets/design/original-borders-v0.1/manifest.json"))
    schema = json.loads(Path("contracts/print-envelope-v1.schema.json").read_text())
    assert schema["properties"]["border"]["enum"] == ["none","fine","tile"] + [
        b["border_id"] for b in manifest["borders"]]
    browser = pw.chromium.launch(executable_path=os.environ.get("CHROMIUM"), headless=True)
    page = browser.new_page(locale="zh-CN")
    def serve(route):
        u = urlsplit(route.request.url)
        if u.hostname != "mailbox.example.com":
            return route.abort()
        if u.path == "/":
            return route.fulfill(content_type="text/html",body='<!doctype html><html lang="zh-CN"></html>')
        key = "assets" + u.path
        if key not in bundle.namelist():
            return route.abort()
        route.fulfill(content_type=mimetypes.guess_type(key)[0] or "application/octet-stream",
                      body=bundle.read(key))
    page.route("**/*", serve)
    if public:
        for name in ("host.js", "index.html"):
            assert bundle.read("assets/"+name)==Path("ui-spike-editor",name).read_bytes()
        # Instrument the otherwise private WebView message boundary in this page only.
        web=browser.new_page(viewport={"width":360,"height":800})
        web.route("**/*",serve)
        web.route("**/host.js",lambda r: r.fulfill(content_type="application/javascript",
            body=bundle.read("assets/host.js")+b"\nwindow.probe=endpoint; window.actions=[]; port={postMessage:x=>window.actions.push(JSON.parse(x).action)};"))
        web.goto("https://mailbox.example.com/index.html")
        web.evaluate("""async () => {for(let i=0;i<100;i++){if(document.getElementById("bearerCopy").onclick)return;await new Promise(r=>setTimeout(r,50))}throw Error("setupHost")}""")
        web.locator('[data-page="connect"]').first.click()
        web.evaluate("""() => {
          const $=id=>document.getElementById(id);
          const base='https://mailbox.example.com/mcp';
          const data={mode:'named',base,running:true,port:8766,oauth:true,exposure:'online',
            bearerOn:false,bearerURL:base+'/bearer'};
          probe({...data,mode:'quick'});
          if(!$('bearerPanel').hidden) throw Error('Quick');
          probe(data);
          if($('bearerPanel').hidden || $('bearerURL').textContent!==data.bearerURL) throw Error('URL');
          actions.length=0;
          $('bearerToggle').click(); $('bearerCopy').click(); $('bearerAccounts').click();
          probe({...data, bearerOn:true, exposure:'degraded'});
          $('bearerToggle').click();
          if(actions.join(',')!=='bearerOn,bearerCopy,localAccounts,bearerOff') throw Error('actions '+JSON.stringify(actions));
          if($('bearerPanel').scrollWidth>$('bearerPanel').clientWidth) throw Error('overflow');
        }""")
        web.close()
        print("PASS APK WebView assets: Named/Quick, 360px, copy/toggle/accounts",flush=True)
    page.goto("https://mailbox.example.com/")
    page.evaluate("""async () => {
      await (await import('./catalog.js')).initialize();
      window.lookup = (await import('./raster.js')).lookup;
    }""")
    # Compare both outputs, including the historical fine/tile code paths.
    page.evaluate("""async () => {
      const variants = new Set(), physical = new Set();
      for (const border of ['none','fine','tile']) {
        const data=await lookup({envelope:{template_id:'letter',border,
          blocks:[{type:'paragraph',text:'旧版兼容',text_size:'standard'}]}});
        variants.add(data.packed); physical.add(data.native);
        if (data.layout.border_id!==border) throw Error(border);
      }
      if (variants.size!==3 || physical.size!==3) throw Error('legacy borders');
    }""")
    cmd = ["java", "-ea", "-cp", classes, "org.agentmailbox.app.core.BorderPortTest", str(output)]
    if public:
        cmd[-2] = "org.agentmailbox.app.core.PublicBearerTest"
        os.environ["MBX_PYTHON"] = sys.executable
    with subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf8") as test:
        try:
            for line in test.stdout:
                data = page.evaluate("req => lookup(req)", json.loads(line))
                test.stdin.write(json.dumps(data,ensure_ascii=False)+"\n")
                test.stdin.flush()
            if test.wait(timeout=15):
                raise SystemExit(test.returncode)
        finally:
            if test.poll() is None:
                test.kill()
    browser.close()
