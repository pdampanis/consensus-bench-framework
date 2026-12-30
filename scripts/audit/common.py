"""What the checks of this folder share: the runs of an archive, its files, Prometheus."""
import csv
import glob
import json
import os
import sys
import urllib.parse
import urllib.request
from datetime import datetime


def seconds(stamp):
    """A time of a manifest (ISO, UTC) as Unix seconds."""
    return datetime.fromisoformat(stamp.replace("Z", "+00:00")).timestamp()


def runs(archive):
    """[(manifest, folder)] of every run. An archive without runs is an error, not a pass."""
    found = []
    for path in sorted(glob.glob(archive + "/results/**/manifest.json", recursive=True)):
        try:
            with open(path) as f:
                found.append((json.load(f), os.path.dirname(path)))
        except ValueError as e:
            sys.exit(f"{path} is not readable: {e}")
    if not found:
        sys.exit(f"no runs in {archive}/results")
    return found


def table(path):
    """The rows of a CSV file, as dictionaries."""
    with open(path, newline="") as f:
        return list(csv.DictReader(f))


def throughput(folder):
    """{second of the run: writes committed in it}."""
    with open(folder + "/throughput.csv", newline="") as f:
        return {int(second): int(count) for second, count in csv.reader(f)}


def ask(url, call, **parameters):
    """The result of one query to the Prometheus at url."""
    address = f"{url}/api/v1/{call}?{urllib.parse.urlencode(parameters)}"
    with urllib.request.urlopen(address, timeout=60) as answer:
        return json.load(answer)["data"]["result"]


def nodes(size):
    """A pattern for the addresses of the first nodes, those of a cluster of this size."""
    return "|".join(f"10[.]0[.]0[.]{10 + k}(:.*)?" for k in range(1, size + 1))
