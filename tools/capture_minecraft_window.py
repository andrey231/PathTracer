import argparse
import ctypes
import json
import sys
from ctypes import wintypes
from pathlib import Path
from threading import Event

from PIL import Image, ImageGrab


def capture_background(hwnd, bounds):
    try:
        from windows_capture import WindowsCapture
    except ImportError as error:
        raise RuntimeError("Install windows-capture to capture a Vulkan window in the background") from error

    frame_bounds = wintypes.RECT()
    dwm_get_bounds = ctypes.windll.dwmapi.DwmGetWindowAttribute
    dwm_get_bounds.argtypes = [wintypes.HWND, wintypes.DWORD, ctypes.c_void_p, wintypes.DWORD]
    if dwm_get_bounds(hwnd, 9, ctypes.byref(frame_bounds), ctypes.sizeof(frame_bounds)) != 0:
        raise RuntimeError("Could not read Minecraft's composed window bounds")

    capture = WindowsCapture(cursor_capture=False, window_hwnd=hwnd)
    finished = Event()
    images = []

    @capture.event
    def on_frame_arrived(frame, control):
        image = Image.fromarray(frame.frame_buffer[:, :, [2, 1, 0]])
        crop = (bounds[0] - frame_bounds.left, bounds[1] - frame_bounds.top,
                bounds[2] - frame_bounds.left, bounds[3] - frame_bounds.top)
        if 0 <= crop[0] < crop[2] <= image.width and 0 <= crop[1] < crop[3] <= image.height:
            images.append(image.crop(crop))
        control.stop()
        finished.set()

    @capture.event
    def on_closed():
        finished.set()

    control = capture.start_free_threaded()
    if not finished.wait(5):
        control.stop()
    control.wait()
    if not images or images[0].getbbox() is None:
        raise RuntimeError("Windows Graphics Capture did not return a visible Minecraft client frame")
    return images[0]


def capture_window(pid, output):
    if sys.platform != "win32":
        raise RuntimeError("Minecraft window capture requires Windows")

    user32 = ctypes.windll.user32
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
    window_callback = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    user32.EnumWindows.argtypes = [window_callback, wintypes.LPARAM]
    user32.IsWindowVisible.argtypes = [wintypes.HWND]
    user32.IsIconic.argtypes = [wintypes.HWND]
    user32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user32.GetClientRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
    user32.ClientToScreen.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.POINT)]
    user32.GetForegroundWindow.restype = wintypes.HWND
    windows = []

    @window_callback
    def collect(hwnd, _):
        owner = wintypes.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(owner))
        if owner.value == pid and user32.IsWindowVisible(hwnd) and not user32.IsIconic(hwnd):
            title = ctypes.create_unicode_buffer(256)
            user32.GetWindowTextW(hwnd, title, len(title))
            if title.value.startswith("Minecraft"):
                windows.append(hwnd)
        return True

    user32.EnumWindows(collect, 0)
    if len(windows) != 1:
        raise RuntimeError(f"Expected one visible Minecraft window for PID {pid}, found {len(windows)}")

    hwnd = windows[0]
    client = wintypes.RECT()
    origin = wintypes.POINT()
    if not user32.GetClientRect(hwnd, ctypes.byref(client)) or not user32.ClientToScreen(hwnd, ctypes.byref(origin)):
        raise ctypes.WinError()

    bounds = (origin.x, origin.y, origin.x + client.right, origin.y + client.bottom)
    image = ImageGrab.grab(window=hwnd, bbox=bounds)
    if image.getbbox() is None:
        if user32.GetForegroundWindow() == hwnd:
            image = ImageGrab.grab(bbox=bounds, include_layered_windows=True, all_screens=True)
            if user32.GetForegroundWindow() != hwnd:
                image = capture_background(hwnd, bounds)
        else:
            image = capture_background(hwnd, bounds)
        if image.getbbox() is None:
            raise RuntimeError("Minecraft was not visible during the compositor capture")
    output.parent.mkdir(parents=True, exist_ok=True)
    image.save(output)
    return output


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Capture the Windows-composited Minecraft client window for an Agent Bridge run.")
    parser.add_argument("endpoint", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    endpoint = json.loads(args.endpoint.read_text(encoding="utf-8"))
    print(capture_window(endpoint["pid"], args.output))
