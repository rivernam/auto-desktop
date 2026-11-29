"""Screen capture protocol smoke and live Windows measurements."""
import argparse
import base64
import ctypes as c
from ctypes import wintypes as w
import hashlib
import json
import math
import os
import struct
import subprocess
import time
import uuid
from pathlib import Path


class Client:
    def __init__(self, command, log):
        self.log = log.open("wb")
        self.proc = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=self.log, text=True, encoding="utf-8",
                                     creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        self.sequence = 0

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.proc.stdin.close()
        try:
            self.proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait()
        self.proc.stdout.close()
        self.log.close()

    def call(self, operation, error=None, **fields):
        self.sequence += 1
        request = dict(id=str(self.sequence), op=operation, **fields)
        self.proc.stdin.write(json.dumps(request) + "\n")
        self.proc.stdin.flush()
        line = self.proc.stdout.readline()
        if operation in ("captureScreen", "listCaptureMonitors", "readCapture", "releaseCapture"):
            assert len(line.encode("utf-8")) <= 65536, "Oversized capture response"
        reply = json.loads(line)
        assert reply["id"] == request["id"], reply
        if error:
            assert not reply["ok"] and reply["error"]["code"] == error, reply
            return reply["error"]
        assert reply["ok"], reply
        return reply["result"]

    def image(self, result):
        data = bytearray()
        while len(data) < result["bytes"]:
            chunk = self.call("readCapture", captureId=result["captureId"], offset=len(data))
            data.extend(base64.b64decode(chunk["data"], validate=True))
            assert chunk["nextOffset"] == len(data)
            assert chunk["eof"] == (len(data) == result["bytes"])
        return bytes(data)


def smoke(command, log):
    with Client(command, log) as client:
        caps = client.call("getCapabilities")
        assert caps["screenCapture"]["backend"] == "gdi", caps
        assert caps["screenCapture"]["allowedScopes"] == [], caps
        assert not caps["screenshot"], caps
        denied = client.call("captureScreen", "PERMISSION_DENIED", scope="desktop")
        invalid_window = client.call("activateWindow", "INVALID_REQUEST", windowId="not-a-hwnd", processId=os.getpid())
    with Client(command + ["--allow-capture", "desktop"], log.with_suffix(".desktop.log")) as client:
        bad = client.call("captureScreen", "INVALID_REQUEST", scope="region",
                          x=0, y=0, width=-1, height=10)
        bad_timeout = client.call("captureScreen", "INVALID_REQUEST", scope="desktop", timeoutMs=10001)
        incompatible = client.call("captureScreen", "INVALID_REQUEST", scope="desktop", processId=os.getpid())
        stale = client.call("readCapture", "CAPTURE_NOT_FOUND", captureId="unknown", offset=0)
        client.call("readCapture", "INVALID_REQUEST", captureId="unknown", offset=-1)
        window_denied = client.call("captureScreen", "PERMISSION_DENIED", scope="window",
                                    processId=os.getpid(), windowId="1")
    with Client(command + ["--allow-capture", "window"], log.with_suffix(".window.log")) as client:
        window_only = client.call("captureScreen", "PERMISSION_DENIED", scope="window",
                                  processId=os.getpid(), windowId="1")
    return dict(denied=denied, invalidRegion=bad, invalidTimeout=bad_timeout, incompatibleFields=incompatible,
                missingCapture=stale, windowDenied=window_denied, windowOnly=window_only, invalidWindow=invalid_window)


def validate_image(client, result, directory=None):
    data = client.image(result)
    size = (result["width"], result["height"])
    if result["format"] == "bgrx":
        assert result["stride"] == size[0] * 4
        assert len(data) == size[0] * size[1] * 4
        assert not any(data[3::4])
    elif result["format"] == "png":
        assert data[:8] == b"\x89PNG\r\n\x1a\n"
        assert struct.unpack(">II", data[16:24]) == size
    else:
        assert data.startswith(b"\xff\xd8") and data.endswith(b"\xff\xd9")
        offset = 2
        while data[offset + 1] not in (0xC0, 0xC1, 0xC2):
            assert data[offset] == 0xFF and data[offset + 1] != 0xDA
            offset += 2 + struct.unpack_from(">H", data, offset + 2)[0]
        assert struct.unpack_from(">HH", data, offset + 5) == size[::-1]
    result["sha256"] = hashlib.sha256(data).hexdigest()
    if directory and result["format"] != "bgrx":
        directory.write_bytes(data)
    return data


