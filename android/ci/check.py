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


def expect(what, state, loud, seconds=20):
    """Waits for the meter to log this state with a level above or at silence."""
    adb("logcat", "-c")
    end = time.time() + seconds
    line = "nothing logged"
    while time.time() < end:
        time.sleep(1)
        for line in re.findall(r"state=\w+ peak=-?\d+ updates=\d+", adb("logcat", "-d", "-s", "LevelMeter:I")):
            s, peak = re.match(r"state=(\w+) peak=(-?\d+)", line).groups()
            if s == state and (int(peak) > -30) == loud:
                print(f"PASS {what}: {line}", flush=True)
                return
    shot("failed")
    crashes()
    print("players:", re.findall(r"AudioPlaybackConfiguration.*", adb("shell", "dumpsys", "audio")))
    print(adb("shell", "dumpsys", "audio")[:12000])
    print(adb("logcat", "-d", "-t", "200"))
    sys.exit(f"FAIL {what}: wanted {state}, last was {line}")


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
adb("shell", "cmd", "media_session", "volume", "--stream", "3", "--set", "8")

meter()
shot("1-start")
tap("Start listening")
tap("While using the app|Allow|Only this time")
expect("nothing playing", "WAITING", False)

tap("Play test beep")
expect("own test beep", "HEARING", True)
time.sleep(5)
expect("after the beep", "WAITING", False, seconds=5)

for name, blocked in ("an app that allows recording", "false"), ("an app that blocks recording", "true"):
    tone("--ez", "blocked", blocked)
    time.sleep(2)
    meter()
    expect(name, "HEARING", True)
    shot("blocked-" + blocked)

adb("shell", "am", "force-stop", TONE)
expect("quiet again", "WAITING", False)
tap("Stop listening")
tap("Start listening")
expect("after a restart", "WAITING", False)
print("ALL PASSED")
