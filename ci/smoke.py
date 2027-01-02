"""Exercise one app session across two resizes on a fresh API 35 emulator."""
from pathlib import Path
import re
import json
import base64
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "org.amnezia.awg.rust"
APP = PACKAGE
LABEL = "Добавить туннель"
SCREENS = [
    ("inner", 1418, 1536, 270),
    ("outer", 1080, 1920, 420),
    ("reopened", 1418, 1536, 270),
]
RECT = re.compile(r"\[(-?\d+),\s*(-?\d+)\]\[(-?\d+),\s*(-?\d+)\]")


def adb(*args, timeout=35):
    # -e avoids changing the display of a USB-connected phone.
    return subprocess.check_output(["adb", "-e", *args], timeout=timeout)


def shell(*args):
    return adb("shell", *args).decode().strip()


def system_bars(width, height, dpi):
    # API 35 dumpsys uses mType, mFrame, mVisible. Handle unprefixed variants too.
    bars = []
    for line in shell("dumpsys", "window", "displays").splitlines():
        if not re.search(r"(?:mType|type)=(statusBars|navigationBars|captionBar|displayCutout)\b", line):
            continue
        if not re.search(r"(?:mVisible|visible)=true\b", line):
            continue
        bounds = RECT.search(line)
        if bounds:
            bars.append(tuple(map(int, bounds.groups())))
    if not bars:
        # Some emulator builds omit InsetsSource details. Still reserve the
        # standard status and gesture bars instead of trusting raw pixel bounds.
        inset = round(24 * dpi / 160)
        bars = [(0, 0, width, inset), (0, height - inset, width, height)]
    return bars


def check_button(tree, width, height, bars):
    for node in tree.iter("node"):
        if node.get("package") != APP or node.get("text", "").strip().casefold() != LABEL.casefold():
            continue
        if node.get("enabled") != "true" or node.get("clickable") != "true":
            raise AssertionError("Add button is disabled or cannot be clicked")
        x, y, right, bottom = map(int, RECT.fullmatch(node.attrib["bounds"]).groups())
        if not (0 < x < right < width and 0 < y < bottom < height):
            raise AssertionError(f"Add button reaches a screen edge: {node.get('bounds')}")
        for left, top, r, b in bars:
            if x < r and y < b and right > left and bottom > top:
                raise AssertionError(f"Add button {node.get('bounds')} overlaps system UI {(left, top, r, b)}")
        if APP.endswith(".smoke"):
            first = next((v for v in tree.iter("node") if v.get("text") == "Demo A"), None)
            assert first is not None, "First profile missing"
            fx, fy, fr, fb = map(int, RECT.fullmatch(first.get("bounds")).groups())
            assert 0 < fx < fr < width and 0 < fy < fb < y
            assert not any(fx < r and fy < b and fr > l and fb > t for l,t,r,b in bars), "First row overlaps OS"
            switches = [v for v in tree.iter("node") if v.get("class") == "android.widget.Switch"]
            assert len(switches) == 2
            assert int(RECT.fullmatch(switches[0].get("bounds")).group(3)) > 0.75 * width, "Empty side panel"
        return node.get("bounds")
    raise AssertionError(f"Missing visible button: {LABEL}")


def capture(label, width, height, dpi, pid):
    screenshot = ROOT / f"smoke-{label}.png"
    xml = f"/sdcard/awg-{label}.xml"
    for attempt in range(4):
        time.sleep(1)
        png = adb("exec-out", "screencap", "-p")
        screenshot.write_bytes(png)
        try:
            if struct.unpack(">II", png[16:24]) != (width, height):
                raise AssertionError("Emulator display has not resized")
            shell("rm", "-f", xml)
            shell("uiautomator", "dump", xml)
            tree = ET.fromstring(adb("exec-out", "cat", xml))
            bars = system_bars(width, height, dpi)
            bounds = check_button(tree, width, height, bars)
            if shell("pidof", APP) != pid:
                raise AssertionError("App process restarted during resize")
            print(f"{label}: {width}x{height} @ {dpi} dpi, pid {pid}, button {bounds}, insets {bars}")
            return
        except (AssertionError, ET.ParseError, subprocess.CalledProcessError):
            if attempt == 3:
                raise


