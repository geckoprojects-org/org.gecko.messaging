#!/usr/bin/env python3
# Copyright (c) 2026 Contributors to the Eclipse Foundation.
#
# This program and the accompanying materials are made
# available under the terms of the Eclipse Public License 2.0
# which is available at https://www.eclipse.org/legal/epl-2.0/
#
# SPDX-License-Identifier: EPL-2.0
"""Median and range of the result files of load-round.sh: summary.py <directory> [<directory to compare with>]"""
import glob
import json
import os
import re
import statistics
import sys

# the number a profile is judged by, and its second one
MAIN = [("perSecond", "per second"), ("publishedPerSecond", "published per second")]
SECOND = [("p99Millis", "p99 ms")]


def load(directory):
    runs = {}
    for name in sorted(glob.glob(os.path.join(directory, "*.jsonl"))):
        setup = re.sub(r"-r\d+\.jsonl$", "", os.path.basename(name))
        with open(name) as f:
            for line in f:
                entry = json.loads(line)
                runs.setdefault((setup, entry["profile"]), []).append(entry)
    return runs


def numbers(entries, keys):
    for key, label in keys:
        values = [e[key] for e in entries if key in e]
        if values:
            return label, values
    return None, []


def plain(value):
    return f"{value:.0f}" if abs(value) >= 100 else f"{value:.2f}"


def cell(values):
    if not values:
        return "–"
    return f"{plain(statistics.median(values))} ({plain(min(values))}–{plain(max(values))})"


def main():
    runs = load(sys.argv[1])
    other = load(sys.argv[2]) if len(sys.argv) > 2 else None
    head = "| Setup | Profile | Runs | Number | Median (range) | p99 ms, median (range) |"
    rule = "|---|---|---|---|---|---|"
    if other is not None:
        head += " Before, median | Change |"
        rule += "---|---|"
    print(head)
    print(rule)
    for (setup, profile), entries in sorted(runs.items()):
        label, values = numbers(entries, MAIN)
        _, second = numbers(entries, SECOND)
        row = f"| {setup} | {profile} | {len(entries)} | {label or '–'} | {cell(values)} | {cell(second)} |"
        if other is not None:
            _, before = numbers(other.get((setup, profile), []), MAIN)
            if before and values:
                b = statistics.median(before)
                a = statistics.median(values)
                # a change within the range of either side is none
                inside = min(before) <= a <= max(before) or min(values) <= b <= max(values)
                row += f" {plain(b)} | {(a - b) / b * 100:+.0f} %{' (within the range)' if inside else ''} |"
            else:
                row += " – | – |"
        print(row)


if __name__ == "__main__":
    main()
