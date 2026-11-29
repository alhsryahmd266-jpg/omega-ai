"""Closes the system's "isn't responding" message of the slow emulator WITHOUT uiautomator.

uiautomator registers a UiAutomation connection, and while it is connected Android switches every other accessibility service off,
Omega Sight's gesture service too (its hands-off test then stops for good). So this finds the message in the window list (dumpsys)
and taps its "Wait" button by position. Exit code 0 = the message is gone, 1 = it is still there (the caller may fall back).
"""
import re
import subprocess
import sys
import time


def adb(*args):
    return subprocess.run(["adb", *args], capture_output=True, text=True).stdout


def windows():
    return adb("shell", "dumpsys", "window", "windows")


def message_frame(text):
    """(left, top, right, bottom) of the 'Application Not Responding' window, or None."""
    lines = text.splitlines()
    for i, line in enumerate(lines):
        if "Application Not Responding" in line and "Window{" in line:
            block = "\n".join(lines[i : i + 45])
            m = re.search(r"\bframe=\[(\d+),(\d+)\]\[(\d+),(\d+)\]", block) or re.search(r"mFrame=\[(\d+),(\d+)\]\[(\d+),(\d+)\]", block)
            if m:
                return tuple(int(x) for x in m.groups())
            print("the message was found but its frame was not; its lines:")
            print("\n".join(lines[i : i + 14]))
            return None
    return None


def main():
    for attempt in range(2):
        text = windows()
        if "Application Not Responding" not in text:
            return 0
        fr = message_frame(text)
        if fr is None:
            return 1
        left, top, right, bottom = fr
        # "Wait" is the lower of the two buttons, in the middle of the message: three quarters of the way down
        x = (left + right) // 2
        y = top + int(0.755 * (bottom - top))
        print(f"tap Wait by position {x},{y} (message frame {fr})")
        adb("shell", "input", "tap", str(x), str(y))
        time.sleep(1.2)
    return 0 if "Application Not Responding" not in windows() else 1


if __name__ == "__main__":
    sys.exit(main())
