"""Uses the app on a virtual phone the way a person would, with a second app as the music player.

Buttons outside the page (Android's own prompts) are tapped on screen. The page itself is read and
driven through the WebView's debugging port, which only the debug build opens.

usage: check.py DEBUG_APK TONE_APK RELEASE_APK [HOW_THE_VIRTUAL_PHONE_DRAWS]
"""
import base64
import json
import re
import subprocess
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET

import websocket

APP = "io.github.coalescentdivide.feedback"
TONE = "io.github.coalescentdivide.tone"
failures = []


def adb(*args, binary=False):
    out = subprocess.run(["adb", *args], capture_output=True, timeout=120).stdout
    return out if binary else out.decode(errors="replace")


def shot(name):
    with open(f"shots/{name}.png", "wb") as f:
        f.write(adb("exec-out", "screencap", "-p", binary=True))


def screen():
    adb("shell", "rm", "-f", "/sdcard/ui.xml")
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    try:
        return list(ET.fromstring(adb("exec-out", "cat", "/sdcard/ui.xml")).iter("node"))
    except ET.ParseError:
        return []


def answer_prompts(wanted, seconds=90):
    """Allows Android's permission prompts until this many have been answered."""
    end, answered = time.time() + seconds, []
    while time.time() < end and len(answered) < wanted:
        nodes = screen()
        question = next((n.get("text") for n in nodes if "allow" in n.get("text", "").lower()
                         and "kaleidolon" in n.get("text", "").lower()), None)
        for n in nodes:
            text = n.get("text", "")
            if text == "Wait" or (question and re.fullmatch("While using the app|Allow", text, re.I)):
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                if text != "Wait":
                    answered.append(question)
                break
        time.sleep(1)
    on_screen = [n.get("text") for n in screen() if n.get("text")] if len(answered) < wanted else ""
    check("Android asked for the camera and the microphone", len(answered) == wanted, f"{answered} {on_screen}")


def answer_clip_prompt(yes, seconds=40):
    """Android's own question before anything records what the phone plays."""
    end, words = time.time() + seconds, []
    while time.time() < end:
        nodes = screen()
        words = [n.get("text") for n in nodes if n.get("text")]
        for n in nodes:
            if re.fullmatch("Start( now| recording| sharing)?|Share screen|Next" if yes else "Cancel", n.get("text", ""), re.I):
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                return words
        time.sleep(1)
    print("no question from Android:", words, flush=True)
    return None


# What the newest clip sounds like: its length, how loud it is, its pitch (from 0.5 s after the sound starts)
# and how long it is silent after that.
HEAR = """(async()=>{const g=await new Promise(r=>{const o=indexedDB.open('fbviz-gallery',1);o.onsuccess=()=>{
        const q=o.result.transaction('caps').objectStore('caps').getAll();q.onsuccess=()=>r(q.result.filter(x=>/video/.test(x.type)).at(-1))}});
    const out={type:g.type,dur:+g.dur.toFixed(1),size:g.blob.size};let b;
    try{b=await new OfflineAudioContext(2,48000,48000).decodeAudioData(await g.blob.arrayBuffer())}catch(e){out.none=String(e);return JSON.stringify(out)}
    const d=b.getChannelData(0),N=480,env=[];for(let i=0;i+N<=d.length;i+=N){let s=0;for(let k=0;k<N;k++)s+=d[i+k]**2;env.push(Math.sqrt(s/N))}
    const at=env.findIndex(v=>v>.02);out.sides=b.numberOfChannels;out.len=+b.duration.toFixed(1);out.starts=at*.01;if(at<0)return JSON.stringify(out);
    let ups=0;for(let i=(at+50)*N+1;i<(at+150)*N&&i<d.length;i++)if(d[i-1]<0&&d[i]>=0)ups++;
    out.hz=ups;out.loud=+env[at+50].toFixed(3);out.holes=+(env.slice(at,-20).filter(v=>v<.02).length*.01).toFixed(2);return JSON.stringify(out)})()"""


