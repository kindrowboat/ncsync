#!/usr/bin/env python3
"""Spike 0c: time WebDAV listings, try the sync-token REPORT, look up file IDs.

Standard library only. Prompts for the username and an *app password*. The
password is never written to the log or to disk. Read-only: it changes nothing
on the server.

Usage:  python3 spikes/propfind_probe.py [folder ...]
Default folders: Notes, InstantUpload, and the small test vault.
The log goes to spikes/propfind_probe.log (timings and counts, plus the paths
that file-ID lookups resolve to).
"""
import base64, getpass, http.client, os, re, ssl, statistics, sys, threading, time
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import quote, unquote

HOST = "share.mayfirst.org"
HERE = os.path.dirname(os.path.abspath(__file__))
LOG = os.path.join(HERE, "propfind_probe.log")
FOLDERS = sys.argv[1:] or ["Notes", "InstantUpload", "hands/2026-11-27 ncsync/ncsync-test-vault"]
NS = {"d": "DAV:", "oc": "http://owncloud.org/ns", "nc": "http://nextcloud.org/ns"}
REPEAT = 5


def log(msg):
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')}  {msg}"
    print(line, flush=True)
    with open(LOG, "a") as f:
        f.write(line + "\n")


class Dav:
    """One persistent HTTPS connection (keep-alive), like an app would use."""
    def __init__(self, user, pw):
        self.user = user
        self.auth = "Basic " + base64.b64encode(f"{user}:{pw}".encode()).decode()
        self.ctx = ssl.create_default_context()
        self.conn = None

    def req(self, method, path, body=None, headers=None):
        h = {"Authorization": self.auth, "Content-Type": "application/xml; charset=utf-8"}
        h.update(headers or {})
        for attempt in (1, 2):
            if self.conn is None:
                self.conn = http.client.HTTPSConnection(HOST, context=self.ctx, timeout=120)
            try:
                t = time.perf_counter()
                self.conn.request(method, path, body=body.encode() if body else None, headers=h)
                r = self.conn.getresponse()
                data = r.read()
                return r.status, dict(r.getheaders()), data, time.perf_counter() - t
            except (http.client.HTTPException, OSError):
                self.conn.close(); self.conn = None
                if attempt == 2:
                    raise

    def files(self, rel=""):
        p = f"/remote.php/dav/files/{quote(self.user)}/" + quote(rel.strip("/"))
        return p if p.endswith("/") else p + "/"


PROPS_ETAG = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:getetag/></d:prop></d:propfind>"""
PROPS_FULL = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">
<d:prop><d:getetag/><oc:fileid/><d:getlastmodified/><d:getcontentlength/><d:resourcetype/></d:prop></d:propfind>"""


def parse(data):
    """-> list of (href, is_dir, etag, fileid)"""
    out = []
    for r in ET.fromstring(data).findall("d:response", NS):
        href = unquote(r.findtext("d:href", "", NS))
        prop = r.find("d:propstat/d:prop", NS)
        is_dir = prop is not None and prop.find("d:resourcetype/d:collection", NS) is not None
        etag = prop.findtext("d:getetag", "", NS) if prop is not None else ""
        fid = prop.findtext("oc:fileid", "", NS) if prop is not None else ""
        out.append((href, is_dir, etag, fid))
    return out


def timed(dav, label, method, path, body, headers, n=REPEAT):
    times, size, status = [], 0, None
    for _ in range(n):
        status, _, data, dt = dav.req(method, path, body, headers)
        times.append(dt); size = len(data)
    log(f"  {label}: status {status}, {size} B, median {statistics.median(times)*1000:.0f} ms "
        f"(min {min(times)*1000:.0f}, max {max(times)*1000:.0f}, n={n})")
    return data


def walk(dav, root):
    """Recursive Depth:1 walk. Returns (files, dirs, requests, seconds, ids)."""
    files = dirs = reqs = 0
    ids = {}
    todo = [dav.files(root)]
    t = time.perf_counter()
    while todo:
        path = todo.pop()
        status, _, data, _ = dav.req("PROPFIND", path, PROPS_FULL, {"Depth": "1"})
        reqs += 1
        if status != 207:
            log(f"    walk: {status} on a folder; skipped"); continue
        for i, (href, is_dir, etag, fid) in enumerate(parse(data)):
            if i == 0:
                continue  # the folder itself
            ids.setdefault("dir" if is_dir else "file", (fid, href))
            if is_dir:
                dirs += 1; todo.append(quote(href))
            else:
                files += 1
    return files, dirs, reqs, time.perf_counter() - t, ids


def walk_parallel(make_dav, root, workers=4):
    lock = threading.Lock()
    counts = {"files": 0, "dirs": 0, "reqs": 0}
    local = threading.local()

    def one(path):
        if not hasattr(local, "dav"):
            local.dav = make_dav()
        status, _, data, _ = local.dav.req("PROPFIND", path, PROPS_FULL, {"Depth": "1"})
        subs = []
        with lock:
            counts["reqs"] += 1
            if status == 207:
                for i, (href, is_dir, _, _) in enumerate(parse(data)):
                    if i == 0:
                        continue
                    if is_dir:
                        counts["dirs"] += 1; subs.append(quote(href))
                    else:
                        counts["files"] += 1
        return subs

    t = time.perf_counter()
    with ThreadPoolExecutor(workers) as ex:
        pending = {ex.submit(one, make_dav().files(root))}
        while pending:
            done = {f for f in pending if f.done()}
            if not done:
                time.sleep(0.005); continue
            pending -= done
            for f in done:
                for s in f.result():
                    pending.add(ex.submit(one, s))
    return counts, time.perf_counter() - t


