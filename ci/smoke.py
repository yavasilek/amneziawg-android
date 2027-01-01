"""Exercise one app session across two resizes on a fresh API 35 emulator."""
from pathlib import Path
import re
import struct
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = "org.amnezia.awg.rust"
LABEL = "Добавить туннель"
SCREENS = [
    ("inner", 1418, 1536, 270),
    ("outer", 1080, 2340, 420),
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


def main(apk):
    adb("wait-for-device", timeout=90)
    print(adb("install", "-r", str(apk.resolve()), timeout=120).decode())
    shell("pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    pid = None
    try:
        for label, width, height, dpi in SCREENS:
            shell("wm", "size", f"{width}x{height}")
            shell("wm", "density", str(dpi))
            if pid is None:
                print(shell("am", "start", "-W", "-S", "-n", f"{APP}/.MainActivity"))
                pid = shell("pidof", APP)
                if not pid:
                    raise AssertionError("App did not start")
            capture(label, width, height, dpi, pid)
    finally:
        shell("wm", "size", "reset")
        shell("wm", "density", "reset")


if __name__ == "__main__":
    main(Path(sys.argv[1]))
