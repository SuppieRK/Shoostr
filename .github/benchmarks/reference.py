"""Run the paired local socket fixtures with zrk and the JDK WebSocket client."""

import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import selectors
import signal
import subprocess
import tempfile
import time


HERE = Path(__file__).resolve().parent
LIB = HERE.parents[1] / "microbenchmarks/build/install/microbenchmarks/lib/*"
PACKAGE = "io.github.suppierk.shoostr."
HTTP = ("plain", "smallEcho", "largeEcho", "receipt", "smallFile", "largeFile")
SOCKETS = ("jetty", "native", "managed")


def java(cpus, main, *, log=None, lib=None):
    command = ["taskset", "-c", cpus, "java", "-Xms256m", "-Xmx256m"]
    if log:
        command.append(f"-Xlog:gc,safepoint:file={log}:utctime,uptimemillis")
    return command + ["-cp", str(lib or LIB), PACKAGE + main]


@contextmanager
def serve(args, scenario):
    with tempfile.TemporaryDirectory() as corpus:
        options = {"log": args.log, "lib": args.lib} if getattr(args, "accept", None) else {}
        command = java(args.server_cpus, "ReferenceServer", **options) + [scenario, str(args.seed), corpus]
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              text=True) as server:
            try:
                with selectors.DefaultSelector() as selector:
                    selector.register(server.stdout, selectors.EVENT_READ)
                    if not selector.select(20):
                        raise TimeoutError("Server startup timed out")
                line = server.stdout.readline()
                if not line.startswith("PORT "):
                    raise RuntimeError(f"Failed to start {scenario}: {line}")
                yield line.split()[1], corpus
            finally:
                server.stdin.close()
                try:
                    server.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    server.kill()
                    raise
            if server.returncode:
                raise RuntimeError(f"{scenario} exited with {server.returncode}")


