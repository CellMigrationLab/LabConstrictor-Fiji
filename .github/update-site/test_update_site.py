"""Test update_site.py with Fiji's real Updater against a throwaway WebDAV site on 127.0.0.1. Nothing goes to sites.imagej.net.

    python test_update_site.py <Fiji folder> <plugin jar>

The Fiji is copied, never changed. Checks: a wrong password is refused, `check` uploads nothing, `upload` puts the
jar on the site, a second run does nothing, other content under the same version is refused, and a person who follows the site gets the
first release and then the next one in its place."""
import base64
import functools
import gzip
import http.server
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import zipfile
from concurrent.futures import ThreadPoolExecutor
from email.utils import formatdate
from pathlib import Path
from urllib.parse import unquote, urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parent))
import update_site  # noqa: E402

SCRIPT = Path(update_site.__file__)
USER, PASSWORD = "tester", "not-a-real-password"
FIRST, SECOND = "0.1.0-alpha.1", "0.1.0-alpha.2"


class Dav(http.server.SimpleHTTPRequestHandler):
    """The WebDAV requests the Updater sends, behind Basic login like sites.imagej.net. Reading needs no login."""
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def path_of(self, url):
        return Path(self.directory) / unquote(urlsplit(url).path).lstrip("/")

    def answer(self, code, body=b"", **headers):
        self.send_response(code)
        for name, value in headers.items():
            self.send_header(name.replace("_", "-"), value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def read_body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers.get("Content-Length") or 0))
        data = b""
        while size := int(self.rfile.readline().split(b";")[0], 16):
            data += self.rfile.read(size)
            self.rfile.readline()
        self.rfile.readline()
        return data

    def handle_expect_100(self):
        return True if not self.allowed() else super().handle_expect_100()   # no "continue" for a request that is refused

    def allowed(self):
        want = "Basic " + base64.b64encode(("%s:%s" % (USER, PASSWORD)).encode()).decode()
        return self.headers.get("Authorization") == want

    def do_OPTIONS(self):
        self.answer(200, Allow="OPTIONS,GET,HEAD,PUT,PROPFIND,MOVE,LOCK,UNLOCK", DAV="1,2")

    def dav(self):
        if not self.allowed():
            self.close_connection = True
            return self.answer(401, WWW_Authenticate='Basic realm="test"', Connection="close")
        body, path = self.read_body(), self.path_of(self.path)
        if self.command == "PROPFIND":
            xml = ('<?xml version="1.0"?><D:multistatus xmlns:D="DAV:"><D:response><D:href>%s</D:href><D:propstat><D:prop/>'
                   '<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>' % self.path)
            return self.answer(207, xml.encode(), Content_Type="text/xml") if path.exists() else self.answer(404)
        if self.command == "MKCOL":
            path.mkdir()
        elif self.command == "PUT":
            path.write_bytes(body)
        elif self.command == "MOVE":
            path.replace(self.path_of(self.headers["Destination"]))
        elif self.command == "LOCK":
            xml = ('<?xml version="1.0"?><D:prop xmlns:D="DAV:"><D:lockdiscovery><D:activelock><D:locktype><D:write/></D:locktype><D:lockscope>'
                   '<D:exclusive/></D:lockscope><D:depth>0</D:depth><D:timeout>Second-600</D:timeout><D:locktoken><D:href>opaquelocktoken:1'
                   '</D:href></D:locktoken></D:activelock></D:lockdiscovery></D:prop>')
            return self.answer(200, xml.encode(), Content_Type="text/xml", Lock_Token="<opaquelocktoken:1>")
        elif self.command == "UNLOCK":
            return self.answer(204)
        self.answer(201)

    do_PROPFIND = do_MKCOL = do_PUT = do_MOVE = do_LOCK = do_UNLOCK = dav


class Server(http.server.ThreadingHTTPServer):
    def handle_error(self, request, client_address):
        pass   # the Updater drops its open connections when it ends


def copy_fiji(source, target):
    """The Fiji that uploads: everything the Updater looks at, with its list of checksums, so that it need not read every jar again."""
    for folder in ("jars", "plugins"):
        shutil.copytree(source / folder, target / folder)
    for name in ("db.xml.gz", ".checksums"):
        if (source / name).is_file():
            shutil.copy2(source / name, target)
    for old in (target / "plugins").glob("labconstrictor*"):
        old.unlink()
    return target


