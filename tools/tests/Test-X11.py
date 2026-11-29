"""Run the same local NDJSON checks against Java and C++ in an isolated Xvfb session."""
import argparse
import base64
from contextlib import contextmanager
import hashlib
import json
import math
import os
from pathlib import Path
import selectors
import shlex
import struct
import subprocess
import tempfile
import time


TITLE = "Desktop X11 fixture"
FRAME_LIMIT = 65536


def eventually(observe, predicate, seconds=8):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = observe()
        if predicate(value):
            return value
        time.sleep(.05)
    raise AssertionError(f"No expected state within {seconds}s. Last value: {value!r}")


@contextmanager
def process(command, log):
    with log.open("wb") as stream:
        proc = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=stream, stderr=stream)
        try:
            yield proc
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()


class Client:
    def __init__(self, command, log, trace, env=None):
        self.command = command
        self.log = log
        self.trace = trace
        self.env = env
        self.serial = 0

    def __enter__(self):
        self.stderr = self.log.open("wb")
        self.proc = subprocess.Popen(self.command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=self.stderr, env=self.env)
        self.selector = selectors.DefaultSelector()
        self.selector.register(self.proc.stdout, selectors.EVENT_READ)
        return self

    def __exit__(self, error_type, *_):
        try:
            self.proc.stdin.close()
            self.proc.wait(timeout=12)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait()
        finally:
            self.selector.close()
            self.proc.stdout.close()
            self.stderr.close()
        if error_type is None:
            assert self.proc.returncode == 0, ("Agent did not close cleanly", self.proc.returncode, self.log)

    def call(self, op, error=None, traced=True, **fields):
        self.serial += 1
        request = dict(op=op, id=str(self.serial), **fields)
        start = time.perf_counter_ns()
        self.proc.stdin.write(json.dumps(request).encode() + b"\n")
        self.proc.stdin.flush()
        assert self.selector.select(12), f"No response: {op}"
        line = self.proc.stdout.readline(FRAME_LIMIT + 1)
        assert line.endswith(b"\n") and len(line) <= FRAME_LIMIT, (op, len(line), self.log)
        elapsed = (time.perf_counter_ns() - start) // 1000
        reply = json.loads(line)
        assert reply["id"] == request["id"], reply
        if traced:
            self.trace.append(dict(request=request, response=reply, roundTripMicros=elapsed))
        if error:
            assert not reply["ok"] and reply["error"]["code"] == error, reply
            return reply["error"]
        assert reply["ok"], reply
        return reply["result"]

    def image(self, image):
        payload = bytearray()
        chunks = 0
        started = time.perf_counter_ns()
        while len(payload) < image["bytes"]:
            offset = len(payload)
            result = self.call("readCapture", captureId=image["captureId"], offset=offset, traced=False)
            assert result["captureId"] == image["captureId"] and result["offset"] == offset, result
            data = base64.b64decode(result["data"], validate=True)
            assert 0 < len(data) <= image["chunkBytes"], result
            payload.extend(data)
            assert len(payload) == result["nextOffset"] <= image["bytes"], result
            assert result["eof"] == (len(payload) == image["bytes"]), result
            chunks += 1
        transfer = (time.perf_counter_ns() - started) // 1000
        return bytes(payload), chunks, transfer


def geometry(result):
    return {key: result[key] for key in ("x", "y", "width", "height")}


def center(bounds):
    return {axis: bounds[axis] + (bounds[size] - 1) // 2
            for axis, size in (("x", "width"), ("y", "height"))}


def pixel(data, image, point):
    x, y = point["x"] - image["x"], point["y"] - image["y"]
    assert 0 <= x < image["width"] and 0 <= y < image["height"], (image, point)
    offset = y * image["stride"] + x * 4
    return data[offset:offset + 4]


def verify_image(image, data):
    width, height = image["width"], image["height"]
    assert width > 0 and height > 0 and len(data) == image["bytes"], image
    if image["format"] == "bgrx":
        assert image["stride"] == width * 4 and len(data) == image["stride"] * height, image
        assert not any(data[3::4]), image
    elif image["format"] == "png":
        assert data[:8] == b"\x89PNG\r\n\x1a\n" and struct.unpack(">II", data[16:24]) == (width, height)
    else:
        assert image["format"] == "jpeg" and data.startswith(b"\xff\xd8") and data.endswith(b"\xff\xd9")
        offset = 2
        while data[offset + 1] not in (0xC0, 0xC1, 0xC2):
            assert data[offset] == 0xFF and data[offset + 1] != 0xDA
            offset += 2 + struct.unpack_from(">H", data, offset + 2)[0]
        assert struct.unpack_from(">HH", data, offset + 5) == (height, width)


