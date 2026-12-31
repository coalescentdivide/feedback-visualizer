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
    end, words, asked = time.time() + seconds, [], None
    while time.time() < end:
        nodes = screen()
        words = [n.get("text") for n in nodes if n.get("text")]
        button = next((n for n in nodes if re.fullmatch("Start( now| recording| sharing)?|Share screen|Next" if yes else "Cancel",
                                                        n.get("text", ""), re.I)), None)
        if button is None and asked:
            return asked
        if button is not None:  # still there after a tap: a slow phone wasn't ready for it
            asked = asked or words
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", button.get("bounds")))
            adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        time.sleep(1)
    print("no question from Android:", words, flush=True)
    return None


# What the newest clip sounds like: its length, how loud it is, how long it is silent after its sound starts, and
# the pitch of its longest stretch without a hole.
HEAR = """(async()=>{const g=await new Promise(r=>{const o=indexedDB.open('fbviz-gallery',1);o.onsuccess=()=>{
        const q=o.result.transaction('caps').objectStore('caps').getAll();q.onsuccess=()=>r(q.result.filter(x=>/video/.test(x.type)).at(-1))}});
    const out={type:g.type,dur:+g.dur.toFixed(1),size:g.blob.size};let b;
    try{b=await new OfflineAudioContext(2,48000,48000).decodeAudioData(await g.blob.arrayBuffer())}catch(e){out.none=String(e);return JSON.stringify(out)}
    const d=b.getChannelData(0),N=480,env=[];for(let i=0;i+N<=d.length;i+=N){let s=0;for(let k=0;k<N;k++)s+=d[i+k]**2;env.push(Math.sqrt(s/N))}
    const at=env.findIndex(v=>v>.02);out.sides=b.numberOfChannels;out.len=+b.duration.toFixed(1);out.starts=at*.01;if(at<0)return JSON.stringify(out);
    let run=0,to=0;env.reduce((n,v,i)=>{n=v>.02?n+1:0;if(n>run){run=n;to=i}return n},0);
    let ups=0;for(let i=(to-run+3)*N;i<(to-1)*N;i++)if(d[i-1]<0&&d[i]>=0)ups++;
    out.run=+(run*.01).toFixed(2);out.hz=Math.round(ups/((run-4)*.01));out.loud=+env.slice(to-run+1,to+1).sort((a,b)=>a-b)[run>>1].toFixed(3);
    out.holes=+(env.slice(at,-20).filter(v=>v<.02).length*.01).toFixed(2);return JSON.stringify(out)})()"""


# The page hands the sound on every 15 ms and keeps 100 ms in store. With no graphics chip it can take longer than
# that to draw one picture. late: how much longer than the store lasts, all together, in seconds.
WATCH = """(()=>{const w=window.watched={longest:0,late:0};let last=performance.now();clearInterval(window.watching);
    window.watching=setInterval(()=>{const now=performance.now(),d=now-last;last=now;w.longest=Math.max(w.longest,Math.round(d));
        if(d>60)w.late+=(d-60)/1000},15)})()"""


def clip(page, answer=None, seconds=8):
    """Records a clip. Returns what the page said, what Android asked and what the clip sounds like.
    Some WebViews offer a format they make nothing with. The page notices within 4 s and starts over."""
    page.run(WATCH + ";capVideo.click();shutter.click()")
    asked = answer_clip_prompt(answer) if answer is not None else None
    going = page.wait("document.body.classList.contains('recording')", 20)
    time.sleep(1)
    said = page.text("status")
    time.sleep(seconds)
    tag = page.text("recTime")
    page.run("shutter.click()")
    done = page.wait("/^(Clip|Nothing)/.test(document.getElementById('status').textContent)") and page.text("status")
    watched = json.loads(page.run("JSON.stringify(watched)"))
    heard = json.loads(page.run(HEAR)) if str(done).startswith("Clip") else {}
    return going, said, tag, done, asked, heard | watched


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
    print("PAGE\n" + adb("logcat", "-d", "-s", "FeedbackPage")[-5000:])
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


