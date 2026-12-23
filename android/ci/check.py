"""Uses the meter on a virtual phone the way a person would, with a second app as the music player."""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

METER = "io.github.coalescentdivide.levelmeter"
TONE = "io.github.coalescentdivide.tone"


def adb(*args, binary=False):
    out = subprocess.run(["adb", *args], capture_output=True, timeout=120).stdout
    return out if binary else out.decode(errors="replace")


def crashes():
    print(adb("logcat", "-b", "crash", "-d")[-6000:])
    print(adb("shell", "dumpsys", "activity", "activities")[:3000])


def shot(name):
    with open(f"shots/{name}.png", "wb") as f:
        f.write(adb("exec-out", "screencap", "-p", binary=True))


def screen():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    try:
        return list(ET.fromstring(adb("exec-out", "cat", "/sdcard/ui.xml")).iter("node"))
    except ET.ParseError:
        return []


def tap(pattern, timeout=40):
    """Taps the first enabled item whose text matches. Returns its text."""
    end = time.time() + timeout
    nodes = []
    while time.time() < end:
        nodes = screen()
        for n in nodes:
            if n.get("enabled") == "true" and re.fullmatch(pattern, n.get("text", ""), re.I):
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                print("tapped:", n.get("text"), flush=True)
                return n.get("text")
        time.sleep(1)
    shot("stuck")
    crashes()
    sys.exit(f"no button matching {pattern}; on screen: {[n.get('text') for n in nodes if n.get('text')]}")


failures = []


def expect(what, state, above=None, seconds=12):
    """Waits for the meter to log this state, with a level above the given one if there is one."""
    adb("logcat", "-c")
    end = time.time() + seconds
    lines = []
    while time.time() < end:
        time.sleep(1)
        lines = re.findall(r"state=\w+ peak=-?\d+ updates=\d+", adb("logcat", "-d", "-s", "LevelMeter:I"))
        for line in lines:
            s, peak = re.match(r"state=(\w+) peak=(-?\d+)", line).groups()
            if s == state and (above is None or int(peak) > above):
                print(f"PASS {what}: {line}", flush=True)
                return int(peak)
    print(f"FAIL {what}: wanted {state} above {above}, got {lines}", flush=True)
    shot(f"failed-{len(failures)}")
    flinger = adb("shell", "dumpsys", "media.audio_flinger")
    print("\n".join(l for l in flinger.splitlines()
                    if re.search(r"Output thread|Standby|Effect|Session|isualizer|Tracks|volume", l))[:5000])
    failures.append(what)


def meter():
    """Opens the meter, trying again if the virtual phone is still busy starting up."""
    for _ in range(6):
        print(adb("shell", "am", "start", "-W", "-n", f"{METER}/.MainActivity"), flush=True)
        time.sleep(2)
        nodes = screen()
        if any(n.get("package") == METER for n in nodes):
            return
        for n in nodes:
            if n.get("text") == "Wait":  # "... isn't responding"
                x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
        time.sleep(3)
    shot("not-open")
    crashes()
    sys.exit("the meter did not open")


def tone(*extra):
    adb("shell", "am", "force-stop", TONE)
    adb("shell", "am", "start", "-n", f"{TONE}/.ToneActivity", *extra)


subprocess.run(["mkdir", "-p", "shots"], check=True)
for apk in sys.argv[1:]:
    print(subprocess.run(["adb", "install", "-r", apk], check=True, capture_output=True, text=True).stdout)

meter()
shot("1-start")
tap("Start listening")
tap("While using the app|Allow|Only this time")
expect("nothing playing", "WAITING")

tap("Play test beep")
expect("own test beep", "HEARING")
time.sleep(5)
expect("after the beep", "WAITING", seconds=5)

for name, blocked in ("an app that allows recording", "false"), ("an app that blocks recording", "true"):
    tone("--ez", "blocked", blocked)
    time.sleep(2)
    meter()
    level = expect(name, "HEARING")
    if blocked == "false":
        # Android 10 stops short of full volume here, so check for a clear rise and not for one exact level.
        adb("shell", "input", "keyevent", *["KEYCODE_VOLUME_UP"] * 15)
        expect(name + ", turned up", "HEARING", above=(level or -60) + 10)
    shot("blocked-" + blocked)

adb("shell", "am", "force-stop", TONE)
time.sleep(2)
expect("quiet again", "WAITING")
tap("Stop listening")
tap("Start listening")
expect("after a restart", "WAITING")
if failures:
    crashes()
    sys.exit(f"FAILED: {failures}")
print("ALL PASSED")