def run_client(command, output, timeout):
    # Keep CPU consumption separate from the driver's own measurement window.
    timing = ["/usr/bin/time", "-f", "%e %U %S", "-o", str(output.with_suffix(".cpu"))]
    with output.open("x") as result:
        with subprocess.Popen(timing + command, stdout=result, start_new_session=True) as client:
            try:
                status = client.wait(timeout=timeout)
            except BaseException:
                # GNU time owns the driver. Terminate both before releasing the server.
                try:
                    os.killpg(client.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                client.wait()
                raise
            if status:
                raise subprocess.CalledProcessError(status, client.args)
    return json.loads(output.read_text())


def http(args, port, corpus, case, mode, count, phase, output):
    duration = args.seconds if phase == "measure" else args.warmup
    rate = ["--closed"] if mode == "closed" else ["-R1000"]
    kind = "dynamic" if case in ("smallEcho", "largeEcho", "receipt") else "fixed"
    command = ["taskset", "-c", args.client_cpus, args.zrk, f"-t{count}", f"-c{count}",
               f"-d{duration}s", *rate, "--script", str(HERE / "http.lua")]
    if getattr(args, "accept", None):
        command += ["--timeseries", str(output.with_suffix(".ndjson")), "--interval", "1s"]
    command += ["--format", "json", f"http://127.0.0.1:{port}", "reference", corpus, phase, kind]
    data = run_client(command, output, duration + 15)
    subprocess.run(["jq", "-e", "--argjson", "seconds", str(duration), "--argjson",
                    "connections", str(count), "--argjson", "closed", json.dumps(mode == "closed"),
                    "--argjson", "rate", "1000", "--argjson", "end_rate", "1000",
                    "--arg", "status_class", "2xx", "-f", str(HERE / "check-zrk.jq"), str(output)],
                   stdout=subprocess.DEVNULL, check=True)
    # A worker has at most one prepared request without a response at cutoff.
    outstanding = data["workload"]["next"]["calls"] - data["requests"]
    if not 0 <= outstanding <= count:
        raise ValueError(f"Unexpected outstanding requests in {output}")


def echo(args, port, size, count, seconds, output):
    command = java(args.client_cpus, "SocketEcho")
    command += [port, str(size), str(count), str(args.seed), str(seconds)]
    run_client(command, output, seconds + 60)


def campaign(args):
    args.output.mkdir(parents=True, exist_ok=False)
    for order in ("forward", "reverse"):
        reverse = order == "reverse"
        for case in HTTP:
            for arm in sorted(("jetty", "shoostr"), reverse=reverse):
                scenario = f"{case}-{arm}"
                with serve(args, scenario) as (port, corpus):
                    for mode, count in (("fixed", 4), ("closed", 1), ("closed", 4)):
                        name = f"{order}-{scenario}-{mode}-{count}"
                        print(name, flush=True)
                        for phase in ("warm", "measure"):
                            output = args.output / f"{name}-{phase}.json"
                            http(args, port, corpus, case, mode, count, phase, output)
        for arm in SOCKETS[::-1] if reverse else SOCKETS:
            with serve(args, f"ws-{arm}") as (port, _):
                for size in (64, 16384):
                    for count in (1, 4):
                        name = f"{order}-ws-{arm}-{size}-{count}"
                        print(name, flush=True)
                        echo(args, port, size, count, args.seconds, args.output / f"{name}.json")


# Keep each seed together and vary which JVM gets the first and last slot.
ORDERS = ("ABC", "CBA", "BCA", "ACB", "CAB")
ARMS = {"A": "jetty", "B": "before", "C": "candidate"}


def acceptance(args):
    args.output.mkdir(parents=True, exist_ok=False)
    for block, order in enumerate(ORDERS, 1):
        inputs = None
        for position, letter in enumerate(order, 1):
            arm = ARMS[letter]
            trial = argparse.Namespace(**vars(args))
            trial.seed += block - 1
            trial.lib = args.baseline_lib / "*" if arm == "before" else LIB
            name = f"{block}-{position}-{arm}-{args.accept}-{args.load}"
            if args.size:
                name += f"-{args.size}"
            trial.log = args.output / f"{name}.gc"
            print(name, trial.seed, flush=True)
            inputs = compare(trial, name, arm, inputs)


def compare(args, name, arm, inputs):
    case = args.accept
    if args.size:
        scenario = "ws-jetty" if arm == "jetty" else case
    else:
        scenario = case + ("-jetty" if arm == "jetty" else "-shoostr")
    count = 1 if args.load == "closed-1" else 4
    mode = "fixed" if args.load == "fixed" else "closed"
    start = time.monotonic_ns()
    with serve(args, scenario) as (port, corpus):
        if not args.size:
            files = {path.name: path.read_bytes() for path in Path(corpus).iterdir()}
            if inputs is not None and inputs != files:
                raise ValueError(f"Different HTTP inputs or expected responses for {name}")
            inputs = files

        with (args.output / f"{name}.timing").open("x") as timing:
            print("seed", args.seed, "server", args.lib, file=timing, flush=True)
            for phase, duration in (("warm", args.warmup), ("measure", args.seconds)):
                output = args.output / f"{name}-{phase}.json"
                print(phase, "start_ns", time.monotonic_ns() - start, file=timing, flush=True)
                if args.size:
                    echo(args, port, args.size, count, duration, output)
                else:
                    http(args, port, corpus, case, mode, count, phase, output)
                print(phase, "end_ns", time.monotonic_ns() - start, file=timing, flush=True)
    return inputs


def arguments(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--zrk", default="zrk")
    parser.add_argument("--server-cpus", required=True)
    parser.add_argument("--client-cpus", required=True)
    parser.add_argument("--seed", type=int, default=70625)
    parser.add_argument("--seconds", type=int)
    parser.add_argument("--warmup", type=int)
    parser.add_argument("--accept", choices=(*HTTP, "ws-native", "ws-managed"),
                        help="run five matched blocks instead of the short smoke matrix")
    parser.add_argument("--baseline-lib", type=Path, help="unchanged installDist lib directory")
    parser.add_argument("--load", choices=("fixed", "closed-1", "closed-4"))
    parser.add_argument("--size", type=int, choices=(64, 16384), help="WebSocket message bytes")
    args = parser.parse_args(argv)
    if args.accept:
        if ":" in str(args.output) or "%" in str(args.output):
            parser.error("avoid : and % in the JVM log directory")
        if not args.baseline_lib:
            parser.error("--accept requires --baseline-lib")
        for lib in (LIB.parent, args.baseline_lib):
            for pattern in ("microbenchmarks-*.jar", "shoostr-core-*.jar", "jetty-server-*.jar"):
                if len(list(lib.glob(pattern))) != 1:
                    parser.error(f"expected exactly one {pattern} in {lib}")
        if {p.name for p in LIB.parent.glob("jetty-*.jar")} != {
                p.name for p in args.baseline_lib.glob("jetty-*.jar")}:
            parser.error("use matching Jetty versions for both distributions")
        if args.baseline_lib.samefile(LIB.parent):
            parser.error("keep the unchanged distribution separate from the candidate")
        if args.accept.startswith("ws-"):
            if not args.size or args.load == "fixed":
                parser.error("WebSocket requires --size and a closed load")
            args.load = args.load or "closed-4"
        else:
            if args.size:
                parser.error("--size applies only to WebSocket")
            args.load = args.load or "fixed"
    elif args.baseline_lib or args.load or args.size:
        parser.error("--baseline-lib, --load and --size require --accept")

    for key, acceptance_default, smoke_default in (("warmup", 40, 2), ("seconds", 60, 5)):
        minimum = acceptance_default if args.accept else 1
        value = getattr(args, key)
        if value is None:
            setattr(args, key, acceptance_default if args.accept else smoke_default)
        elif value < minimum:
            parser.error(f"--{key} must be at least {minimum}")
    return args


if __name__ == "__main__":
    options = arguments()
    if options.accept:
        acceptance(options)
    else:
        campaign(options)