sys.excepthook = stopped
debug_apk, tone_apk, release_apk = sys.argv[1:4]
subprocess.run(["mkdir", "-p", "shots"], check=True)
for apk in debug_apk, tone_apk:
    subprocess.run(["adb", "install", "-r", apk], check=True, capture_output=True)
adb("logcat", "-G", "8M")
# The build machine draws everything without a graphics chip, so give it a smaller screen to fill, and
# don't let "System isn't responding" cover the app while it catches up.
adb("shell", "wm", "size", "540x1170")
adb("shell", "wm", "density", "220")
adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")
leave_play_services_out()
time.sleep(5)

open_app()
answer_prompts(2)
page = Page()
print("WebView:", page.run("navigator.userAgent"))
browser = int(re.search(r"Chrome/(\d+)", page.run("navigator.userAgent"))[1])
check("the page is running", page.wait("document.querySelectorAll('#presets button').length>3"))
check("phone audio is the sound source", page.run("srcPhone.classList.contains('on')&&!srcPhone.hidden"))
check("the camera is on", page.wait("camBtn.classList.contains('on')", 40), page.text("status"))
time.sleep(3)
dismiss_hint()
check("the picture fits between the two bars", page.run("""(()=>{const c=document.getElementById('c').getBoundingClientRect(),
    t=topbar.getBoundingClientRect(),d=deck.getBoundingClientRect(),s=safe.offsetHeight;
    return c.top>=t.bottom-1&&c.bottom<=d.top+1&&lightBtn.getBoundingClientRect().top>=s&&d.bottom<=innerHeight+1})()"""),
      page.run("JSON.stringify([safe.offsetHeight,topbar.offsetHeight,deck.offsetHeight,innerWidth,innerHeight])"))
print("camera hole:", re.findall(r"DisplayCutout\{insets=Rect\([^)]*\)", adb("shell", "dumpsys", "window", "displays"))[:1],
      re.findall(r"camera hole: .*", adb("logcat", "-d", "-s", "FeedbackPage:I")), flush=True)
photo_in_log(page, "start")
page.run("statBtn.click()")

# A clip has the sound of what plays. Android asks once, and an app can refuse.
# WebView before version 110 has no silent output for the clip's sound. Here it plays to a sound card that isn't
# there, at an uneven pace, so its length and pitch say little.
tone(False)
open_app()
page.wait("/Hearing/.test(phoneNote.textContent)")
page.wait("camBtn.classList.contains('on')", 40)
going, said, tag, done, asked, heard = clip(page, answer=False)
check("a no records the picture only", going and asked and "needs your OK" in said and "no sound" in tag, f"{asked} {said} {tag} {done} {heard}")
going, said, tag, done, asked, heard = clip(page, answer=True)
check("Android asks before a clip gets sound", bool(asked), asked)
check("a clip has the sound of the music app", going and "with the phone's sound" in said and "no sound" not in tag
      and abs(heard.get("hz", 0) - 440) < (12 if browser >= 110 else 60) and heard["loud"] > .1 and heard["sides"] == 2, f"{said} {tag} {done} {heard}")
