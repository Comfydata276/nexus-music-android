#!/usr/bin/env python3
"""A stand-in for GitHub's releases, for testing the phone's updater (update/) and
scripts/release-beta on devbox without GitHub. Test rig only: never part of the app.

    standin.py --data <folder> --cert <pem> --key <pem> --repo <owner/name>
               --api <port> --site <port> --assets <port> --admin <port>

Three HTTPS origins, as GitHub has them, on one host and three ports:

  - the API (api.github.com): GET /repos/<repo>/releases/latest and
    /repos/<repo>/releases?per_page=N, in GitHub's own shapes (tag_name, html_url,
    prerelease, draft, assets with name, size, digest "sha256:<hex>" and
    browser_download_url), newest first;
  - the site (github.com): /<repo>/releases/tag/<tag> (a page) and
    /<repo>/releases/download/<tag>/<name>, which answers 302 to the asset store with a
    signed-looking query, as GitHub does;
  - the asset store (release-assets.githubusercontent.com): the file.

And, on 127.0.0.1 only and plain HTTP, its admin:

  POST /__admin/release?tag=v0.9.1&name=<file name>&prerelease=1[&draft=1][&digest=<hex>]
       with the file as the body: published (newest first). `digest` states another
       SHA-256 than the file's (a release whose file does not match).
  POST /__admin/remove?tag=v0.9.1        POST /__admin/clear
  POST /__admin/mode?limit=<seconds>    the API answers as GitHub's rate limit (403,
       x-ratelimit-remaining 0, x-ratelimit-reset) for that many seconds from now
  POST /__admin/mode?cut=<bytes>&stall=<seconds>&flip=<byte index>&once=1
       the asset store cuts the connection after <bytes>, stalls <seconds> before the body,
       or serves the file with one byte changed; `once`: for the next download only.
       The asset store gives a strong ETag and carries out `Range: bytes=N-` when If-Range is
       that ETag (206); mode norange=1 ignores Range (200, the whole file), etag=<value> gives
       another ETag. A cut is at that byte of the file, wherever the answer starts.
  POST /__admin/mode?apifail=<status>   the API answers that status; apistall=<seconds>: the
       API answers that much later; baddigest=1: releases published now state a wrong digest.
       POST /__admin/mode with nothing: back to plain.
  GET  /__admin/log                      each request's origin, method, path (never a query)
  GET  /repos/<repo>/releases?...        the API's list, for scripts/release-beta
"""
import argparse
import hashlib
import re
import json
import os
import shutil
import ssl
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, urlsplit

args = None
lock = threading.Lock()
mode = {}
log = []


def origin(kind):
    return "https://%s:%d" % (args.host, getattr(args, kind))


def path_of(*parts):
    return os.path.join(args.data, *parts)


def releases():
    try:
        with open(path_of("releases.json")) as f:
            return json.load(f)
    except FileNotFoundError:
        return []


def save(listed):
    tmp = path_of("releases.json.tmp")
    with open(tmp, "w") as f:
        json.dump(listed, f, indent=1)
    os.replace(tmp, path_of("releases.json"))


def shaped(entry, number):
    """One release as GitHub's API lists it."""
    tag = entry["tag"]
    site = origin("site")
    assets = []
    for i, asset in enumerate(entry["assets"]):
        assets.append({
            "url": "%s/repos/%s/releases/assets/%d" % (origin("api"), args.repo, number * 100 + i),
            "id": number * 100 + i,
            "name": asset["name"],
            "label": "",
            "content_type": "application/vnd.android.package-archive",
            "state": "uploaded",
            "size": asset["size"],
            "digest": "sha256:" + asset["digest"],
            "download_count": 0,
            "created_at": entry["at"],
            "updated_at": entry["at"],
            "browser_download_url": "%s/%s/releases/download/%s/%s" % (site, args.repo, tag, quote(asset["name"])),
        })
    return {
        "url": "%s/repos/%s/releases/%d" % (origin("api"), args.repo, number),
        "html_url": "%s/%s/releases/tag/%s" % (site, args.repo, tag),
        "id": number,
        "tag_name": tag,
        "target_commitish": "main",
        "name": entry.get("title") or tag,
        "draft": entry.get("draft", False),
        "prerelease": entry.get("prerelease", False),
        "created_at": entry["at"],
        "published_at": entry["at"],
        "assets": assets,
        "body": "",
    }


def api_list():
    listed = releases()
    return [shaped(entry, len(listed) - i) for i, entry in enumerate(listed)]