def search_ids(dav, ids):
    """WebDAV SEARCH (basicsearch) for oc:fileid = each id, OR'd together."""
    conds = "".join(f"<d:eq><d:prop><oc:fileid/></d:prop><d:literal>{i}</d:literal></d:eq>" for i in ids)
    where = conds if len(ids) == 1 else f"<d:or>{conds}</d:or>"
    body = f"""<?xml version="1.0"?>
<d:searchrequest xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">
 <d:basicsearch>
  <d:select><d:prop><oc:fileid/><d:getetag/><d:resourcetype/></d:prop></d:select>
  <d:from><d:scope><d:href>/files/{dav.user}</d:href><d:depth>infinity</d:depth></d:scope></d:from>
  <d:where>{where}</d:where>
  <d:orderby/>
 </d:basicsearch>
</d:searchrequest>"""
    return dav.req("SEARCH", "/remote.php/dav/", body, {"Content-Type": "text/xml"})


def main():
    user = input("Nextcloud username: ").strip()
    pw = getpass.getpass("App password (not shown, not saved): ")
    make_dav = lambda: Dav(user, pw)
    dav = make_dav()
    log(f"=== spike 0c start, folders: {FOLDERS}")

    # 1. ETag checks
    log("1. ETag checks (one keep-alive connection)")
    for label, rel in [("account root", "")] + [(f, f) for f in FOLDERS]:
        log(f" {label}")
        timed(dav, "PROPFIND Depth:0 getetag", "PROPFIND", dav.files(rel), PROPS_ETAG, {"Depth": "0"})
        timed(dav, "PROPFIND Depth:1 getetag", "PROPFIND", dav.files(rel), PROPS_ETAG, {"Depth": "1"})

    # 2. Full listings
    log("2. Full listings")
    sample = {}
    for rel in FOLDERS:
        f, d, n, dt, ids = walk(dav, rel)
        sample[rel] = ids
        log(f" {rel}: sequential Depth:1 walk: {f} files, {d} folders, {n} requests, {dt:.2f} s")
        counts, dt = walk_parallel(make_dav, rel)
        log(f" {rel}: 4-way parallel walk: {counts['files']} files, {counts['dirs']} folders, "
            f"{counts['reqs']} requests, {dt:.2f} s")
        status, _, data, dt = dav.req("PROPFIND", dav.files(rel), PROPS_FULL, {"Depth": "infinity"})
        extra = f", {len(parse(data)) - 1} entries" if status == 207 else ""
        log(f" {rel}: PROPFIND Depth:infinity: status {status}, {len(data)} B, {dt:.2f} s{extra}")

    # 3. sync-token
    log("3. sync-token")
    rel = FOLDERS[0]
    body = """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:sync-token/></d:prop></d:propfind>"""
    status, _, data, _ = dav.req("PROPFIND", dav.files(rel), body, {"Depth": "0"})
    token = ""
    if status == 207:
        prop = ET.fromstring(data).find("d:response/d:propstat", NS)
        token = ET.fromstring(data).findtext(".//d:sync-token", "", NS)
        pstat = ET.fromstring(data).findtext(".//d:propstat/d:status", "", NS)
        log(f" PROPFIND d:sync-token on {rel}: 207, propstat '{pstat}', token {'present' if token else 'absent'}")
    else:
        log(f" PROPFIND d:sync-token on {rel}: status {status}")
    for tok_label, tok in [("empty token", ""), ("returned token", token)]:
        if tok_label == "returned token" and not token:
            continue
        rep = f"""<?xml version="1.0"?><d:sync-collection xmlns:d="DAV:">
<d:sync-token>{tok}</d:sync-token><d:sync-level>1</d:sync-level>
<d:prop><d:getetag/></d:prop></d:sync-collection>"""
        status, hdrs, data, dt = dav.req("REPORT", dav.files(rel), rep, {"Depth": "1"})
        snippet = re.sub(r"\s+", " ", data[:400].decode(errors="replace"))
        log(f" REPORT sync-collection ({tok_label}): status {status}, {dt*1000:.0f} ms, body starts: {snippet}")

    # 4. File-ID lookup
    log("4. File-ID lookup (SEARCH basicsearch on oc:fileid)")
    tests = []
    for rel, ids in sample.items():
        for kind, (fid, href) in ids.items():
            if fid:
                tests.append((f"{kind} from {rel}", fid, href))
    for label, fid, href in tests[:4]:
        status, _, data, dt = search_ids(dav, [fid])
        got = parse(data) if status == 207 else []
        ok = any(g[0].rstrip("/") == href.rstrip("/") for g in got)
        log(f" {label} id {fid}: status {status}, {dt*1000:.0f} ms, {len(got)} hit(s), matches listing: {ok}")
        if status != 207:
            log(f"   body starts: {re.sub(r'\\s+', ' ', data[:300].decode(errors='replace'))}")
    # IDs from the 0a push log, including the pair that pinged every 5 minutes
    push_ids = ["49373415", "49373455", "49456593", "49422154", "39143651"]
    status, _, data, dt = search_ids(dav, push_ids)
    got = parse(data) if status == 207 else []
    log(f" batch of {len(push_ids)} push-log ids: status {status}, {dt*1000:.0f} ms, {len(got)} hit(s)")
    for href, is_dir, _, fid in got:
        log(f"   {fid} -> {'dir ' if is_dir else 'file'} {href}")
    log("=== spike 0c end")


if __name__ == "__main__":
    main()