check("without holes, as far as the page kept up", heard.get("holes", 9) < heard["late"] + .1 and heard.get("starts", 9) < 1, heard)
check("the sound is as long as the picture", browser < 110 or heard.get("len", 0) > heard.get("dur", 99) - 1, heard)
print("recorder:", re.findall(r"took .*|could not .*|reading failed.*|\w+(?:Exception|Error): .*", adb("logcat", "-d", "-s", "FeedbackClip")), flush=True)
photo_in_log(page, "clip")
going, said, tag, done, asked, heard = clip(page)
check("the next clip doesn't ask again", going and abs(heard.get("hz", 0) - 440) < (12 if browser >= 110 else 60), f"{said} {tag} {done} {heard}")
check("the picture still hears the music", "Hearing" in page.text("phoneNote"), page.text("phoneNote"))
# Music that is never the same twice shows how far the recording runs ahead of what the picture follows.
tone(False, tune=True)
open_app()
page.wait("/Hearing/.test(phoneNote.textContent)")
adb("logcat", "-c")
# A virtual phone that stalls while it listens can't tell, and then the page goes by the usual 100 ms. So up to three clips.
for n in range(1, 4):
    going, said, tag, done, asked, heard = clip(page, answer=True if n == 1 else None)
    log = adb("logcat", "-d", "-s", "FeedbackClip")
    ahead = [int(ms) / 6 for ms in re.findall(r"ahead by (-?\d+)", log)]
    if ahead:
        break
check("the sound is lined up with the picture", going and ahead and -100 <= ahead[-1] < 1000, f"clip {n}, ms ahead: {ahead} {heard}")
print("recorder:", re.findall(r"took .*|could not .*|\w+(?:Exception|Error): .*", log), flush=True)
tone(True)
open_app()
page.wait("/Hearing/.test(phoneNote.textContent)")
going, said, tag, done, asked, heard = clip(page, answer=True)
check("leaving the app gives the permission back", bool(asked), asked)
check("an app that blocks recording stays out of the clip", going and "doesn't let others record" in said and "no sound" in tag
      and not heard.get("loud"), f"{said} {tag} {done} {heard}")
# The newest clip went to Photos by itself. The button in the viewer knows, and opens it there.
page.run("galQuick.click()")
check("the viewer says the clip is in Photos", page.wait("vSave.textContent==='Open in Photos'", 15), page.text("vSave"))
time.sleep(1)
photo_in_log(page, "viewer")
page.run("vSave.click()")
time.sleep(6)
focus = re.findall(r"mCurrentFocus=.*", adb("shell", "dumpsys", "window"))
check("and opens it there", focus and APP not in focus[0], focus)
open_app()
time.sleep(2)
adb("shell", "rm", "-f", "'/sdcard/Movies/Kaleidolon/'*")
adb("shell", "content", "delete", "--uri", "content://media/external/video/media")
page.run("""window.told=[];new MutationObserver(()=>told.push(document.getElementById('status').textContent))
    .observe(document.getElementById('status'),{childList:true,characterData:true,subtree:true});vClose.click();galQuick.click()""")
again = page.wait("vSave.textContent==='Save to Photos'", 10)
page.run("vSave.click()")
check("a clip deleted from Photos can be saved again", again and page.wait("vSave.textContent==='Open in Photos'", 15)
      and page.run("told.includes('Saved to Photos')"), page.run("told.join(' / ')"))
page.run("vClose.click();capPhoto.click()")
adb("shell", "am", "force-stop", TONE)
page.run("toggle.click()")
page.run("[...document.querySelectorAll('#tabs button')].find(b=>/input/i.test(b.textContent)).click()")
check("quiet when nothing plays", page.wait("/No sound on the phone/.test(phoneNote.textContent)"), page.text("phoneNote"))
time.sleep(3)  # the meter falls slowly
check("the meter is still", page.loudest() < 2)

for blocked in False, True:
    name = "an app that blocks recording" if blocked else "an app that allows recording"
    tone(blocked)
    open_app()
    heard = page.wait("/Hearing/.test(phoneNote.textContent)")
    level = page.loudest()
    check("hears " + name, heard and level > 43, f"{page.text('phoneNote')} meter {level:.0f}%")
print("overlay:", page.text("hud").replace("\n", " | "))
photo_in_log(page, "hearing")

