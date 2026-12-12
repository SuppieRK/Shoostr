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


HERE = Path(__file__).resolve().parent
LIB = HERE.parents[1] / "microbenchmarks/build/install/microbenchmarks/lib/*"
PACKAGE = "io.github.suppierk.shoostr."
HTTP = ("plain", "smallEcho", "largeEcho", "receipt", "smallFile", "largeFile")
SOCKETS = ("jetty", "native", "managed")


def java(cpus, main):
    return ["taskset", "-c", cpus, "java", "-Xms256m", "-Xmx256m",
            "-cp", str(LIB), PACKAGE + main]


@contextmanager
def serve(args, scenario):
    with tempfile.TemporaryDirectory() as corpus:
        command = java(args.server_cpus, "ReferenceServer") + [scenario, str(args.seed), corpus]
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
               f"-d{duration}s", *rate, "--script", str(HERE / "http.lua"), "--format", "json",
               f"http://127.0.0.1:{port}", "reference", corpus, phase, kind]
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
                        command = java(args.client_cpus, "SocketEcho")
                        command += [port, str(size), str(count), str(args.seed), str(args.seconds)]
                        run_client(command, args.output / f"{name}.json", args.seconds + 60)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--zrk", default="zrk")
    parser.add_argument("--server-cpus", required=True)
    parser.add_argument("--client-cpus", required=True)
    parser.add_argument("--seed", type=int, default=70625)
    parser.add_argument("--seconds", type=int, default=5)
    parser.add_argument("--warmup", type=int, default=2)
    campaign(parser.parse_args())
