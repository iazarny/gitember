#!/usr/bin/env python3
"""Turns a Maven local repository into a flatpak-builder sources file.

usage: maven-sources.py <local-repo-dir> <pom.xml> > maven-sources.json

Every .jar/.pom becomes a `type: file` source placed under m2/ in Maven layout, so the
build can run `mvn -o -Dmaven.repo.local=m2`. The download URL comes from the repository id
Maven recorded in _remote.repositories; ids other than "central" are looked up in the pom.
"""
import hashlib, json, os, re, sys

repo_dir, pom = sys.argv[1], sys.argv[2]
repos = {"central": "https://repo.maven.apache.org/maven2/"}
text = open(pom, encoding="utf-8").read()
for block in re.findall(r"<(?:repository|pluginRepository)>(.*?)</(?:repository|pluginRepository)>", text, re.S):
    rid, url = re.search(r"<id>(.*?)</id>", block), re.search(r"<url>(.*?)</url>", block)
    if rid and url:
        repos[rid.group(1).strip()] = url.group(1).strip().rstrip("/") + "/"

sources = []
for root, _, files in os.walk(repo_dir):
    origin = {}
    tracking = os.path.join(root, "_remote.repositories")
    if os.path.exists(tracking):
        for line in open(tracking, encoding="utf-8"):
            if ">" in line and not line.startswith("#"):
                name, rid = line.strip().rstrip("=").split(">", 1)
                origin[name] = rid
    for name in files:
        if not name.endswith((".jar", ".pom")):
            continue
        rid = origin.get(name)
        if rid is None:
            sys.exit(f"no repository recorded for {os.path.join(root, name)}")
        # Maven 3.10 / 4 append a hash of the repository URL to the id.
        base = next((u for i, u in repos.items() if rid == i or rid.startswith(i + "-")), None)
        if base is None:
            sys.exit(f"unknown repository id {rid!r} for {name}")
        rel = os.path.relpath(root, repo_dir).replace(os.sep, "/")
        with open(os.path.join(root, name), "rb") as f:
            digest = hashlib.sha256(f.read()).hexdigest()
        sources.append({
            "type": "file",
            "url": f"{base}{rel}/{name}",
            "sha256": digest,
            "dest": f"m2/{rel}",
            "dest-filename": name,
        })

sources.sort(key=lambda s: s["url"])
json.dump(sources, sys.stdout, indent=2)
sys.stdout.write("\n")