# The volume must not change how strongly the picture reacts.
adb("shell", "input", "keyevent", *["KEYCODE_VOLUME_UP"] * 3)
time.sleep(3)
before = page.loudest()
adb("shell", "input", "keyevent", *["KEYCODE_VOLUME_UP"] * 4)
time.sleep(3)
after = page.loudest()
check("same reaction when turned up", before > 43 and abs(after - before) < 12, f"{before:.0f}% then {after:.0f}%")

# The sound level is the user's own: a quarter of it is a quarter of the meter.
at = {}
for part in 1, .25, 0:
    page.run(f"r_lev.value={part};r_lev.dispatchEvent(new Event('input'))")
    time.sleep(3)  # the meter falls slowly
    at[part] = page.loudest()
check("the sound level scales what it hears", at[1] > 43 and abs(at[.25] - at[1] / 4) < 8 and at[0] < 2, at)
page.run("r_lev.value=1;r_lev.dispatchEvent(new Event('input'))")
# The Mixer lists everything that moves, with a live level. Out of the box that's the zoom, with the sound.
page.run("for(const id of ['f_zoom','tr_zoom']){const e=document.getElementById(id);e.value='0';e.dispatchEvent(new Event('change'))}")
page.run("document.querySelector('#modes [data-m=mixer]').click()")
moves = page.wait("""(()=>{const b=document.querySelectorAll('#live .live');return b.length===1&&b[0].dataset.k==='zoom'
    &&+b[0].querySelector('.lv i').style.transform.match(/[\\d.]+/)[0]>.4})()""", 10)
check("the Mixer shows what follows the sound", moves, page.run("live.textContent"))
# Something that moves by itself joins it, after the ones that follow the sound.
page.run("a_rot.click();mt_rot.querySelector('[data-t=auto]').click()")
both = page.wait("live.textContent==='SoundZoomAutoRotate'", 10)
levels = set()
for _ in range(8):
    levels.add(page.run("(document.querySelector('#live [data-k=rot] .lv i')||{style:{}}).style.transform"))
    time.sleep(.5)
check("and what moves by itself", both and len(levels) > 3, f"{page.run('live.textContent')} {sorted(levels, key=str)}")
photo_in_log(page, "live")
page.run("a_rot.click()")
# The Bass dial shows the spectrum of the phone's own audio. The other app plays one note, at 440 Hz.
BARS = """(()=>{const c=document.querySelector('#spec canvas'),r=c.width/c.clientWidth,w=c.clientWidth-20,n=Math.floor(w/7),h=c.clientHeight-22,
    d=c.getContext('2d').getImageData(0,0,c.width,c.height).data,out=[];
    for(let i=0;i<n;i++){let most=0;for(const at of [.3,.7]){const x=Math.round((10+(i+at)*w/n)*r);if(d[(Math.round(4*r)*c.width+x)*4+3]>60)continue;
        let k=0;for(let y=Math.floor(6*r);y<Math.floor((6+h)*r);y++)if(d[(y*c.width+x)*4+3]>100)k++;most=Math.max(most,k/(h*r))}
        out.push([Math.round(30*Math.pow(16000/30,(i+.5)/n)),+most.toFixed(2)])}
    return JSON.stringify([out,document.querySelector('#spec p').hidden])})()"""
page.run("document.querySelector('#tiles [data-k=lowhz]').click()")
time.sleep(3)
bars, quiet_note = json.loads(page.run(BARS))
note = max(bars, key=lambda b: b[1])
rest = max(b[1] for b in bars if b[0] > 1500)
check("the spectrum shows the note that plays", 380 < note[0] < 510 and note[1] > .6 and rest < note[1] - .3 and quiet_note,
      f"{note}, above 1500 Hz {rest}, {bars}")
photo_in_log(page, "spectrum")
page.run("document.querySelector('#modes [data-m=mixer]').click()")
page.run("document.querySelector('#modes [data-m=mixer]').click()")

adb("shell", "am", "force-stop", TONE)
quiet = page.wait("/No sound on the phone/.test(phoneNote.textContent)")
time.sleep(3)
level = page.loudest()
check("falls quiet again", quiet and level < 2, f"{page.text('phoneNote')} meter {level:.0f}%")

