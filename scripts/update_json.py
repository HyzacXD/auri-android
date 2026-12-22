#!/usr/bin/env python3
"""Writes update.json, which the app reads at startup: the newest release and the newest alpha on GitHub.

Needs the GitHub CLI and GH_REPO (owner/name). Usage: scripts/update_json.py > update.json
"""
import base64
import json
import os
import re
import subprocess
import sys

REPO = os.environ["GH_REPO"]


def api(path):
    return json.loads(subprocess.run(["gh", "api", f"repos/{REPO}/{path}"], check=True, capture_output=True, text=True).stdout)


def entry(release):
    """The version code is the one the tagged source was built with."""
    build = api(f"contents/app/build.gradle.kts?ref={release['tag_name']}")
    source = base64.b64decode(build["content"]).decode()
    return {
        "versionCode": int(re.search(r"versionCode\s*=\s*(\d+)", source).group(1)),
        "versionName": re.search(r'versionName\s*=\s*"([^"]+)"', source).group(1),
        "url": release["html_url"],
    }


found = {"release": None, "alpha": None}
for r in api("releases?per_page=30"):  # newest first
    kind = "alpha" if "alpha" in r["tag_name"] else "release"
    if r["draft"] or found[kind] or not any(a["name"].endswith(".apk") for a in r["assets"]):
        continue
    found[kind] = entry(r)
json.dump(found, sys.stdout, indent=2)
print()