def clip(page, answer=None, seconds=8):
    """Records a clip. Returns what the page said, what Android asked and what the clip sounds like.
    Some WebViews offer a format they make nothing with. The page notices within 4 s and starts over."""
    page.run("capVideo.click();shutter.click()")
    asked = answer_clip_prompt(answer) if answer is not None else None
    going = page.wait("document.body.classList.contains('recording')", 20)
    time.sleep(1)
    said = page.text("status")
    time.sleep(seconds)
    tag = page.text("recTime")
    page.run("shutter.click()")
    done = page.wait("/^(Clip|Nothing)/.test(document.getElementById('status').textContent)") and page.text("status")
    return going, said, tag, done, asked, json.loads(page.run(HEAR)) if str(done).startswith("Clip") else {}


def dismiss_hint():
    """The first time an app goes full screen, Android explains how to leave it."""
    for n in screen():
        if n.get("text") == "Got it":
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
            # While it slides away it still takes the Back button.
            for _ in range(10):
                time.sleep(1)
                if not any(n.get("text") == "Got it" for n in screen()):
                    break
            print("closed Android's full screen hint", flush=True)


def check(what, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + what + (f": {detail}" if detail != "" else ""), flush=True)
    if not ok:
        failures.append(what)
        shot(f"failed-{len(failures)}")


def leave_play_services_out():
    """The Android 13 and 14 images can't update their old WebView the way a real phone does (see
    closed_with_play_services), so their WebView goes without the font it would keep open."""
    version = re.search(r"Current WebView package.*?, (\d+)\.", adb("shell", "dumpsys", "webviewupdate"))
    if version and int(version[1]) < 116:
        print("WebView", version[1], adb("shell", "su", "0", "pm", "disable",
              "com.google.android.gms/com.google.android.gms.fonts.provider.FontsProvider").strip(), flush=True)


def closed_with_play_services():
    """WebView before version 116 keeps a font from Google Play services open, and Android closes every
    app that does so when Play services restarts, which it does soon after a virtual phone starts.
    Real phones update their WebView. Seen on the Android 13 (WebView 109) and 14 (113) images."""
    return re.search(r"am_kill *: \[\d+,\d+," + re.escape(APP) + r",.*depends on provider com\.google\.android\.gms/",
                     adb("logcat", "-b", "events", "-d")) is not None


def why_it_stopped():
    """What Android wrote down about an app that closed or went to the back."""
    print("process now:", adb("shell", "pidof", APP).strip() or "none", *re.findall(r"mCurrentFocus=.*", adb("shell", "dumpsys", "window")))
    print(*re.findall(r"Current WebView package.*", adb("shell", "dumpsys", "webviewupdate")))
    print("CRASH LOG\n" + adb("logcat", "-b", "crash", "-d")[-9000:])
    print("EVENTS\n" + "\n".join(l for l in adb("logcat", "-b", "events", "-d").splitlines()
                    if re.search(r"am_(kill|proc_died|proc_start|crash|anr)|wm_(finish|destroy|resume|pause|stop|task_to)|killinfo", l))[-5000:])
    print("SYSTEM\n" + "\n".join(l for l in adb("logcat", "-d").splitlines()
                    if re.search(r"lowmemorykiller|Force (stopping|finishing)|DEBUG  |Killing|has died|chromium|Fatal signal|coalescentdivide", l))[-9000:], flush=True)