class Handler(BaseHTTPRequestHandler):
    kind = ""
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def setup(self):
        # The TLS handshake on this connection's own thread, with a limit: a client that
        # connects and says nothing (a killed app's socket) never holds up the others.
        self.request.settimeout(15)
        if hasattr(self.request, "do_handshake"):
            self.request.do_handshake()
        BaseHTTPRequestHandler.setup(self)

    def noted(self):
        with lock:
            log.append("%.2f %s %s %s" % (time.time(), self.kind, self.command, urlsplit(self.path).path))

    def answer(self, code, body=b"", kind="application/json", headers=()):
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
        elif isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        for name, value in headers:
            self.send_header(name, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def do_GET(self):
        self.noted()
        url = urlsplit(self.path)
        query = parse_qs(url.query)
        getattr(self, "get_" + self.kind)(url.path, query)

    do_HEAD = do_GET

    def do_POST(self):
        self.noted()
        if self.kind != "admin":
            return self.answer(404, {"message": "Not Found"})
        url = urlsplit(self.path)
        query = {k: v[-1] for k, v in parse_qs(url.query).items()}
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        if url.path == "/__admin/release":
            tag, name = query["tag"], query["name"]
            folder = path_of("files", tag)
            os.makedirs(folder, exist_ok=True)
            with open(os.path.join(folder, name), "wb") as f:
                f.write(body)
            entry = {
                "tag": tag, "title": query.get("title", ""), "prerelease": query.get("prerelease") == "1",
                "draft": query.get("draft") == "1", "at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                # (mode baddigest=1: the digest stated is not the file's, as a release whose
                # digest went wrong would be.)
                "assets": [{"name": name, "size": len(body), "digest": query.get("digest") or hashlib.sha256(body + (b"x" if mode.get("baddigest") == "1" else b"")).hexdigest()}],
            }
            with lock:
                listed = [r for r in releases() if r["tag"] != tag]
                save([entry] + listed)
            return self.answer(201, shaped(entry, len(listed) + 1))
        if url.path == "/__admin/remove":
            with lock:
                save([r for r in releases() if r["tag"] != query.get("tag")])
            shutil.rmtree(path_of("files", query.get("tag", "-")), ignore_errors=True)
            return self.answer(200, {"removed": query.get("tag")})
        if url.path == "/__admin/clear":
            with lock:
                save([])
            shutil.rmtree(path_of("files"), ignore_errors=True)
            return self.answer(200, {"cleared": True})
        if url.path == "/__admin/mode":
            with lock:
                mode.clear()
                mode.update(query)
                if "limit" in query:
                    mode["limit_until"] = str(int(time.time()) + int(query["limit"]))
            return self.answer(200, dict(mode))
        return self.answer(404, {"message": "Not Found"})

    # ---- the API ----
    def get_api(self, path, query):
        base = "/repos/%s/releases" % args.repo
        with lock:
            until = int(mode.get("limit_until", "0"))
            now = dict(mode)
        if self.kind == "api" and "apifail" in now:
            return self.answer(int(now["apifail"]), {"message": "Server Error"})
        if self.kind == "api" and "apistall" in now:
            time.sleep(float(now["apistall"]))
        if self.kind == "api" and until > time.time():
            # As GitHub answers an address that has used its 60 requests an hour.
            return self.answer(403, {"message": "API rate limit exceeded for 127.0.0.1.", "documentation_url": "https://docs.github.com/rest/using-the-rest-api/rate-limits-for-the-rest-api"},
                               headers=[("x-ratelimit-limit", "60"), ("x-ratelimit-remaining", "0"), ("x-ratelimit-used", "60"),
                                        ("x-ratelimit-reset", str(until)), ("x-ratelimit-resource", "core")])
        if path == base + "/latest":
            for entry in api_list():
                if not entry["draft"] and not entry["prerelease"]:
                    return self.answer(200, entry)
            return self.answer(404, {"message": "Not Found", "documentation_url": "https://docs.github.com/rest/releases/releases#get-the-latest-release", "status": "404"})
        if path == base:
            per_page = int((query.get("per_page") or ["30"])[0])
            return self.answer(200, api_list()[:per_page])
        return self.answer(404, {"message": "Not Found"})

    get_admin = get_api

    # ---- the site ----
    def get_site(self, path, query):
        prefix = "/%s/releases/" % args.repo
        if path.startswith(prefix + "tag/"):
            return self.answer(200, "<html><body>release</body></html>", "text/html")
        if path.startswith(prefix + "download/"):
            tag, _, name = path[len(prefix + "download/"):].partition("/")
            entry = next((r for r in releases() if r["tag"] == tag), None)
            if entry is None or not any(quote(a["name"]) == name for a in entry["assets"]):
                return self.answer(404, "Not Found", "text/plain")
            # As GitHub: a 302 to the asset store, with a signed query (byte for byte).
            where = "%s/github-production-release-asset/1234/%s?sp=r&sv=2018-11-09&sr=b&spr=https&se=%s&rscd=attachment%%3B+filename%%3D%s&sig=%s" % (
                origin("assets"), uuid.uuid4(), time.strftime("%Y-%m-%dT%H%%3A%M%%3A%SZ", time.gmtime(time.time() + 300)),
                quote(name), quote("a/b+c=" + uuid.uuid4().hex, safe=""))
            with lock:
                mode["last"] = "%s/%s" % (tag, name)
            return self.answer(302, "", "text/html", [("Location", where)])
        return self.answer(404, "Not Found", "text/plain")

    # ---- the asset store ----
    def get_assets(self, path, query):
        if not path.startswith("/github-production-release-asset/"):
            return self.answer(404, "Not Found", "text/plain")
        with lock:
            which = mode.get("last")
            now = dict(mode)
            if mode.get("once") == "1":
                mode.clear()
        if not which:
            return self.answer(403, "Request has expired", "text/plain")
        tag, name = which.split("/", 1)
        with open(path_of("files", tag, name), "rb") as f:
            data = bytearray(f.read())
        if "flip" in now:
            data[int(now["flip"])] ^= 0x01
        # As GitHub's asset store: a strong ETag, and a Range carried out when If-Range is that
        # ETag (mode norange=1: Range ignored, the whole file; etag=<value>: another ETag).
        etag = now.get("etag") or '"0x%s"' % hashlib.sha256(bytes(data)).hexdigest()[:16].upper()
        asked = self.headers.get("Range") or ""
        start = 0
        if asked and "norange" not in now and self.headers.get("If-Range") in (None, etag):
            m = re.fullmatch(r"bytes=(\d+)-", asked)
            if m and int(m.group(1)) < len(data):
                start = int(m.group(1))
        with lock:
            log.append("%.2f assets range %s if-range %s -> %s" % (time.time(), asked or "-", self.headers.get("If-Range") or "-", "206 from %d" % start if start else "200"))
        self.send_response(206 if start else 200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(len(data) - start))
        self.send_header("ETag", etag)
        self.send_header("Accept-Ranges", "bytes")
        if start:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, len(data) - 1, len(data)))
        self.end_headers()
        if "stall" in now:
            time.sleep(float(now["stall"]))
        cut = int(now["cut"]) if "cut" in now else None
        # (Cut at that byte of the file, wherever this answer starts.)
        if cut is not None:
            cut = max(0, cut - start)
        data = data[start:]
        sent = 0
        step = 64 * 1024
        while sent < len(data):
            end = min(len(data), sent + step)
            if cut is not None and end > cut:
                end = cut
            if end > sent:
                self.wfile.write(bytes(data[sent:end]))
                self.wfile.flush()
                sent = end
            if cut is not None and sent >= cut:
                # Cut: the connection closes with the body short.
                self.close_connection = True
                try:
                    self.connection.shutdown(2)
                except OSError:
                    pass
                return
            if "slow" in now:
                time.sleep(float(now["slow"]))

    def get_admin_log(self):
        with lock:
            return self.answer(200, "\n".join(log) + "\n", "text/plain")