def resources(pid):
    proc = Path("/proc") / str(pid)
    stat = (proc / "stat").read_text().rsplit(")", 1)[1].split()
    status = dict(line.split(":", 1) for line in (proc / "status").read_text().splitlines() if ":" in line)
    return dict(cpuSeconds=(int(stat[11]) + int(stat[12])) / os.sysconf("SC_CLK_TCK"),
                rssKiB=int(status["VmRSS"].split()[0]), hwmKiB=int(status["VmHWM"].split()[0]),
                threads=int(status["Threads"]), descriptors=len(list((proc / "fd").iterdir())))


def percentiles(values):
    ordered = sorted(values)
    return {f"p{q}": ordered[math.ceil(len(ordered) * q / 100) - 1] for q in (50, 95, 99)}


def measure(client, iterations):
    rows = []
    for width, height in ((320, 240), (640, 480)):
        for fmt in ("bgrx", "png", "jpeg"):
            args = dict(scope="region", x=0, y=0, width=width, height=height, format=fmt)
            warmup = client.call("captureScreen", traced=False, **args)
            client.image(warmup)
            client.call("releaseCapture", captureId=warmup["captureId"], traced=False)
            before = resources(client.proc.pid)
            start = time.perf_counter()
            samples = []
            for _ in range(iterations):
                begun = time.perf_counter_ns()
                image = client.call("captureScreen", traced=False, **args)
                metadata = (time.perf_counter_ns() - begun) // 1000
                data, chunks, transfer = client.image(image)
                elapsed = (time.perf_counter_ns() - begun) // 1000
                assert len(data) == image["bytes"]
                client.call("releaseCapture", captureId=image["captureId"], traced=False)
                samples.append(dict(bytes=len(data), chunks=chunks, captureMicros=image["captureMicros"],
                                    encodeMicros=image["encodeMicros"], metadataMicros=metadata,
                                    transferMicros=transfer, endToEndMicros=elapsed))
            duration = time.perf_counter() - start
            after = resources(client.proc.pid)
            metrics = ("captureMicros", "encodeMicros", "metadataMicros", "transferMicros", "endToEndMicros")
            rows.append(dict(width=width, height=height, format=fmt, durationSeconds=duration,
                             fps=iterations / duration, cpuOneCorePercent=(after["cpuSeconds"] -
                                                                          before["cpuSeconds"]) / duration * 100,
                             before=before, after=after, samples=samples,
                             quantilesMicros={metric: percentiles([s[metric] for s in samples]) for metric in metrics}))
    return rows