class Page:
    def __init__(self):
        for _ in range(30):
            pid = adb("shell", "pidof", APP).strip()
            if pid:
                adb("forward", "tcp:9222", "localabstract:webview_devtools_remote_" + pid)
                try:
                    pages = json.load(urllib.request.urlopen("http://localhost:9222/json", timeout=5))
                    page = next(p for p in pages if p["type"] == "page" and "index.html" in p["url"])
                    self.ws = websocket.create_connection(page["webSocketDebuggerUrl"], timeout=60,
                                                          suppress_origin=True)
                    self.id = 0
                    self.wait("document.readyState==='complete'", 40)
                    return
                except (OSError, StopIteration, ValueError, websocket.WebSocketException):
                    pass
            time.sleep(1)
        shot("no-page")
        print(adb("logcat", "-d", "-t", "300"))
        sys.exit("FAIL the page did not open")

    def call(self, method, **params):
        self.id += 1
        self.ws.send(json.dumps({"id": self.id, "method": method, "params": params}))
        while True:
            reply = json.loads(self.ws.recv())
            if reply.get("id") == self.id:
                return reply.get("result", reply)

    def run(self, js):
        r = self.call("Runtime.evaluate", expression=js, returnByValue=True, awaitPromise=True, userGesture=True)
        if "exceptionDetails" in r:
            raise RuntimeError(r["exceptionDetails"])
        return r.get("result", {}).get("value")

    def text(self, name):
        return self.run(f"document.getElementById('{name}').textContent")

    def wait(self, js, seconds=20):
        end = time.time() + seconds
        while time.time() < end:
            if self.run(js):
                return True
            time.sleep(.5)
        return False

    def loudest(self, seconds=2):
        """How far the page's own meter gets, in percent."""
        return self.run("""(async()=>{let m=0;const t=performance.now();while(performance.now()-t<%d){
            await new Promise(r=>setTimeout(r,50));m=Math.max(m,parseFloat(mtrL.style.width)||0)}return m})()""" % (seconds * 1000))

    def brightness(self):
        """How bright the picture is on average, from 0 to 255. Read right after a frame is drawn."""
        return self.run("""new Promise(r=>requestAnimationFrame(()=>{const d=document.createElement('canvas');d.width=d.height=32;
            const x=d.getContext('2d');x.drawImage(document.getElementById('c'),0,0,32,32);
            r(x.getImageData(0,0,32,32).data.reduce((s,v,i)=>i%4<3?s+v:s,0)/3072)}))""")


def open_app():
    adb("shell", "am", "start", "-W", "-n", f"{APP}/.MainActivity")


def tone(blocked, tune=False):
    adb("shell", "am", "force-stop", TONE)
    adb("shell", "am", "start", "-W", "-n", f"{TONE}/.ToneActivity", "--ez", "blocked", str(blocked).lower(),
        "--ez", "tune", str(tune).lower())
    # A slow virtual phone needs a while. An app that goes to the back before it plays may stay silent.
    for _ in range(20):
        if re.search(r"AudioPlaybackConfiguration.*state:started.*USAGE_MEDIA", adb("shell", "dumpsys", "audio")):
            break
        time.sleep(1)
    else:
        print("the music app isn't playing", flush=True)
    time.sleep(1)


def photo_in_log(page, name):
    """A small picture of the page in the log, for reading a run without downloading its files."""
    full = adb("exec-out", "screencap", "-p", binary=True)
    with open(f"shots/{name}.png", "wb") as f:
        f.write(full)
    small = subprocess.run(["convert", "-", "-resize", "360x", "-quality", "50", "jpg:-"],
                           input=full, capture_output=True).stdout
    print(f"PICTURE {name} " + base64.b64encode(small).decode(), flush=True)


def stopped(kind, error, trace):
    """If the app closes in the middle of something, say why before giving up."""
    sys.__excepthook__(kind, error, trace)
    if issubclass(kind, (websocket.WebSocketException, OSError)):
        shot("closed")
        time.sleep(2)
        print("closed with Play services:", closed_with_play_services())
        why_it_stopped()



debug_apk, tone_apk, part = sys.argv[1:4]
subprocess.run(["mkdir", "-p", "shots"], check=True)
for apk in debug_apk, tone_apk:
    subprocess.run(["adb", "install", "-r", apk], check=True, capture_output=True)
adb("logcat", "-G", "8M")
adb("shell", "wm", "size", "540x1170")
adb("shell", "wm", "density", "220")
adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")
time.sleep(5)
open_app()
answer_prompts(2)
page = Page()
print("WebView:", page.run("navigator.userAgent"))
page.wait("camBtn.classList.contains('on')", 40)
time.sleep(3)
dismiss_hint()

