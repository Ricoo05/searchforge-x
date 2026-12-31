"""Exercise synchronized writes, automatic placement and restart in isolated JVMs."""

import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time

from flight_demo import JAR, QUERY, now, post


def demo(root):
    children = {}
    key = secrets.token_hex(24)

    def start(name, port=0, origins=()):
        ready = root / (name + ".ready")
        ready.unlink(missing_ok=True)
        process = subprocess.Popen(
            [
                "java",
                "-Xmx256m",
                "-cp",
                str(JAR),
                "dev.searchforge.distributed.ManagedMain",
                "coordinator" if origins else "worker",
                str(port),
                str(ready),
                str(root / name),
                "3",
                *origins,
            ],
            env={**os.environ, "SEARCHFORGE_BIND": "127.0.0.1", "SEARCHFORGE_CLUSTER_KEY": key},
        )
        children[name] = process
        until = now() + 20000
        while process.poll() is None and now() < until:
            if ready.exists() and (value := ready.read_text().strip()):
                return int(value)
            time.sleep(0.05)
        raise RuntimeError("Startup failed for " + name)

    def kill(name):
        process = children.pop(name)
        process.kill()
        process.wait(timeout=15)

    def placed(origins):
        started = now()
        expected = [
            [origins[(i + j) % len(origins)] for j in range(min(2, len(origins)))] for i in range(3)
        ]
        while now() - started < 30000:
            layout = post(controller, "topology", {})
            if [row["owners"] for row in layout] == expected:
                print("Placement in %.1f ms" % (now() - started), expected, flush=True)
                return
            time.sleep(0.05)
        raise RuntimeError("Unexpected placement " + str(layout))

    try:
        ports = [start(name) for name in "abc"]
        nodes = [f"http://127.0.0.1:{port}" for port in ports]
        controller = start("controller", origins=nodes)
        placed(nodes)
        docs = [{"id": i, "text": "blue fox", "metadata": {}} for i in range(1, 31)]
        assert post(controller, "ingest", {"upserts": docs, "deletes": []})["status"] == "COMPLETE"
        pin = post(controller, "record", QUERY)
        kill("a")
        placed(nodes[1:])
        change = {
            "upserts": [{"id": 30, "text": "fox fox fox blue", "metadata": {}}],
            "deletes": [1],
        }
        started = now()
        receipt = post(controller, "ingest", change)
        assert receipt["status"] == "COMPLETE"
        replay = post(
            controller, "replay", {"token": pin["token"], "topK": 10, "timeoutMillis": 5000}
        )
        live = replay["after"]["result"]
        assert live["status"] == "COMPLETE" and live["hits"][0]["id"] == 30
        print(
            json.dumps(
                {
                    "writeToReplayMillis": round(now() - started, 2),
                    "receipt": receipt,
                    "coverage": live["status"],
                    "samePositions": replay["samePositions"],
                    "before": pin["result"]["generations"],
                    "after": live["generations"],
                }
            ),
            flush=True,
        )
        assert post(controller, "page", {"token": pin["token"], "offset": 0, "limit": 10}) == pin
        start("a", ports[0])
        placed(nodes)
        kill("controller")
        controller = start("controller", origins=nodes)
        placed(nodes)
        assert post(controller, "search", QUERY) == live
        kill("b")
        kill("c")
        placed(nodes[:1])
        assert post(controller, "search", QUERY) == live
        assert post(controller, "ingest", change)["status"] == "FAILED"
        print("Recovered identical ranking. One remaining copy served reads and refused writes.")
    finally:
        for name in list(children):
            kill(name)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        demo(Path(tmp))