class AdminHandler(Handler):
    kind = "admin"

    def do_GET(self):
        if urlsplit(self.path).path == "/__admin/log":
            return self.get_admin_log()
        return Handler.do_GET(self)


def serve(kind, port, tls):
    handler = AdminHandler if kind == "admin" else type(kind.title() + "Handler", (Handler,), {"kind": kind})
    # (Reached by the emulator through adb reverse, the stand-in listens on this machine only.)
    local = kind == "admin" or args.host in ("127.0.0.1", "localhost")
    server = ThreadingHTTPServer(("127.0.0.1" if local else "0.0.0.0", port), handler)
    if tls:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(args.cert, args.key)
        server.socket = context.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
    threading.Thread(target=server.serve_forever, daemon=True).start()


def main():
    global args
    parser = argparse.ArgumentParser()
    for name in ("data", "cert", "key", "repo"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--host", default="10.0.2.2", help="the name the phone reaches this machine by")
    for name in ("api", "site", "assets", "admin"):
        parser.add_argument("--" + name, type=int, required=True)
    args = parser.parse_args()
    os.makedirs(args.data, exist_ok=True)
    for kind in ("api", "site", "assets"):
        serve(kind, getattr(args, kind), True)
    serve("admin", args.admin, False)
    print("stand-in for GitHub: api %s, site %s, assets %s; admin http://127.0.0.1:%d" % (origin("api"), origin("site"), origin("assets"), args.admin), flush=True)
    while True:
        time.sleep(3600)


if __name__ == "__main__":
    main()
