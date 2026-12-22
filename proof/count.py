"""Prints the configured target counts of a build event file and the configurations of a server.

Usage: count.py LABEL BUILD_EVENTS CONFIGS_JSON
"""

import json
import sys

label, events, configs = sys.argv[1:]
row = None
with open(events) as lines:
    for line in lines:
        metrics = json.loads(line).get("buildMetrics")
        if metrics:
            targets = metrics["targetMetrics"]
            row = [
                targets.get("targetsConfigured", 0),
                targets.get("targetsConfiguredNotIncludingAspects", 0),
                metrics.get("actionSummary", {}).get("actionsCreated", 0),
                metrics.get("timingMetrics", {}).get("analysisPhaseTimeInMs", 0),
            ]
if row is None:
    sys.exit(f"{label}: no build metrics")
with open(configs) as file:
    row.append(len(json.load(file)))
print("|", " | ".join(str(cell) for cell in [label, *row]), "|")