page.run("shutter.click()")
check("takes a picture", page.wait("/Picture saved/.test(document.getElementById('status').textContent)"), page.text("status"))
print("formats:", page.run("""(async()=>{const out=[];
    for(const t of ['video/mp4;codecs=avc1.640028,mp4a.40.2','video/mp4;codecs=avc1.42E01E,mp4a.40.2','video/mp4;codecs=avc1,opus','video/mp4','video/webm;codecs=vp9,opus','video/webm;codecs=vp8,opus']){
        if(!MediaRecorder.isTypeSupported(t)){out.push(t+': not offered');continue}
        // Starting it anyway can close the page.
        if(/avc1\\.64/.test(t)&&!(await VideoEncoder.isConfigSupported({codec:'avc1.640033',width:1280,height:720})).supported){out.push(t+': offered, but no encoder');continue}
        const c=document.createElement('canvas');c.width=360;c.height=640;const x=c.getContext('2d');let size=0,err='',n=0;
        const draw=setInterval(()=>{x.fillStyle='hsl('+(n+=9)+' 90% 50%)';x.fillRect(0,0,360,640)},40);
        const r=new MediaRecorder(c.captureStream(30),{mimeType:t});r.ondataavailable=e=>size+=e.data.size;r.onerror=e=>err=' '+(e.error&&e.error.message);
        const end=new Promise(f=>r.onstop=f);r.start(500);await new Promise(f=>setTimeout(f,1500));if(r.state!=='inactive')r.stop();
        await Promise.race([end,new Promise(f=>setTimeout(f,3000))]);clearInterval(draw);out.push(t+': '+size+' bytes'+err)}
    return out.join('\\n         ')})()"""), flush=True)
page.run("pname.value='Test look';saveForm.requestSubmit()")
page.run("exp.click()")
check("backs up presets", page.wait("/Download folder/.test(document.getElementById('status').textContent)"), page.text("status"))
time.sleep(2)
files = adb("shell", "ls", "-l", "'/sdcard/Pictures/Kaleidolon'", "'/sdcard/Movies/Kaleidolon'", "/sdcard/Download")
check("the files are in the phone's own folders",
      all(re.search(p, files) for p in (r"[1-9]\d+ .*\.jpg", r"[1-9]\d+ .*\.(mp4|webm)", r"[1-9]\d+ .*presets.*\.json")), files)

dismiss_hint()  # on a slow virtual phone it can show up late, and it would take the Back press
adb("shell", "input", "keyevent", "KEYCODE_BACK")
check("Back closes the settings", page.wait("panel.classList.contains('hide')", 10),
      re.findall(r"mCurrentFocus=.*", adb("shell", "dumpsys", "window")))
