#!/usr/bin/env python3
"""Opens the shrunk app on a running emulator: main screen, settings to their end, and back.

R8 takes out what it believes unused, and a wrong belief shows only when the code is called. The device
tests keep parts of Compose for their own use, so this looks at the app exactly as it is shipped.
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.abdullah.visionbridge.stable"


def adb(*args: str) -> str:
    return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=90).stdout


def screen() -> list[tuple[str, tuple[int, int]]]:
    """What a screen reader would find: each text or label, and the middle of it."""
    for _ in range(8):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        text = adb("exec-out", "cat", "/sdcard/ui.xml")
        if "<hierarchy" in text:
            found = []
            for node in ET.fromstring(text[text.index("<"):]).iter("node"):
                label = (node.get("text") or "") + " " + (node.get("content-desc") or "")
                x0, y0, x1, y1 = map(int, re.findall(r"-?\d+", node.get("bounds") or "[0,0][0,0]"))
                if label.strip():
                    found.append((label.strip(), ((x0 + x1) // 2, (y0 + y1) // 2)))
            if found:
                return found
        time.sleep(2)
    return []


def check() -> None:
    log = adb("logcat", "-d", "-b", "crash")
    if PACKAGE in log:
        sys.exit("The shrunk app crashed:\n" + log[-4000:])
    if not adb("shell", "pidof", PACKAGE).strip():
        sys.exit("The shrunk app is not running.")


def main() -> None:
    adb("logcat", "-b", "all", "-c")
    print(adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/com.abdullah.visionbridge.ui.MainActivity"))
    time.sleep(6)
    check()
    first = screen()
    print("main screen:", [label for label, _ in first])
    button = next((at for label, at in first if label.startswith("فتح الإعدادات") or label == "الإعدادات"), None)
    if button is None:
        sys.exit("No settings button on the main screen.")
    adb("shell", "input", "tap", str(button[0]), str(button[1]))
    time.sleep(3)
    seen: list[str] = []
    for _ in range(14):
        check()
        labels = [label for label, _ in screen()]
        new = [label for label in labels if label not in seen]
        seen += new
        if not new:
            break
        adb("shell", "input", "swipe", "540", "1700", "540", "500", "300")
        time.sleep(1)
    print("settings:", len(seen), "labels;", seen[:12])
    if len(seen) < 15:
        sys.exit("The settings did not open.")
    # The reader and the kept sentences are made ready in the background: no crash there either.
    time.sleep(20)
    check()
    print("The shrunk app opened and stayed up.")


if __name__ == "__main__":
    main()