def small_fiji(source, target):
    """The Fiji of a person who follows the site: only the two jars the plugin depends on, so that the Updater is quick."""
    (target / "plugins").mkdir(parents=True)
    (target / "jars").mkdir()
    for pattern in ("ij-1.*.jar", "scijava-common-*.jar"):
        for jar in (source / "jars").glob(pattern):
            shutil.copy2(jar, target / "jars")
    (target / "db.xml.gz").write_bytes(gzip.compress(
        b'<pluginRecords><update-site name="Fiji-Latest" url="https://sites.imagej.net/Fiji/" official="true" timestamp="0"/></pluginRecords>'))
    return target


def variant(jar, target, text):
    """A copy of the jar with other content, as the next release would have."""
    with zipfile.ZipFile(jar) as old, zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as new:
        for entry in old.infolist():
            data = old.read(entry)
            new.writestr(entry, data + b"\n// " + text.encode() if entry.filename.endswith("LabConstrictor_Tools.groovy") else data)
    return target


class Rehearsal:
    """One throwaway site with the Fiji that uploads to it."""

    def __init__(self, source, jar, work):
        site = work / "site"
        site.mkdir(parents=True)
        (site / "db.xml.gz").write_bytes(gzip.compress(b"<pluginRecords />\n"))
        server = Server(("127.0.0.1", 0), functools.partial(Dav, directory=str(site)))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.url = "http://127.0.0.1:%d/" % server.server_port
        self.source, self.work, self.fiji = source, work, copy_fiji(source, work / "maintainer")
        self.first, self.second = variant(jar, work / "first.jar", FIRST), variant(jar, work / "second.jar", SECOND)

    def run(self, mode, version, file, password=PASSWORD, expect=0, says=""):
        env = dict(os.environ, UPDATE_SITE_USER=USER, UPDATE_SITE_PASSWORD=password)
        done = subprocess.run([sys.executable, str(SCRIPT), mode, "--fiji", str(self.fiji), "--jar", str(file), "--version", version,
                               "--url", self.url], env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8")
        assert done.returncode == expect and says in done.stdout, "%s %s: exit %d\n%s" % (mode, version, done.returncode, done.stdout)
        assert PASSWORD not in done.stdout, "the password is in the output"
        print("ok: %s %s: %s" % (mode, version, says), flush=True)


def test_upload(r):
    r.run("check", FIRST, r.first, password="wrong", expect=1, says="does not accept the user name and password")
    r.run("check", FIRST, r.first, says="Nothing was uploaded")
    assert not update_site.live(r.url), "check uploaded something"
    r.run("upload", FIRST, r.first, says="is the released jar")
    r.run("upload", FIRST, r.first, says="nothing to do")
    r.run("upload", FIRST, r.second, expect=1, says="A version is never replaced")
    assert PASSWORD.encode() not in gzip.decompress((r.fiji / "db.xml.gz").read_bytes()), "the password is in Fiji's db.xml.gz"


def test_follow(r):
    person = small_fiji(r.source, r.work / "person")
    update_site.updater(person, "add-update-site", update_site.SITE, r.url, program=r.source)
    for version, file in ((FIRST, r.first), (SECOND, r.second)):
        r.run("upload", version, file, says="is the released jar")
        update_site.updater(person, "update", "plugins/labconstrictor-fiji.jar", program=r.source)
        have = sorted(p.name for p in (person / "plugins").glob("labconstrictor*"))
        assert have == ["labconstrictor-fiji-%s.jar" % version], have
        print("ok: a person who follows the site has only %s" % version, flush=True)


def main(source, jar):
    java = [p.parent for p in (source / "java").rglob("java*") if p.name in ("java", "java.exe") and p.parent.name == "bin"]
    os.environ["PATH"] = os.pathsep.join([str(p) for p in java[:1]] + [os.environ["PATH"]])   # the copies have no java folder
    work = Path(tempfile.mkdtemp(prefix="update_site_test_"))
    try:
        with ThreadPoolExecutor() as pool:   # each test has its own site and its own Fiji
            tests = [pool.submit(lambda t=t: t(Rehearsal(source, jar, work / t.__name__))) for t in (test_upload, test_follow)]
            for test in tests:
                test.result()
    finally:
        shutil.rmtree(work, ignore_errors=True)
    print("all passed")


if __name__ == "__main__":
    main(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve())