time.sleep(3)
photo_in_log(page, "closed")
page.run("document.querySelector('#modes [data-m=mixer]').click()")
check("the Mixer starts with the phone", page.wait("/^Phone/.test(document.getElementById('tiles').textContent.trim())&&document.querySelector('#tiles [data-k=srcPhone]').classList.contains('on')", 10))
time.sleep(3)
photo_in_log(page, "menu")
adb("shell", "input", "keyevent", "KEYCODE_BACK")
check("Back closes a menu", page.wait("!strip.classList.contains('up')", 10))
page.run("cleanBtn.click()")
adb("shell", "input", "keyevent", "KEYCODE_BACK")
check("Back leaves full view", page.wait("!document.body.classList.contains('clean')", 10))
page.run("mirror.click()")
time.sleep(1)
page.run("undoBtn.click()")
check("undo", page.run("!mirror.classList.contains('on')&&!redoBtn.disabled"), page.text("status"))
page.run("redoBtn.click()")
# A playlist of two presets, three seconds each, then what was there before.
LOOK = "(s=>JSON.stringify(['zoom','rot','cam','blend','views','layer','kal'].map(k=>s[k])))(JSON.parse(localStorage.fbviz2))"
before = page.run(LOOK)
page.run("""document.querySelector('#modes [data-m=looks]').click();plName.value='Check';plForm.requestSubmit();
for(const n of ['Triangle','Prism'])[...plAdd.children].find(b=>b.dataset.id===n).click();
r_plt.value=3;r_plt.dispatchEvent(new Event('input'));r_plt.dispatchEvent(new Event('change'));plPlay.click()""")
on = "(document.querySelector('#queue .on')||{dataset:{}}).dataset.id"
turns = [page.wait(on + "==='" + n + "'", 25) for n in ("Triangle", "Prism", "Triangle")]
photo_in_log(page, "playlist")
page.run("plPlay.click()")
kept = page.run("(l=>l.lists[l.cur].items.join()+' '+l.lists[l.cur].every)(JSON.parse(localStorage['fbviz-lists']))")
check("a playlist goes round by itself and is kept", all(turns) and kept == "Triangle,Prism 3", f"{turns} {kept} {page.text('status')}")
page.run("plSel.value='';plSel.dispatchEvent(new Event('change'))")
check("all presets are there to go back to", page.run("document.querySelectorAll('#queue .chip').length") > 10)
page.run("document.querySelector('#modes [data-m=looks]').click()")
for _ in range(12):
    if page.run(LOOK) == before:
        break
    page.run("undoBtn.click()")
check("undo goes back to before the playlist", page.run(LOOK) == before, page.run(LOOK))
# The drops: the menu has them under one tile, and with all that's flat cut out of the source, or all that stands
# still, little of the room is left.
page.run("document.querySelector('#modes [data-m=source]').click();document.querySelector('#tiles [data-k=ckey]').click()")
tabs = page.run("[...document.querySelectorAll('#nest button')].map(b=>b.textContent.trim()).join()")
page.run("dBack.click()")
bright = [page.brightness()]
for k in ("kflt", "kmov"):
    page.run(f"r_kflt.value=0;r_kflt.dispatchEvent(new Event('input'));r_{k}.value=1;r_{k}.dispatchEvent(new Event('input'))")
    time.sleep(8)  # until the old picture has faded, on a slow virtual phone
    bright.append(page.brightness())
    photo_in_log(page, k)
page.run("r_kmov.value=0;r_kmov.dispatchEvent(new Event('input'))")
time.sleep(8)
bright.append(page.brightness())
check("the drops cut the source out and let it back in", tabs == "Dark,Bright,Gray,Static,Flat,Color,Which color"
      and max(bright[1:3]) < bright[0] / 2 and bright[3] > 2 * max(bright[1:3]), f"{tabs}, brightness {' '.join(f'{b:.1f}' for b in bright)}")
# The magic wand: with the camera turned all the way down the picture goes dark, and the wand brings it back.
# It makes the smallest move that does, so how far it turns the camera up depends on the scene.
page.run("r_cam.value=.01;r_cam.dispatchEvent(new Event('input'))")
time.sleep(8)  # until the old picture has faded, on a slow virtual phone
dark = page.brightness()
page.run("wandBtn.click()")
done = page.wait("!wandBtn.classList.contains('on')", 60)
said = page.text("status")
time.sleep(8)
lit = page.brightness()
check("the magic wand brings back a black picture", done and "Source strength: 1% to" in said and lit > 2 * dark and lit > 10,
      f"{said}, brightness {dark:.1f} then {lit:.1f}")
photo_in_log(page, "wand")
# The virtual back camera says it has a flash. The page has to get as far as switching it on.
page.run("lightBtn.click()")
lit = page.wait("lightBtn.getAttribute('aria-pressed')==='true'", 15)
check("the camera light goes on", lit, page.text("status"))
page.run("lightBtn.click()")
check("and off", page.wait("lightBtn.getAttribute('aria-pressed')==='false'", 15), page.text("status"))

