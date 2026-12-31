"""Exercise synchronized writes, automatic placement and restart in isolated JVMs."""

import argparse
import json
import random
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time

from flight_demo import JAR, QUERY, now, post


def stress(controller, nodes, ports, start, kill, placed):
    """Move all serving roles to a replacement pair after several backfill passes."""
    kill("a")
    kill("b")
    placed(nodes[2:])
    rng = random.Random(6231)
    expected = {}
    ratios = {}

    def search():
        result = post(controller, "search", dict(QUERY, query="fuzz", limit=100))
        assert result["status"] == "COMPLETE"
        assert {hit["id"]: hit["document"]["text"] for hit in result["hits"]} == expected
        return result

    for i in range(42):
        ids = rng.sample(range(1, 69), 12)
        docs = [
            {"id": d, "text": f"fuzz fox update{i}", "metadata": {"sfx.vector": f"{d},{i + 1}"}}
            for d in ids[:9]
        ]
        ack = post(controller, "ingest", {"upserts": docs, "deletes": ids[9:]})
        assert ack["status"] == "COMPLETE", ack
        for doc in docs:
            expected[doc["id"]] = doc["text"]
            ratios[doc["id"]] = doc["id"] / (i + 1)
        for d in ids[9:]:
            expected.pop(d, None)
        baseline = search()
    print("42 batches with 504 operations matched the document oracle after each batch.")
    start("a", ports[0])
    start("b", ports[1])
    placed(nodes)
    assert search() == baseline
    kill("c")
    kill("d")
    placed(nodes[:2])
    assert search() == baseline
    result = post(
        controller,
        "hybrid",
        dict(QUERY, query="fuzz", vector=[1, 0], vectorWeight=1.0, depth=100, limit=100),
    )
    assert result["status"] == "COMPLETE"
    # For positive x and y, cosine against [1,0] increases monotonically with x/y.
    assert [hit["id"] for hit in result["page"]["hits"]] == sorted(
        expected, key=lambda d: (-ratios[d], d)
    )
    print("The replacement pair reproduced all text, ranks, generations and vector order.")


def demo(root, run_stress=False):
    count = 4 if run_stress else 3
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
                str(count),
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
            [origins[(i + j) % len(origins)] for j in range(min(2, len(origins)))]
            for i in range(count)
        ]
        while now() - started < 30000:
            layout = post(controller, "topology", {})
            if [row["owners"] for row in layout] == expected:
                print("Placement in %.1f ms" % (now() - started), expected, flush=True)
                return
            time.sleep(0.05)
        raise RuntimeError("Unexpected placement " + str(layout))

    try:
        ports = [start(name) for name in "abcd"[:count]]
        nodes = [f"http://127.0.0.1:{port}" for port in ports]
        controller = start("controller", origins=nodes)
        placed(nodes)
        if run_stress:
            return stress(controller, nodes, ports, start, kill, placed)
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
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--stress", action="store_true", help="Run the four-worker replacement and ranking oracle"
    )
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as tmp:
        demo(Path(tmp), args.stress)