ASK = """(async()=>{const o={size:[c.width,c.height]};
for(const codec of ['avc1.640028','avc1.640033','avc1.42E01E','avc1.42E033','vp8','vp09.00.40.08'])for(const [w,h] of [[c.width,c.height],[c.width&~15,c.height&~15],[640,480]])
 for(const hw of ['no-preference','prefer-hardware']){let r;try{r=(await VideoEncoder.isConfigSupported({codec,width:w,height:h,bitrate:8e6,framerate:60,hardwareAcceleration:hw})).supported}catch(e){r=String(e)}o[codec+' '+w+'x'+h+' '+hw]=r}
for(const t of ['video/mp4;codecs=avc1.640028','video/mp4;codecs=avc1.42E01E','video/mp4','video/webm;codecs=vp8'])try{const r=await navigator.mediaCapabilities.encodingInfo({type:'record',video:{contentType:t,width:c.width,height:c.height,bitrate:8e6,framerate:60}});o['caps '+t]=[r.supported,r.smooth,r.powerEfficient]}catch(e){o['caps '+t]=String(e)}
return JSON.stringify(o)})()"""
for k, v in json.loads(page.run(ASK)).items():
    print("ASK", k, v, flush=True)

TRY = """(async(list,wait)=>{const t0=performance.now(),log=[],say=(...a)=>{const s=Math.round(performance.now()-t0)+' '+a.join(' ');log.push(s);console.log('PROBE '+s)};
let last=performance.now(),most=0,over=0;const tick=setInterval(()=>{const n=performance.now(),g=n-last;last=n;most=Math.max(most,g);if(g>100)over+=g-100},15);
let r,i=0;const go=()=>{const mt=list[i++],st=c.captureStream(60),x=r=new MediaRecorder(st,{mimeType:mt,videoBitsPerSecond:8e6,videoKeyFrameIntervalDuration:1000});let got=0;
 x.ondataavailable=e=>{got+=e.data.size;say('data',e.data.size)};x.onstop=()=>{say('stop',mt,got,x.mimeType);st.getTracks().forEach(t=>t.stop())};
 x.onerror=e=>{say('error',e.error&&e.error.name,e.error&&e.error.message,x.state);if(i<list.length){const next=()=>{try{x.state!=='inactive'&&x.stop()}catch(e){}go()};wait?setTimeout(next,wait):next()}};
 x.start(1000);say('start',mt)};
go();await new Promise(r=>setTimeout(r,5000));try{r.state!=='inactive'&&r.stop()}catch(e){}await new Promise(r=>setTimeout(r,700));clearInterval(tick);
log.push('longest wait '+Math.round(most)+', over 100: '+Math.round(over));return JSON.stringify(log)})(%s,%d)"""
HIGH, BASE = "video/mp4;codecs=avc1.640028,mp4a.40.2", "video/mp4;codecs=avc1.42E01E,mp4a.40.2"
BARE, OPUS, MP4, VP9, VP8 = "video/mp4;codecs=avc1", "video/mp4;codecs=avc1,opus", "video/mp4", "video/webm;codecs=vp9,opus", "video/webm;codecs=vp8,opus"
PARTS = {
    "one": [("high alone", [HIGH], 0)] * 5 + [("base alone", [BASE], 0)] * 4 + [("vp8 alone", [VP8], 0)] * 3,
    "two": [("high, then the rest at once", [HIGH, BASE, BARE, MP4, VP9, VP8], 0)] * 6 + [("mp4 alone", [MP4], 0)] * 3 + [("vp9 alone", [VP9], 0)] * 3,
    "three": [("high, then the rest later", [HIGH, BASE, BARE, MP4, VP9, VP8], 400)] * 6 + [("mp4 alone", [MP4], 0)] * 3 + [("bare alone", [BARE], 0)] * 3,
}
result = {}
for name, formats, wait in PARTS[part]:
    adb("logcat", "-c")
    try:
        out = page.run(TRY % (json.dumps(formats), wait))
        result.setdefault(name, []).append("ok")
    except (websocket.WebSocketException, OSError) as e:
        result.setdefault(name, []).append("CRASH")
        out = "CRASH " + str(e)
    print("TRY", name, out, flush=True)
    log = adb("logcat", "-d")
    print("\n".join("   " + l[:230] for l in log.splitlines() if re.search(r"PROBE|ncoder|MediaCodec|c2\.|signal 11|has died|VideoEncode", l) and "DEBUG" not in l)[-5000:], flush=True)
    if "CRASH" in out:
        time.sleep(4)
        open_app()
        page = Page()
        page.wait("camBtn.classList.contains('on')", 40)
        time.sleep(3)
print("RESULT", part, json.dumps(result))