# Full: the picture is as big as the screen. A dial opens in the shutter's place, and Back goes one step at a time.
page.run("aspect.value='fill';aspect.dispatchEvent(new Event('change'))")
time.sleep(2)
size = page.run("""(()=>{const c=document.getElementById('c').getBoundingClientRect();
    return JSON.stringify([c.left,c.top,c.right-innerWidth,c.bottom-innerHeight].map(Math.round))})()""")
check("Full fills the whole screen", size == "[0,0,0,0]", size)
page.run("document.querySelector('#modes [data-m=copies]').click()")
page.run("document.querySelector('#tiles [data-k=zoom]').click()")
time.sleep(2)
photo_in_log(page, "picture")
# While a finger turns the dial everything fades but the envelope.
x, y = json.loads(page.run("""(()=>{const r=ruler.getBoundingClientRect(),d=devicePixelRatio;
    return JSON.stringify([(r.left+r.width/2)*d,(r.top+r.height/2)*d].map(Math.round))})()"""))
drag = subprocess.Popen(["adb", "shell", "input", "swipe", str(x), str(y), str(x - 120), str(y), "8000"])
# A slow virtual phone can take seconds to notice the finger and draw the fade.
SEEN = """[document.body.classList.contains('adj'),...['env','mot','modes'].map(i=>getComputedStyle(document.getElementById(i)).opacity)].join()"""
seen, began = "", time.time()
while drag.poll() is None and seen != "true,1,0,0":
    seen = page.run(SEEN)
    time.sleep(.2)
took = time.time() - began
drag.wait()
check("only the envelope stays while the dial turns", seen == "true,1,0,0", f"{seen} after {took:.1f} s")
time.sleep(2)
up = "['shoot','strip','dial'].filter(i=>document.getElementById(i).classList.contains('up')).join()"
steps = [page.run(up)]
for _ in range(2):
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(2)
    steps.append(page.run(up))
check("Back goes from the dial to its menu to the shutter", steps == ["dial", "strip", "shoot"], steps)
page.run("aspect.value='auto';aspect.dispatchEvent(new Event('change'))")

# A phone has several back lenses and only one has the light. The page remembers that one by name, because
# its id changes with every start. This phone has just one, so let it remember the front camera instead.
# WebViews older than about 125 keep the names to themselves.
names = json.loads(page.run("""navigator.mediaDevices.enumerateDevices().then(l=>JSON.stringify(
    l.filter(d=>d.kind==='videoinput').map(d=>[d.label,!!d.deviceId])))"""))
print("cameras:", names, flush=True)
front = [label for label, known in names if known and "front" in label]
if front:
    page.run(f"localStorage['fbviz-lens']=JSON.stringify({{id:'gone',label:{json.dumps(front[0])}}});location.reload()")
    time.sleep(8)
    page.wait("window.camBtn&&camBtn.classList.contains('on')", 40)
    now = page.run("[...document.querySelectorAll('video')].map(v=>v.srcObject&&v.srcObject.getVideoTracks()[0].label).join()")
    check("opens the camera it remembers by name", now == front[0], f"{now}, wanted {front[0]}")
    page.run("delete localStorage['fbviz-lens']")

# A link to another site opens outside the app, tapped like a finger does. The next start brings the app back.
page.run("toggle.click();tb_general.click();about.open=true;document.querySelector('#about a').scrollIntoView({block:'center'})")
time.sleep(2)
x, y = json.loads(page.run("""(()=>{const r=document.querySelector('#about a').getBoundingClientRect(),d=devicePixelRatio;
    return JSON.stringify([(r.left+r.width/2)*d,(r.top+r.height/2)*d].map(Math.round))})()"""))