def click_text(label):
    for _ in range(5):
        path = "/sdcard/awg-menu.xml"
        shell("uiautomator", "dump", path)
        tree = ET.fromstring(adb("exec-out", "cat", path))
        node = next((x for x in tree.iter("node") if x.get("text") == label), None)
        if node is not None:
            x,y,r,b = map(int, RECT.fullmatch(node.get("bounds")).groups())
            shell("input","tap",str((x+r)//2),str((y+b)//2))
            return
        time.sleep(1)
    raise AssertionError("Missing menu option: "+label)

def check_tile_prompt():
    path="/sdcard/awg-tile.xml"
    for _ in range(5):
        time.sleep(1)
        shell("uiautomator","dump",path)
        tree=ET.fromstring(adb("exec-out","cat",path))
        nodes=list(tree.iter("node"))
        system_ui=any(x.get("package")=="com.android.systemui" and "AmneziaWG" in x.get("text","") for x in nodes)
        fallback=any(x.get("package")==APP and "Дважды проведите вниз" in x.get("text","") for x in nodes)
        if system_ui or fallback:
            print("Tile menu reached "+("system prompt" if system_ui else "manual fallback"))
            # Explicitly decline the system offer if its standard button is exposed.
            decline=next((x for x in nodes if x.get("text","").casefold() in ("cancel","no thanks","don’t add","don\'t add","not now","отмена","не добавлять")),None)
            if decline is not None:
                x,y,r,b=map(int,RECT.fullmatch(decline.get("bounds")).groups());shell("input","tap",str((x+r)//2),str((y+b)//2))
            else: shell("input","keyevent","KEYCODE_BACK")
            return
    raise AssertionError("No tile prompt or fallback")

def main(apk, populated=False):
    global APP
    APP = PACKAGE + (".smoke" if populated else "")
    adb("wait-for-device", timeout=90)
    print(adb("install", "-r", str(apk.resolve()), timeout=120).decode())
    shell("pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
    if populated:
        # Generated fixtures live only in the debuggable test package on this emulator.
        def sample(n):
            key = base64.b64encode(bytes([n])*32).decode()
            peer = base64.b64encode(bytes([n+1])*32).decode()
            return (f"[Interface]\nAddress=10.0.0.2/32\nPrivateKey={key}\n"
                    f"[Peer]\nPublicKey={peer}\nEndpoint=192.0.2.1:1234\nAllowedIPs=0.0.0.0/0\n")
        sample_data = json.dumps({"Demo A":sample(1),"Demo B":sample(3)}).encode()
        shell("run-as",APP,"mkdir","-p","no_backup")
        subprocess.run(["adb","-e","exec-in","run-as",APP,"tee","no_backup/profiles.json"],
                       input=sample_data, check=True, stdout=subprocess.DEVNULL, timeout=15)
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    pid = None
    try:
        for label, width, height, dpi in SCREENS:
            shell("wm", "size", f"{width}x{height}")
            shell("wm", "density", str(dpi))
            if pid is None:
                print(shell("am", "start", "-W", "-S", "-n", f"{APP}/{PACKAGE}.MainActivity"))
                pid = shell("pidof", APP)
                if not pid:
                    raise AssertionError("App did not start")
                check_tile_prompt()
            capture(("profiles-" if populated else "") + label, width, height, dpi, pid)
        # Relaunch with existing preferences; the prompt must not recur.
        shell("am","force-stop",APP)
        shell("am","start","-W","-n",f"{APP}/{PACKAGE}.MainActivity")
        reopened_pid=shell("pidof",APP)
        capture(("profiles-" if populated else "")+"after-decline",width,height,dpi,reopened_pid)
    finally:
        shell("wm", "size", "reset")
        shell("wm", "density", "reset")


if __name__ == "__main__":
    main(Path(sys.argv[1]))
    if len(sys.argv) > 2:
        main(Path(sys.argv[2]), True)