def geometry(result):
    return {field: result[field] for field in ("x", "y", "width", "height")}


def desktop_checks(command, log):
    with Client(command + ["--allow-capture", "desktop"], log) as client:
        topology = client.call("listCaptureMonitors")
        monitor = next(item for item in topology["monitors"] if item["primary"])
        monitor_id = monitor["monitorId"]
        png = client.call("captureScreen", scope="desktop", format="png")
        assert geometry(png) == topology["virtualBounds"]
        validate_image(client, png)
        jpeg = client.call("captureScreen", scope="monitor", monitorId=monitor_id, format="jpeg", quality=85)
        assert geometry(jpeg) == geometry(monitor)
        validate_image(client, jpeg)
        raw = client.call("captureScreen", scope="region", format="bgrx",
                          x=monitor["x"], y=monitor["y"], width=400, height=300)
        validate_image(client, raw)
        assert raw["bytes"] > raw["chunkBytes"]
        client.call("readCapture", "INVALID_REQUEST", captureId=raw["captureId"], offset=raw["bytes"])
        client.call("readCapture", "CAPTURE_NOT_FOUND", captureId=png["captureId"], offset=0)
        client.call("captureScreen", "MONITOR_NOT_FOUND", scope="monitor", monitorId="unknown")
        client.call("captureScreen", "CAPTURE_TOO_LARGE", scope="region", x=0, y=0, width=99999, height=99999)
        client.call("captureScreen", "CAPTURE_UNAVAILABLE", scope="region", x=monitor["x"] - 50000,
                    y=monitor["y"], width=400, height=300)
        released = client.call("releaseCapture", captureId=raw["captureId"])
        assert released == {"captureId": raw["captureId"], "released": True}
        client.call("readCapture", "CAPTURE_NOT_FOUND", captureId=raw["captureId"], offset=0)
        client.call("releaseCapture", "CAPTURE_NOT_FOUND", captureId=raw["captureId"])
        timed_out = client.call("captureScreen", "TIMEOUT", scope="desktop", timeoutMs=1)
        time.sleep(.3)
        recovered = client.call("captureScreen", scope="desktop", format="bgrx")
        return dict(topology=topology, png=png, jpeg=jpeg, raw=raw, timeout=timed_out, recovered=recovered)


class Memory(c.Structure):
    _fields_ = [("cb", w.DWORD), ("faults", w.DWORD)] + [
        (field, c.c_size_t) for field in ("peakWorkingSet", "workingSet", "peakPaged", "paged",
                                         "peakNonpaged", "nonpaged", "pagefile", "peakPagefile", "private")]


def resources(process):
    handle = w.HANDLE(int(process._handle))
    count = w.DWORD()
    kernel = c.windll.kernel32
    user = c.windll.user32
    memory = Memory()
    memory.cb = c.sizeof(memory)
    assert c.windll.psapi.GetProcessMemoryInfo(handle, c.byref(memory), memory.cb)
    assert kernel.GetProcessHandleCount(handle, c.byref(count))
    creation, exit_time, system, screen_user = (c.c_uint64() for _ in range(4))
    assert kernel.GetProcessTimes(handle, *(c.byref(value) for value in (creation, exit_time, system, screen_user)))
    return dict(workingSetBytes=memory.workingSet, privateBytes=memory.private, handles=count.value,
                gdiObjects=user.GetGuiResources(handle, 0), userObjects=user.GetGuiResources(handle, 1),
                cpuSeconds=(system.value + screen_user.value) / 10_000_000)


def quantiles(values):
    ordered = sorted(values)
    return {f"p{q}": ordered[math.ceil(len(ordered) * q / 100) - 1] for q in (50, 95, 99)}


