"""Self-contained live-write, failover, pinned ranking and recovery experiment."""

import argparse
import json
import math
import os
from pathlib import Path
import subprocess
import tempfile
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "target/searchforge-x-0.1.0-SNAPSHOT.jar"
QUERY = {"query": "fox blue", "offset": 0, "limit": 10, "timeoutMillis": 5000}


def post(port, path, body):
    request = urllib.request.Request(
        f"http://127.0.0.1:{port}/{path}",
        json.dumps(body).encode(),
        {"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(request, timeout=35) as response:
        return json.load(response)


def now():
    return time.perf_counter_ns() / 1e6


def summarize(values):
    ordered = sorted(values)
    return {f"p{p}": round(ordered[math.ceil(len(values) * p / 100) - 1], 3) for p in (50, 95, 99)}


def demo(root, samples):
    processes = {}

    def start(name, main, *args):
        ready = root / (name + ".ready")
        ready.unlink(missing_ok=True)
        with (root / (name + ".log")).open("ab") as log:
            process = subprocess.Popen(
                [
                    "java",
                    "-Xmx384m",
                    "-cp",
                    str(JAR),
                    "dev.searchforge.distributed." + main,
                    *map(str, args),
                ],
                stdout=log,
                stderr=subprocess.STDOUT,
                env={**os.environ, "SEARCHFORGE_BIND": "127.0.0.1"},
            )
        processes[name] = process
        until = now() + 20000
        while now() < until and process.poll() is None:
            if ready.exists() and (port := ready.read_text().strip()):
                return int(port)
            time.sleep(0.02)
        raise RuntimeError((root / (name + ".log")).read_text())

    def worker(name, shard, port=0, *source):
        return start(
            name, "WorkerMain", shard, 2, port, root / name, root / (name + ".ready"), *source
        )

    def kill(name):
        processes[name].kill()
        processes[name].wait(timeout=10)

    try:
        a = worker("a", 0)
        b = worker("b", 1)
        replica = worker("copy", 0, 0, f"http://127.0.0.1:{a}")
        c = start(
            "coord",
            "CoordinatorMain",
            0,
            root / "coord.ready",
            f"http://127.0.0.1:{a},http://127.0.0.1:{replica}",
            f"http://127.0.0.1:{b}",
        )
        seed = [{"id": i, "metadata": {}, "text": "blue fox forest"} for i in range(1, 201)]
        assert post(c, "ingest", {"upserts": seed, "deletes": []})["status"] == "COMPLETE"
        pin = post(c, "record", QUERY)
        assert pin["result"]["status"] == "COMPLETE"
        page = {"token": pin["token"], "offset": 0, "limit": 10}
        replay = {"token": pin["token"], "topK": 10, "timeoutMillis": 5000}
        print("Pinned", pin["result"]["generations"], flush=True)
        writes, search, fresh, pages = [], [], [], []
        for i in range(samples):
            marker = f"event{i}"
            batch = {
                "upserts": [{"id": 200, "text": "fox fox fox blue " + marker, "metadata": {}}],
                "deletes": [1] if i == 0 else [],
            }
            start_ms = now()
            receipt = post(c, "ingest", batch)
            ack = now()
            assert receipt["status"] == "COMPLETE"
            writes.append(ack - start_ms)
            result = post(c, "search", {**QUERY, "query": marker})
            visible = now()
            assert result["status"] == "COMPLETE" and [h["id"] for h in result["hits"]] == [200]
            fresh.append(visible - start_ms)
            t = now()
            assert post(c, "search", QUERY)["status"] == "COMPLETE"
            search.append(now() - t)
            t = now()
            assert post(c, "page", page) == pin
            pages.append(now() - t)
        changed = post(c, "replay", replay)
        assert changed["after"]["result"]["hits"][0]["id"] == 200
        print(
            "Live",
            changed["after"]["result"]["generations"],
            "first change",
            changed["changes"][0]["factors"],
            flush=True,
        )
        primary = post(a, "health", {})
        until = now() + 30000
        while post(replica, "health", {})["revision"] != primary["revision"]:
            if now() > until:
                raise RuntimeError("Follower did not catch up")
            time.sleep(0.05)
        kill("a")
        failover = post(c, "replay", replay)["after"]
        assert failover["versions"]["0"]["source"] == "replica"
        assert failover["result"] == changed["after"]["result"]
        print("Primary killed, replica served identical COMPLETE ranking", flush=True)
        kill("copy")
        lost = post(c, "replay", replay)
        assert lost["after"]["result"]["missingShards"] == [0]
        assert lost["after"]["result"]["status"] == "PARTIAL"
        assert post(c, "page", page) == pin
        print("Replica killed, live PARTIAL, missing shard 0, pinned page unchanged", flush=True)
        t = now()
        worker("a", 0, a)
        restored = post(c, "replay", replay)["after"]
        recovery = now() - t
        assert restored["result"] == changed["after"]["result"]
        print("Recovered", restored["result"]["generations"], flush=True)
        return {
            "samples": samples,
            "writeMs": summarize(writes),
            "writeStartThroughFirstSuccessfulReadMs": summarize(fresh),
            "liveSearchMs": summarize(search),
            "pageMs": summarize(pages),
            "identicalPinnedReads": samples + 1,
            "liveTop10Overlap": changed["overlap"],
            "liveUnchangedPositions": changed["samePositions"],
            "failoverCoverage": len(failover["versions"]) / 2,
            "degradedCoverage": len(lost["after"]["versions"]) / 2,
            "restartThroughVerifiedReplayMs": round(recovery, 3),
        }
    finally:
        for process in reversed(list(processes.values())):
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=8)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--samples", type=int, default=100)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if not JAR.exists() or not 1 <= args.samples <= 1000 or not __debug__:
        parser.error(
            "Build with mvn clean verify, enable Python assertions and use 1..1000 samples"
        )
    with tempfile.TemporaryDirectory(dir=JAR.parent) as folder:
        report = json.dumps(demo(Path(folder), args.samples), indent=2)
    print(report)
    if args.output:
        args.output.write_text(report + "\n")
