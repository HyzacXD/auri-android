#!/usr/bin/env python3
"""Writes update.json, which the app reads at startup: the newest version of each update channel on GitHub.

"release" is finished versions only (tag v1.0.0, v1.1), for the Main channel. "dev" is everything else, such as betas.
"alpha" is for apps up to 1.0.0-beta4, which know no channels.
Auri Preview (tag preview-...) is another app and is never offered.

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


found = {"release": None, "dev": None, "alpha": None}
for r in api("releases?per_page=30"):  # newest first
    # A mistake in either place must not send a beta to everybody
    finished = re.fullmatch(r"v\d+(\.\d+)*", r["tag_name"]) and not r["prerelease"]
    kinds = ["release"] if finished else ["dev", "alpha"] if "alpha" in r["tag_name"] else ["dev"]
    if "preview" in r["tag_name"].lower():
        continue
    if r["draft"] or all(found[k] for k in kinds) or not any(a["name"].endswith(".apk") for a in r["assets"]):
        continue
    e = entry(r)
    for k in kinds:
        found[k] = found[k] or e
json.dump(found, sys.stdout, indent=2)
print()