def benchmark(command, log, seconds):
    with Client(command + ["--allow-capture", "desktop"], log) as client:
        topology = client.call("listCaptureMonitors")
        monitor = next(item for item in topology["monitors"] if item["primary"])
        sizes = [(min(width, monitor["width"]), min(height, monitor["height"]))
                 for width, height in ((640, 360), (1280, 720), (monitor["width"], monitor["height"]))]
        combinations = [(size, fmt) for size in dict.fromkeys(sizes) for fmt in ("bgrx", "jpeg", "png")]
        rows = []
        for (width, height), fmt in combinations:
            fields = dict(scope="region", format=fmt, x=monitor["x"], y=monitor["y"], width=width, height=height)
            for _ in range(3):
                client.call("captureScreen", **fields)
            before = resources(client.proc)
            samples = []
            resource_samples = [before]
            start = time.perf_counter()
            interval = seconds / len(combinations)
            while time.perf_counter() - start < interval or not samples:
                stamp = time.perf_counter()
                result = client.call("captureScreen", **fields)
                samples.append(dict(latencyMicros=round((time.perf_counter() - stamp) * 1e6),
                                    captureMicros=result["captureMicros"], encodeMicros=result["encodeMicros"],
                                    bytes=result["bytes"]))
                if len(samples) % 20 == 0:
                    resource_samples.append(resources(client.proc))
                    client.call("captureScreen", "MONITOR_NOT_FOUND", scope="monitor", monitorId="missing")
            duration = time.perf_counter() - start
            after = resources(client.proc)
            resource_samples.append(after)
            rows.append(dict(width=width, height=height, format=fmt, durationSeconds=duration,
                             fps=len(samples) / duration,
                             cpuOneCorePercent=(after["cpuSeconds"] - before["cpuSeconds"]) / duration * 100,
                             percentilesMicros={metric: quantiles([sample[metric] for sample in samples])
                                                for metric in ("latencyMicros", "captureMicros", "encodeMicros")},
                             resources=resource_samples, samples=samples))
        return dict(topology=topology, rows=rows)


