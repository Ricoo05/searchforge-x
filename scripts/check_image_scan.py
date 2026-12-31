"""Fail closed on missing reports and high/critical Trivy findings, including unfixed CVEs."""

from collections import Counter
import json
import sys
from pathlib import Path


def findings(report):
    if report.get("SchemaVersion") != 2 or not report.get("Results"):
        raise ValueError("Expected a complete Trivy v2 image report with scan results")
    return [
        (result.get("Target"), item["VulnerabilityID"], item["Severity"])
        for result in report["Results"]
        for item in result.get("Vulnerabilities") or []
        if item["Severity"] in ("HIGH", "CRITICAL")
    ]


def summary(report):
    findings(report)
    packages = [
        item for result in report["Results"] for item in result.get("Vulnerabilities") or []
    ]
    return {
        "bySeverity": dict(Counter(item["Severity"] for item in packages)),
        "distinctAdvisories": len({item["VulnerabilityID"] for item in packages}),
        "withFixedVersion": sum(bool(item.get("FixedVersion")) for item in packages),
    }


if __name__ == "__main__":
    report = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    blocked = findings(report)
    print(json.dumps(summary(report), sort_keys=True))
    for target, identifier, severity in blocked:
        print(f"{severity}: {identifier} in {target}")
    print(f"Image scan: {len(blocked)} HIGH/CRITICAL findings")
    sys.exit(bool(blocked))