def run_checks(command, logs, state, fixture_pid, report, iterations):
    trace = report["trace"]
    base = command + ["--backend", "x11"]
    with Client(base, logs.with_suffix(".denied.log"), trace) as client:
        caps = client.call("getCapabilities")
        assert not caps["screenshot"], caps
        client.call("captureScreen", error="PERMISSION_DENIED", scope="desktop")
        baseline = state()
        denied_snapshot = client.call("snapshot", windowId=baseline["windowId"])
        denied_button = client.call("findElement", snapshotId=denied_snapshot["snapshotId"],
                                    locator=dict(name="Fixture action"))
        client.call("defaultAction", error="PERMISSION_DENIED", ref=denied_button["ref"])
        assert state()["clicks"] == baseline["clicks"], "The denied action changed fixture state"

    env = os.environ.copy()
    env.pop("DISPLAY", None)
    with Client(base, logs.with_suffix(".unavailable.log"), trace, env) as client:
        caps = client.call("getCapabilities")
        assert caps["available"] is False, caps

    wayland = dict(os.environ, XDG_SESSION_TYPE="wayland")
    with Client(base + ["--allow-capture", "desktop"], logs.with_suffix(".wayland.log"), trace, wayland) as client:
        caps = client.call("getCapabilities")
        assert caps["available"] is False and caps["screenCapture"]["available"] is False, caps
        client.call("captureScreen", error="CAPTURE_UNAVAILABLE", scope="desktop")

    unknown_session = dict(os.environ, WAYLAND_DISPLAY="wayland-0")
    unknown_session.pop("XDG_SESSION_TYPE", None)
    with Client(base, logs.with_suffix(".ambiguous.log"), trace, unknown_session) as client:
        caps = client.call("getCapabilities")
        assert caps["available"] is False and caps["screenCapture"]["available"] is False, caps

    remote_bus = dict(os.environ, AT_SPI_BUS_ADDRESS="tcp:host=127.0.0.1,port=1")
    with Client(base, logs.with_suffix(".remote-bus.log"), trace, remote_bus) as client:
        caps = client.call("getCapabilities")
        assert caps["available"] is False and caps["screenCapture"]["available"], caps

    grants = ["--allow-pid", str(fixture_pid), "--allow-action", "defaultAction", "--allow-action",
              "pointer", "--allow-action", "keyboard", "--allow-capture", "desktop", "--allow-capture", "window"]
    with Client(base + grants, logs.with_suffix(".live.log"), trace) as client:
        caps = client.call("getCapabilities")
        assert caps["backend"].upper() == "ATSPI" and caps["available"] and caps["input"]["available"], caps
        names = {"desktop", "monitor", "window", "region"}
        assert caps["screenshot"] and set(caps["screenCapture"]["allowedScopes"]) == names, caps

        windows = eventually(lambda: client.call("listWindows"),
                             lambda items: any(item["processId"] == fixture_pid and item["name"] == TITLE for item in items))
        window, = [item for item in windows if item["name"] == TITLE and item["processId"] == fixture_pid]
        window_id = window["windowId"]
        assert window_id == state()["windowId"], window
        target = dict(windowId=window_id, processId=fixture_pid)
        client.call("captureScreen", error="PERMISSION_DENIED", scope="window",
                    windowId=window_id, processId=os.getpid())
        client.call("captureScreen", error="CAPTURE_UNAVAILABLE", scope="region",
                    x=-50000, y=0, width=20, height=20)
        snapshot = client.call("snapshot", windowId=window_id)
        button = client.call("findElement", snapshotId=snapshot["snapshotId"], locator=dict(name="Fixture action"))
        info = client.call("getElementInfo", ref=button["ref"])
        assert info["name"] == "Fixture action", info
        baseline = state()
        client.call("defaultAction", ref=button["ref"])
        eventually(state, lambda current: current["clicks"] == baseline["clicks"] + 1)

        topology = client.call("listCaptureMonitors")
        monitor = next(item for item in topology["monitors"] if item["primary"])
        black_bounds = baseline["black"]
        black = client.call("captureScreen", scope="region", format="bgrx", **black_bounds)
        assert geometry(black) == black_bounds, black
        black_data, black_chunks, black_transfer = client.image(black)
        verify_image(black, black_data)
        assert not any(black_data), "Solid black drawing area did not capture as actual black pixels"
        report["solidBlack"] = dict(image=black, chunks=black_chunks, transferMicros=black_transfer,
                                    sha256=hashlib.sha256(black_data).hexdigest())
        release = client.call("releaseCapture", captureId=black["captureId"])
        assert release == dict(captureId=black["captureId"], released=True), release
        client.call("readCapture", error="CAPTURE_NOT_FOUND", captureId=black["captureId"], offset=0)
        client.call("releaseCapture", error="CAPTURE_NOT_FOUND", captureId=black["captureId"])

        images = report["images"]
        for fields in (dict(scope="desktop", format="bgrx"), dict(scope="monitor", monitorId=monitor["monitorId"],
                                                                  format="png"),
                       dict(scope="window", format="jpeg", **target), dict(scope="window", format="bgrx", **target)):
            image = client.call("captureScreen", **fields)
            data, count, transfer = client.image(image)
            verify_image(image, data)
            images.append(dict(scope=fields["scope"], image=image, chunks=count, transferMicros=transfer,
                               sha256=hashlib.sha256(data).hexdigest()))
            if fields["scope"] == "desktop":
                assert geometry(image) == topology["virtualBounds"], image
                assert pixel(data, image, center(black_bounds)) == b"\0" * 4
            elif fields["scope"] == "monitor":
                assert geometry(image) == geometry(monitor), image
            elif fields["format"] == "bgrx":
                assert pixel(data, image, center(black_bounds)) == b"\0" * 4
                button_center = center(baseline["button"])
                assert any(pixel(data, image, button_center)[:3])
                click = client.call("pointerClick", point=dict(button_center, space="screen"), quietMs=0, **target)
                assert click["point"] == button_center and click["inputSent"], click
                pointer_state = eventually(state, lambda current: current["clicks"] == baseline["clicks"] + 2)
                assert pointer_state["pointer"] == button_center, pointer_state
                click = client.call("clickElement", ref=button["ref"], quietMs=0)
                assert click["inputSent"], click
                assert abs(click["point"]["x"] - button_center["x"]) <= 2, click
                assert abs(click["point"]["y"] - button_center["y"]) <= 2, click
                element_state = eventually(state, lambda current: current["clicks"] == baseline["clicks"] + 3)
                assert element_state["pointer"] == click["point"], element_state
                report["pointerEvidence"] = dict(screenPoint=button_center,
                                                 firstClick=pointer_state["pointer"],
                                                 elementClick=element_state["pointer"])
            client.call("releaseCapture", captureId=image["captureId"])

        entry_center = center(baseline["entry"])
        client.call("pointerClick", point=dict(entry_center, space="screen"), quietMs=0, **target)
        before_text = bytes(baseline["textBytes"])
        client.call("keyPress", keys="End", quietMs=0, **target)
        client.call("keyPress", keys="A", quietMs=0, **target)
        key_state = eventually(state, lambda current: bytes(current["textBytes"]).lower() == before_text.lower() + b"a")
        text = client.call("typeText", text="X11!", method="virtualKey", quietMs=0, **target)
        assert text["inputSent"] and text["method"] == "virtualKey", text
        end_state = eventually(state, lambda current: current["textBytes"] == key_state["textBytes"] + list(b"X11!"))
        refused = client.call("typeText", error="PRECONDITION_FAILED", text="한글",
                              method="virtualKey", quietMs=0, **target)
        assert not refused["inputSent"] and state()["textBytes"] == end_state["textBytes"], refused
        blocked = client.call("keyPress", error="PRECONDITION_FAILED", keys="Ctrl+Alt+F1", quietMs=0, **target)
        assert not blocked["inputSent"], blocked
        client.call("keyDown", key="Alt", quietMs=0, **target)
        blocked_held = client.call("keyPress", error="PRECONDITION_FAILED", keys="F1", quietMs=0, **target)
        assert not blocked_held["inputSent"] and blocked_held["released"], blocked_held
        report["fixture"] = dict(baseline=baseline, after=end_state)
        client.call("keyPress", keys="Ctrl+A", quietMs=0, **target)
        client.call("keyPress", keys="Backspace", quietMs=0, **target)
        eventually(state, lambda current: current["textBytes"] == [])
        scoped = client.call("snapshot", windowId=window_id, scopeRef=button["ref"])
        assert scoped["elements"][0]["name"] == "Fixture action", scoped
        assert client.call("getElementInfo", ref=scoped["elements"][0]["ref"])["name"] == "Fixture action"
        report["performance"] = measure(client, iterations)