photo_in_log(page, "about")
adb("logcat", "-c")
adb("shell", "input", "tap", str(x), str(y))
time.sleep(5)
sent = re.findall(r"START u0 \{act=android.intent.action.VIEW [^}]*", adb("logcat", "-d", "-s", "ActivityTaskManager:I"))
check("the GitHub link opens outside the app", any("https://github.com" in i for i in sent), f"tapped {x},{y}: {sent}")

# Every start after the first one has no prompts to wait for, so the page and the window race each other.
for start in 2, 3:
    for attempt in 1, 2:
        page.ws.close()
        adb("shell", "am", "force-stop", APP)
        adb("logcat", "-c")
        open_app()
        began = time.time()
        try:
            page = Page()
            on = page.wait("camBtn.classList.contains('on')", 40)
            how = f"{time.time() - began:.0f} s, hidden {page.run('document.hidden')}, {page.text('status')}"
            kept = page.run("document.querySelectorAll('#mine .pr').length") == 1
            break
        except (websocket.WebSocketException, OSError) as e:
            on, how, kept = False, f"the app closed: {e}", False
            time.sleep(2)
            if not closed_with_play_services():
                why_it_stopped()
                break
            print("Play services restarted and took the app with it: once more", flush=True)
    check(f"the camera comes on at start {start}", on, how)
    check(f"the look and settings are kept at start {start}", kept)

# The version people install: same code, no debugging port. It must keep what was saved and hear sound.
subprocess.run(["adb", "install", "-r", release_apk], check=True, capture_output=True)
for attempt in 1, 2:
    adb("logcat", "-c")
    tone(True)
    open_app()
    time.sleep(12)
    pid = adb("shell", "pidof", APP).strip()
    log = adb("logcat", "-d", "-s", "FeedbackAudio:I", "FeedbackPage:I", "AndroidRuntime:E")
    # It must still be there after a while: on screen, never restarted, with the camera open.
    time.sleep(45)
    now = adb("shell", "pidof", APP).strip()
    if (pid and now == pid) or attempt == 2 or not closed_with_play_services():
        break
    print("Play services restarted and took the app with it: once more", flush=True)
print(log[-1500:])
check("the release build hears it too", "state=HEARING" in log and "FATAL" not in log)
focus = " ".join(re.findall(r"mCurrentFocus=.*", adb("shell", "dumpsys", "window")))
check("the release build stays open", pid != "" and now == pid and APP in focus, f"process {pid}, now {now}, {focus}")
camera = adb("shell", "dumpsys", "media.camera")
check("the release build has the camera open", re.search(r"Client Package Name: " + re.escape(APP), camera) is not None)
photo_in_log(page, "release")
if failures:
    why_it_stopped()

# Last, and only where the virtual phone draws through ANGLE: its older way of drawing takes the whole
# virtual phone down when surfaces change size quickly.
if "swangle" in "".join(sys.argv[4:]):
    subprocess.run(["adb", "install", "-r", debug_apk], check=True, capture_output=True)
    for attempt in 1, 2:
        adb("logcat", "-c")
        open_app()
        page = Page()
        try:
            page.wait("camBtn.classList.contains('on')", 40)
            for n in range(8):
                print("menu", n + 1, flush=True)
                page.run("toggle.click()")
                time.sleep(.3)
                page.run("toggle.click();document.querySelectorAll('#modes button')[%d].click()" % n)
                time.sleep(.2)
                page.run("document.querySelector('#tiles button:last-child').click()" if n in (1, 3, 4) else "0")
                time.sleep(.3)
            stayed = page.wait("camBtn.classList.contains('on')", 5)
        except websocket.WebSocketException as e:
            stayed = False
            print(e)
            time.sleep(2)
        if stayed or not closed_with_play_services():
            break
        print("Play services restarted and took the app with it: once more", flush=True)
    check("menus opened and closed in a hurry", stayed)

if failures:
    why_it_stopped()
    sys.exit(f"FAILED: {failures}")
print("ALL PASSED")