def end_to_end(command, log, frames):
    with Client(command + ["--allow-capture", "desktop"], log) as client:
        topology = client.call("listCaptureMonitors")
        monitor = next(item for item in topology["monitors"] if item["primary"])
        sizes = dict.fromkeys(((min(640, monitor["width"]), min(360, monitor["height"])),
                               (monitor["width"], monitor["height"])))
        rows = []
        for width, height in sizes:
            for fmt in ("bgrx", "png", "jpeg"):
                fields = dict(scope="region", format=fmt, x=monitor["x"], y=monitor["y"], width=width, height=height)
                client.image(client.call("captureScreen", **fields))
                samples = []
                before = resources(client.proc)
                for _ in range(frames):
                    start = time.perf_counter_ns()
                    result = client.call("captureScreen", **fields)
                    metadata = time.perf_counter_ns()
                    data = client.image(result)
                    end = time.perf_counter_ns()
                    assert len(data) == result["bytes"]
                    samples.append(dict(captureMicros=result["captureMicros"], encodeMicros=result["encodeMicros"],
                                        metadataMicros=(metadata - start) // 1000, transferMicros=(end - metadata) // 1000,
                                        totalMicros=(end - start) // 1000, bytes=len(data)))
                after = resources(client.proc)
                rows.append(dict(width=width, height=height, format=fmt, samples=samples, before=before, after=after,
                                 percentilesMicros={key: quantiles([sample[key] for sample in samples])
                                                    for key in samples[0] if key.endswith("Micros")}))
        return dict(topology=topology, rows=rows)


class DisplayMode(c.Structure):
    _fields_ = [("device", w.WCHAR * 32), ("spec", w.WORD), ("driver", w.WORD),
                ("size", w.WORD), ("extra", w.WORD), ("fields", w.DWORD), ("position", w.POINT),
                ("orientation", w.DWORD), ("fixedOutput", w.DWORD)] + [
        (field, c.c_short) for field in ("color", "duplex", "yResolution", "ttOption", "collate")
    ] + [("form", w.WCHAR * 32), ("logPixels", w.WORD)] + [
        (field, w.DWORD) for field in ("bits", "width", "height", "flags", "frequency", "icmMethod",
                                      "icmIntent", "media", "dither", "reserved1", "reserved2", "panX", "panY")
    ]


def display_change(command, log):
    user = c.windll.user32
    assert c.sizeof(DisplayMode) == 220

    def mode(device, index):
        value = DisplayMode()
        value.size = c.sizeof(value)
        return value if user.EnumDisplaySettingsW(device, index, c.byref(value)) else None

    with Client(command + ["--allow-capture", "desktop"], log) as client:
        topology = client.call("listCaptureMonitors")
        if len(topology["monitors"]) != 1:
            return dict(status="NOT_RUN", reason="The display-mode test requires one monitor.")
        monitor = topology["monitors"][0]
        device = monitor["monitorId"]
        original = mode(device, -1)
        assert original
        candidate = None
        for index in range(500):
            item = mode(device, index)
            if item is None:
                break
            if (item.width, item.height) not in ((1280, 720), (1600, 900)):
                continue
            if (item.width, item.height) == (original.width, original.height):
                continue
            if item.bits == original.bits and item.orientation == original.orientation:
                if user.ChangeDisplaySettingsExW(device, c.byref(item), None, 2, None) == 0:  # CDS_TEST
                    candidate = item
                    break
        if candidate is None:
            return dict(status="NOT_RUN", reason="The driver has no suitable temporary mode.")
        applied = user.ChangeDisplaySettingsExW(device, c.byref(candidate), None, 4, None)  # CDS_FULLSCREEN
        if applied != 0:
            return dict(status="NOT_RUN", reason="The driver refused the temporary mode.", nativeStatus=applied)
        try:
            wait_for(lambda: (mode(device, -1).width, mode(device, -1).height)
                     == (candidate.width, candidate.height))
            time.sleep(.8)
            changed = client.call("captureScreen", scope="desktop", format="bgrx")
            assert (changed["width"], changed["height"]) == (candidate.width, candidate.height)
        finally:
            assert user.ChangeDisplaySettingsExW(device, c.byref(original), None, 0, None) == 0, "Restoration failed"
            wait_for(lambda: (mode(device, -1).width, mode(device, -1).height) == (original.width, original.height))
        time.sleep(.8)
        restored = client.call("captureScreen", scope="desktop", format="bgrx")
        assert geometry(restored) == topology["virtualBounds"]
        return dict(status="PASS", before=topology, changed=changed, restored=restored)


def wait_for(predicate, seconds=8):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(.05)
    raise AssertionError("Fixture state did not become ready")


def raw_pixel(data, image, x, y):
    dx, dy = x - image["x"], y - image["y"]
    assert 0 <= dx < image["width"] and 0 <= dy < image["height"]
    start = (dy * image["width"] + dx) * 4
    return tuple(data[start:start + 3])


def foreground_fixture(handle):
    user = c.windll.user32
    current = c.windll.kernel32.GetCurrentThreadId()
    foreground = user.GetForegroundWindow()
    if foreground == handle.value:
        return
    previous = user.GetWindowThreadProcessId(w.HWND(foreground), None) if foreground else 0
    if user.SetForegroundWindow(handle):
        return
    if previous and previous != current and user.AttachThreadInput(current, previous, True):
        try:
            user.SetForegroundWindow(handle)
        finally:
            user.AttachThreadInput(current, previous, False)


def display_pixels(window, image, data):
    user, gdi = c.windll.user32, c.windll.gdi32
    assert user.IsWindow(window)
    user.GetDC.restype = w.HDC
    gdi.GetPixel.restype = w.DWORD
    dc = user.GetDC(None)
    assert dc
    samples = []
    try:
        for fx, fy in ((.2, .2), (.45, .35), (.65, .5), (.35, .7), (.75, .8)):
            x = image["x"] + int(image["width"] * fx)
            y = image["y"] + int(image["height"] * fy)
            color = gdi.GetPixel(w.HDC(dc), x, y)
            assert color != 0xFFFFFFFF
            expected = (color >> 16 & 255, color >> 8 & 255, color & 255)
            actual = raw_pixel(data, image, x, y)
            assert actual == expected, (x, y, expected, actual)
            samples.append(dict(x=x, y=y, bgr=actual))
    finally:
        user.ReleaseDC(None, w.HDC(dc))
    assert any(any(item["bgr"]) for item in samples)
    return samples


def paint_black(window):
    user, gdi = c.windll.user32, c.windll.gdi32
    user.GetDC.restype = w.HDC
    dc = user.GetDC(window)
    assert dc
    try:
        assert gdi.PatBlt(w.HDC(dc), 0, 0, 90, 90, 0x00000042)  # BLACKNESS
        assert gdi.GdiFlush()
    finally:
        user.ReleaseDC(window, w.HDC(dc))
    assert c.windll.dwmapi.DwmFlush() == 0


def coordinate_clicks(client, fields, image, data, state):
    user = c.windll.user32
    snapshot = client.call("snapshot", windowId=fields["windowId"], maxDepth=32, maxElements=2000)
    canvas = next(el for el in snapshot["elements"] if el.get("automationId") == "fixtureCanvas")
    bounds = canvas["bounds"]
    evidence = []
    path = state / "canvas-clicks.txt"
    for index, (operation, fx) in enumerate((("pointerClick", .25), ("clickElement", .75)), 1):
        def pixel(axis, size, fraction):
            return math.floor(bounds[axis] + .5) + math.floor((math.floor(bounds[size] + .5) - 1) * fraction + .5)

        expected = dict(x=pixel("x", "width", fx), y=pixel("y", "height", .5))
        if operation == "pointerClick":
            result = client.call(operation, **fields, point=dict(expected, space="screen"))
        else:
            result = client.call(operation, ref=canvas["ref"], position=dict(x=fx, y=.5))
        observed = w.POINT()
        assert user.GetCursorPos(c.byref(observed))
        assert (observed.x, observed.y) == (expected["x"], expected["y"]), result
        wait_for(lambda: path.exists() and len(path.read_text().splitlines()) >= index)
        recorded = path.read_text().splitlines()[-1].split()
        assert recorded[:2] == ["left", "single"], recorded
        assert abs(float(recorded[2]) - fx) <= .02 and abs(float(recorded[3]) - .5) <= .02, recorded
        evidence.append(dict(operation=operation, result=result, imageX=observed.x - image["x"],
                             imageY=observed.y - image["y"], fixtureClick=recorded,
                             bgr=raw_pixel(data, image, observed.x, observed.y)))
        time.sleep(.65)
    return evidence


def fixture_checks(command, output, fixture_root, clicks):
    user = c.windll.user32
    set_dpi = getattr(user, "SetThreadDpiAwarenessContext", None)
    if set_dpi:
        set_dpi(c.c_void_p(-4))
    user.FindWindowW.restype = w.HWND
    user.CreateWindowExW.restype = w.HWND
    user.GetForegroundWindow.restype = w.HWND
    root = Path(__file__).resolve().parents[2]
    ps = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    launches = {
        "Win32": [fixture_root / "win32.exe"],
        "WinForms": [fixture_root / "winforms-framework.exe"],
        "WPF": [ps, "-NoProfile", "-NonInteractive", "-STA", "-ExecutionPolicy", "RemoteSigned", "-File",
                root / "src/test/resources/windows-gui-fixture.ps1"],
        "Swing": ["java", "-cp", fixture_root / "swing-awt", "FrameworkFixture", "swing"],
        "AWT": ["java", "-cp", fixture_root / "swing-awt", "FrameworkFixture", "awt"],
    }
    rows = {}
    for name, launch in launches.items():
        row = rows[name] = {}
        title = f"Capture {name} {uuid.uuid4().hex[:8]}"
        state = output.parent / (output.stem + "-" + title.replace(" ", "-"))
        state.mkdir()
        with (state / "fixture.log").open("wb") as fixture_log:
            fixture = subprocess.Popen([str(part) for part in launch] + [str(state.resolve()), title]
                                       + (["-Extended"] if name == "WPF" else []),
                                       stdout=fixture_log, stderr=fixture_log, creationflags=subprocess.CREATE_NO_WINDOW,
                                       env=dict(os.environ, DESKTOP_FIXTURE_MODE="interactive"))
            try:
                wait_for(lambda: (state / "ready").exists() and user.FindWindowW(None, title))
                handle = w.HWND(user.FindWindowW(None, title))
                foreground_fixture(handle)
                assert user.SetWindowPos(handle, w.HWND(-1), 0, 0, 0, 0, 0x0013)
                opts = ["--allow-capture", "desktop", "--allow-capture", "window", "--allow-pid", str(fixture.pid)]
                if clicks and name == "WinForms":
                    opts += ["--allow-action", "pointer", "--allow-action", "keyboard"]
                fields = dict(processId=fixture.pid, windowId=str(handle.value & 0xFFFFFFFF))
                with Client(command + opts, state / "agent.log") as client:
                    client.call("captureScreen", "PERMISSION_DENIED", scope="window", processId=os.getpid(),
                                windowId=fields["windowId"])
                    time.sleep(.2)
                    image = client.call("captureScreen", scope="window", format="bgrx", **fields)
                    raw = validate_image(client, image)
                    samples = display_pixels(handle, image, raw)
                    png = client.call("captureScreen", scope="window", format="png", **fields)
                    assert geometry(image) == geometry(png)
                    validate_image(client, png, state / "window.png")
                    row.update(window=image, png=png, pixelSamples=samples)
                    if clicks and name == "WinForms":
                        foreground_fixture(handle)
                        assert user.GetForegroundWindow() == handle.value, "The input fixture did not get focus"
                        row["clicks"] = coordinate_clicks(client, fields, image, raw, state)
                        row["keyPress"] = client.call("keyPress", **fields, keys="Shift+A")
                        key_events = state / "canvas-keys.txt"
                        wait_for(lambda: key_events.exists() and "up A" in key_events.read_text())
                        row["keyEvents"] = key_events.read_text().splitlines()
                        assert "down A" in row["keyEvents"] and any("Shift" in event for event in row["keyEvents"])
                    if name == "Win32":
                        popup = user.CreateWindowExW(0x08000008, "STATIC", "", 0x90000000,
                                                     image["x"] + 30, image["y"] + 30, 90, 90,
                                                     None, None, None, None)
                        assert popup
                        try:
                            assert user.SetWindowPos(w.HWND(popup), w.HWND(-1), 0, 0, 0, 0, 0x0013)
                            user.UpdateWindow(w.HWND(popup))
                            row["covered"] = client.call("captureScreen", "CAPTURE_UNAVAILABLE", scope="window", **fields)
                            paint_black(w.HWND(popup))
                            row["blackRegion"] = client.call("captureScreen", scope="region", format="bgrx",
                                                             x=image["x"] + 45, y=image["y"] + 45, width=15, height=15)
                            assert not any(validate_image(client, row["blackRegion"])), row["blackRegion"]
                        finally:
                            user.DestroyWindow(w.HWND(popup))
                        user.ShowWindow(handle, 6)
                        wait_for(lambda: user.IsIconic(handle))
                        row["minimized"] = client.call("captureScreen", "CAPTURE_UNAVAILABLE", scope="window", **fields)
                        user.ShowWindow(handle, 9)
                        user.MoveWindow(handle, image["x"] + 40, image["y"] + 30,
                                        image["width"] + 38, image["height"] + 32, True)
                        time.sleep(.3)
                        moved = client.call("captureScreen", scope="window", format="bgrx", **fields)
                        assert (moved["x"], moved["y"]) != (image["x"], image["y"])
                        assert (moved["width"], moved["height"]) != (image["width"], image["height"])
                        row["moved"] = moved
                        row["movedSamples"] = display_pixels(handle, moved, validate_image(client, moved))
            except Exception as failure:
                row.update(failure=repr(failure), fixtureState=state.name)
            finally:
                (state / "close-fixture").touch()
                try:
                    fixture.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    fixture.kill()
                    fixture.wait()
    return rows


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--seconds", type=int, default=0)
    parser.add_argument("--e2e-frames", type=int, default=0,
                        help="Measure capture and complete chunk transfer for each size and format")
    parser.add_argument("--desktop", action="store_true")
    parser.add_argument("--fixtures", type=Path)
    parser.add_argument("--clicks", action="store_true",
                        help="Send two clicks and Shift+A to the WinForms fixture")
    parser.add_argument("--display-change", action="store_true",
                        help="Temporarily change the resolution of a single display and restore it")
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if not 0 <= args.e2e_frames <= 100:
        parser.error("--e2e-frames must be between 0 and 100")
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    result = {"command": command}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    try:
        result["smoke"] = smoke(command, args.output.with_suffix(".log"))
        if args.desktop:
            result["desktop"] = desktop_checks(command, args.output.with_suffix(".live.log"))
        if args.fixtures:
            result["fixtures"] = fixture_checks(command, args.output, args.fixtures, args.clicks)
            assert all("failure" not in row for row in result["fixtures"].values()), "Fixture checks failed"
        if args.display_change:
            result["displayChange"] = display_change(command, args.output.with_suffix(".display.log"))
        if args.seconds:
            result["benchmark"] = benchmark(command, args.output.with_suffix(".bench.log"), args.seconds)
        if args.e2e_frames:
            result["endToEnd"] = end_to_end(command, args.output.with_suffix(".e2e.log"), args.e2e_frames)
    except Exception as failure:
        result["failure"] = repr(failure)
        raise
    finally:
        args.output.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