def compare_agents(java, cpp):
    def geometry_by_scope(report):
        return {f'{item["scope"]}:{item["image"]["format"]}': geometry(item["image"])
                for item in report["images"]}

    java_geometry = geometry_by_scope(java)
    assert java_geometry == geometry_by_scope(cpp), "Agents captured different physical bounds"
    assert java["pointerEvidence"] == cpp["pointerEvidence"], "Agents targeted different physical points"
    assert java["solidBlack"]["sha256"] == cpp["solidBlack"]["sha256"], "Agents captured different black pixels"
    return dict(geometry=java_geometry, pointerEvidence=java["pointerEvidence"],
                blackPixelsSha256=java["solidBlack"]["sha256"])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--java", help="Java command, e.g. 'java -jar /out/desktop-agent.jar'")
    parser.add_argument("--cpp", help="C++ command, e.g. '/out/cpp-agent'")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--iterations", type=int, default=8)
    args = parser.parse_args()
    if not (args.java or args.cpp) or not 1 <= args.iterations <= 50:
        parser.error("Pass at least one agent and set --iterations between 1 and 50.")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    data = dict(osRelease=Path("/etc/os-release").read_text(), kernel=os.uname().release,
                display=os.environ.get("DISPLAY"), sessionType=os.environ.get("XDG_SESSION_TYPE"),
                uid=os.getuid(), testDisplay="Xvfb", windowManager="Openbox", agents={})
    try:
        with tempfile.TemporaryDirectory(prefix="x11-fixture-") as temp:
            state_path = Path(temp) / "state.json"

            def state():
                return json.loads(state_path.read_text()) if state_path.exists() else {}

            with process(["openbox"], args.output.with_suffix(".openbox.log")):
                time.sleep(.5)
                with process([str(args.fixture.resolve()), str(state_path)], args.output.with_suffix(".gtk.log")) as gtk:
                    eventually(state, lambda result: result.get("pid") == gtk.pid and result.get("wmReady")
                               and "black" in result)
                    for variant in ("java", "cpp"):
                        command = getattr(args, variant)
                        if not command:
                            continue
                        report = data["agents"][variant] = dict(command=shlex.split(command), trace=[], images=[])
                        try:
                            prefix = args.output.with_name(f"{args.output.stem}-{variant}")
                            run_checks(report["command"], prefix, state, gtk.pid, report, args.iterations)
                        except (AssertionError, KeyError, OSError, ValueError) as failure:
                            report["failure"] = repr(failure)
                    if set(data["agents"]) == {"java", "cpp"} and all(
                            "failure" not in report for report in data["agents"].values()):
                        data["parity"] = compare_agents(**data["agents"])
    except (AssertionError, OSError, ValueError) as failure:
        data["failure"] = repr(failure)
    finally:
        args.output.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n")
    assert "failure" not in data and data["agents"] and all("failure" not in a for a in data["agents"].values()), (
        f"X11 checks failed. See {args.output}")


if __name__ == "__main__":
    main()
