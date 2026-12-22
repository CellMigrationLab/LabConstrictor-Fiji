"""Put a released plugin jar on the LabConstrictor Fiji update site, with Fiji's own Updater, and check the result.

    python update_site.py check  --fiji <Fiji folder> --jar <jar> --version 0.1.0-alpha.11
    python update_site.py upload --fiji <Fiji folder> --jar <jar> --version 0.1.0-alpha.11

check   does everything except the upload. If a user name and password are set, it also checks that the site accepts them.
upload  uploads the jar, then reads the site back: the Updater can report a conflict and still exit with 0.

The user name and password come from UPDATE_SITE_USER and UPDATE_SITE_PASSWORD. The password goes to the Updater in a netrc file that is
deleted afterwards, so it is never on a command line or in Fiji's db.xml.gz.

File name: the Updater recognises a new version only when the version follows the name directly: labconstrictor-fiji-0.1.0-alpha.11.jar.
With the "v" of the tag (labconstrictor-fiji-v0.1.0-alpha.11.jar) every release would be a separate plugin and the old ones would stay.

Use a Fiji that is not in use by anybody: the jar is put into its plugins folder and the site is added to its list."""
import argparse
import gzip
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

NAME = "labconstrictor-fiji"
SITE = "LabConstrictor"
URL = "https://sites.imagej.net/LabConstrictor/"
VERSION = re.compile(r"\d+\.\d+\.\d+(-(alpha|beta|rc)\.\d+)?")


def fail(message):
    print("::error::" + message, flush=True)
    sys.exit(1)


def fetch(url):
    request = urllib.request.Request(url, headers={"Cache-Control": "no-cache", "User-Agent": "labconstrictor-fiji-release"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return response.read()


def live(url):
    """The files the site offers now: {file name: timestamp}. A file that was withdrawn has no <version> and is left out."""
    root = ET.fromstring(gzip.decompress(fetch(url + "db.xml.gz")))
    return {p.get("filename"): p.find("version").get("timestamp") for p in root.iter("plugin") if p.find("version") is not None}


def is_live(url, target, jar):
    """Whether the site offers exactly this jar, byte for byte, as the only LabConstrictor plugin."""
    ours = {name: stamp for name, stamp in live(url).items() if NAME in name}
    if set(ours) != {target}:
        return False
    served = fetch("%s%s-%s" % (url, target, ours[target]))
    if hashlib.sha256(served).digest() != hashlib.sha256(jar.read_bytes()).digest():
        fail("the site has %s with other content than the released jar. A version is never replaced: make a new release." % target)
    return True


def check_login(url, user, password):
    """Ask the site for its properties (a read) as this user."""
    manager = urllib.request.HTTPPasswordMgrWithDefaultRealm()
    manager.add_password(None, url, user, password)
    opener = urllib.request.build_opener(urllib.request.HTTPDigestAuthHandler(manager), urllib.request.HTTPBasicAuthHandler(manager))
    try:
        opener.open(urllib.request.Request(url, method="PROPFIND", headers={"Depth": "0"}), timeout=30).close()
    except (urllib.error.HTTPError, ValueError) as error:
        fail("the site does not accept the user name and password (%s). Check UPDATE_SITE_USER and UPDATE_SITE_PASSWORD." % error)
    print("the site accepts the user name and password")


def updater(fiji, *arguments, java_options=(), program=None):
    """Run the command-line Updater on this Fiji. `program` is the Fiji whose Updater runs, when it is another one (the tests)."""
    program = program or fiji
    java = next((p for p in sorted((program / "java").rglob("java*")) if p.name in ("java", "java.exe") and p.parent.name == "bin"), None)
    command = [str(java or "java"), "-Djava.awt.headless=true", "-Dimagej.dir=%s" % fiji, *java_options,
               "-cp", str(program / "jars" / "*"), "net.imagej.updater.CommandLine", *arguments]
    print("Updater: " + " ".join(arguments), flush=True)
    run = subprocess.run(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                         encoding="utf-8", errors="replace", timeout=600)
    lines = [line for line in run.stdout.replace("\r", "\n").splitlines() if line.strip()]
    print("\n".join("    " + line[:300] for line in lines[-40:]), flush=True)
    if run.returncode:
        fail("the Updater stopped with exit code %d (its output is above)" % run.returncode)
    return run.stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("mode", choices=["check", "upload"])
    parser.add_argument("--fiji", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--url", default=URL, help="another site, for the tests")
    args = parser.parse_args()
    if not VERSION.fullmatch(args.version):
        fail("'%s' is not a version like 0.1.0 or 0.1.0-alpha.2" % args.version)
    fiji = args.fiji.resolve()
    if not (fiji / "jars").is_dir() or not (fiji / "plugins").is_dir():
        fail("%s is not a Fiji folder" % fiji)
    user, password = os.environ.get("UPDATE_SITE_USER", ""), os.environ.get("UPDATE_SITE_PASSWORD", "")
    if args.mode == "upload" and not (user and password):
        fail("UPDATE_SITE_USER or UPDATE_SITE_PASSWORD is not set")
    if re.search(r"\s", user + password) or ":" in user:
        fail("the user name or the password has a space, a line break or (user name) a colon, which the Updater cannot read")

    target = "plugins/%s-%s.jar" % (NAME, args.version)
    print("on the site now: %s" % (", ".join(sorted(live(args.url))) or "nothing"))
    if user and password:
        check_login(args.url, user, password)
    else:
        print("no user name and password: the login is not checked")
    if is_live(args.url, target, args.jar):
        print("%s is already on the site: nothing to do" % target)
        return

    for old in (fiji / "plugins").glob(NAME + "*.jar"):
        old.unlink()
    shutil.copyfile(args.jar, fiji / target)
    updater(fiji, "edit-update-site", SITE, args.url, "webdav:" + (user or "nobody"), ".")
    if args.mode == "check":
        if "Would upload/remove 1 " not in updater(fiji, "upload", "--simulate", "--update-site", SITE, target):
            fail("the Updater would not upload exactly this one file (its output is above)")
        print("check passed: %s can be uploaded. Nothing was uploaded." % target)
        return

    handle, netrc = tempfile.mkstemp(prefix="netrc_")
    try:
        with os.fdopen(handle, "w", encoding="utf-8") as stream:
            stream.write("machine %s\nlogin %s\npassword %s\n" % (args.url.split("/")[2], user, password))
        updater(fiji, "upload", "--update-site", SITE, target, java_options=["-Dwebdav.netrc=" + netrc])
    finally:
        os.unlink(netrc)
    for wait in (0, 5, 15, 30):
        time.sleep(wait)
        if is_live(args.url, target, args.jar):
            print("uploaded: %s is on %s and is the released jar" % (target, args.url))
            return
    fail("after the upload the site offers %s, not only %s" % (", ".join(sorted(live(args.url))) or "nothing", target))


if __name__ == "__main__":
    main()
