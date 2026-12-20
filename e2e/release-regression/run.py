#!/usr/bin/env python3
#
# Copyright 2026 Apollo Authors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

"""Run the candidate SDK against a private, disposable Quick Start server."""

import argparse
import base64
import contextlib
import hashlib
import json
import os
import select
import shutil
import signal
import socket
import socketserver
import subprocess as sp
import sys
import tempfile
import threading
import time
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
QUICK_START = "3.1.0"
SERVER = f"apollo-quick-start-{QUICK_START}"
ZIP_SHA256 = "35fcb501c40f51b73a965692200e42f61fb13b9bf843635bb90eef35b6bb643c"
HOST = "127.0.0.1"
PORTS = (8070, 8080, 8090)
BOOTS = {
    "3.3.10": ["-Dspring.config.import=apollo://application"],
    "4.2.0": ["-Dapollo.bootstrap.enabled=true", "-Dapollo.bootstrap.eagerLoad.enabled=true"],
}
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def output(line):
    print(line, flush=True)
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
            print("    " + line, file=summary)
    with (results / "summary.txt").open("a") as out:
        print(line, file=out)


def failure(label, reason):
    log = results / f"{label}.log"
    # Show assertions and build errors in CI without uploading server logs or credentials.
    errors = [
        line
        for line in log.read_text(errors="replace").splitlines()
        if "java.lang.AssertionError" in line or line.startswith("[ERROR]") or ": error:" in line
    ]
    for line in errors[:5]:
        print(line, file=sys.stderr)
    if errors and "java.lang.AssertionError" in errors[0]:
        reason += f" ({errors[0]})"
    return RuntimeError(f"{label} {reason}, see {log}")


def finish(p, label, timeout):
    try:
        if p.wait(timeout):
            raise failure(label, f"exited with {p.returncode}")
    except sp.TimeoutExpired:
        raise failure(label, f"timed out after {timeout}s") from None
    for line in (results / f"{label}.log").read_text(errors="replace").splitlines():
        if line.startswith(("PASS ", "  listener ")):
            output(line)


def run(cmd, label, cwd, timeout=90):
    with process(cmd, label, cwd) as p:
        finish(p, label, timeout)


@contextlib.contextmanager
def process(cmd, label, cwd):
    print(f"Running {label}", flush=True)
    log = results / (label + ".log")
    # Keep local Spring, Apollo and JVM overrides out of Quick Start and the consumers.
    env = None
    if cmd[0] == "java":
        keep = ("PATH", "JAVA_HOME", "HOME", "LANG", "LC_ALL", "TZ", "TMPDIR")
        env = {key: os.environ[key] for key in keep if key in os.environ}
    with log.open("w") as out:
        p = sp.Popen(cmd, cwd=cwd, env=env, stdout=out, stderr=sp.STDOUT)
        try:
            yield p
        finally:
            if p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=20)
                except sp.TimeoutExpired:
                    p.kill()
                    p.wait()


def wait_for(p, predicate, label, timeout=90):
    until = time.monotonic() + timeout
    while time.monotonic() < until and p.poll() is None:
        if predicate():
            return
        time.sleep(1 if label == "server" else 0.3)
    raise failure(label, "did not become ready")


def unpack(archive):
    cached = cache / f"{SERVER}.zip"
    download = not archive and not cached.exists()
    if download:
        url = f"https://github.com/apolloconfig/apollo-quick-start/releases/download/v{QUICK_START}/{SERVER}.zip"
        archive = work / "download.zip"
        sp.run(
            ["curl", "-fsSL", "--retry", "2", "--max-time", "300", url, "-o", archive], check=True
        )
    archive = archive or cached
    checksum = hashlib.sha256()
    with archive.open("rb") as src:
        for chunk in iter(lambda: src.read(1024 * 1024), b""):
            checksum.update(chunk)
    if checksum.hexdigest() != ZIP_SHA256:
        raise RuntimeError(f"Quick Start {QUICK_START} checksum mismatch in {archive}")
    if download:
        shutil.copyfile(archive, cached)
    with (
        zipfile.ZipFile(archive) as z,
        z.open(f"{SERVER}/apollo-all-in-one.jar") as src,
        (work / "server.jar").open("wb") as dest,
    ):
        shutil.copyfileobj(src, dest)


def candidate_version():
    sha = sp.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip()
    dirty = sp.check_output(["git", "status", "--short"], cwd=REPO, text=True)
    version = ET.parse(REPO / "pom.xml").findtext("./{*}properties/{*}revision")
    if not version:
        raise RuntimeError("Missing revision in root pom.xml")
    output(f"SDK {version} at {sha}" + (" (working tree changes)" if dirty else ""))
    (results / "source-status.txt").write_text(dirty)
    return version


def build(version):
    # Keep clean/install and generated flattened POMs out of the checkout.
    src = work / "sdk"
    src.mkdir()
    shutil.copyfile(REPO / "pom.xml", src / "pom.xml")
    for module in REPO.glob("apollo-*"):
        if module.is_dir():
            shutil.copytree(
                module,
                src / module.name,
                ignore=shutil.ignore_patterns("target", ".flattened-pom.xml"),
            )
    mvn = ["mvn", "-B", "-ntp", "-Dmaven.repo.local=" + str(cache / "m2")]
    run(
        mvn
        + [
            "-pl",
            "apollo-client-config-data,apollo-openapi",
            "-am",
            "-DskipTests",
            "-Dmaven.gitcommitid.skip=true",
            "clean",
            "install",
        ],
        "sdk-build",
        src,
        900,
    )
    shutil.copyfile(HERE / "pom.xml", work / "pom.xml")
    mvn.append(f"-Dcandidate={version}")
    run(
        mvn
        + [
            "org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath",
            "-Dmdep.outputFile=classpath",
        ],
        "deps",
        work,
        600,
    )
    cp = (work / "classpath").read_text().strip()
    jars = {Path(p).name: Path(p) for p in cp.split(os.pathsep)}

    def artifact(module):
        jar = src / module / "target" / f"{module}-{version}.jar"
        return jar.name, jar.read_bytes()

    for module in ["apollo-core", "apollo-client", "apollo-openapi"]:
        name, data = artifact(module)
        if jars[name].read_bytes() != data:
            raise RuntimeError(f"Stale {name}")
    run(["javac", "-cp", cp, "-d", work, HERE / "SdkCheck.java"], "compile-probe", work)
    shutil.copytree(HERE / "boot", work / "boot", ignore=shutil.ignore_patterns("target"))
    for boot in BOOTS:
        run(mvn + [f"-Dboot={boot}", "clean", "package"], f"build-{boot}", work / "boot", 900)
        jar = work / (boot + ".jar")
        shutil.copyfile(work / "boot/target/probe.jar", jar)
        with zipfile.ZipFile(jar) as z:
            for module in ["apollo-core", "apollo-client", "apollo-client-config-data"]:
                name, data = artifact(module)
                if z.read("BOOT-INF/lib/" + name) != data:
                    raise RuntimeError("Boot package has stale " + name)
    output("PASS candidate SDK JARs and both Boot packages verified")
    return str(work) + os.pathsep + cp


def ready():
    try:
        for port in PORTS:
            with HTTP.open(f"http://{HOST}:{port}/health", timeout=2) as res:
                if res.status != 200:
                    return False
        for service, port in [("admin", 8090), ("config", 8080)]:
            with HTTP.open(f"http://{HOST}:8080/services/{service}", timeout=2) as res:
                if not any(d["homepageUrl"] == f"http://{HOST}:{port}/" for d in json.load(res)):
                    return False
        # Portal caches discovery separately. Its health endpoint can turn green first.
        endpoint = "/openapi/v1/server/envs/LOCAL/config-db/config/find-all-config"
        req = urllib.request.Request(
            f"http://{HOST}:8070" + endpoint,
            headers={"Authorization": "Basic " + base64.b64encode(b"apollo:admin").decode()},
        )
        with HTTP.open(req, timeout=4) as res:
            return isinstance(json.load(res), list)
    except (OSError, ValueError):
        return False


def check_ports():
    for port in PORTS:
        with socket.socket() as test:
            test.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                test.bind((HOST, port))
            except OSError as exc:
                raise RuntimeError(
                    f"Cannot bind {HOST}:{port}, use free Quick Start ports"
                ) from exc


def start_server():
    check_ports()
    cmd = [
        "java",
        "-Xmx768m",
        "-Dspring.profiles.active=github,database-discovery,auth",
        "-Dspring.sql.config-init.mode=always",
        "-Dspring.sql.portal-init.mode=always",
        "-Dspring.h2.console.enabled=false",
        "-Dserver.address=" + HOST,
        "-Dapollo.service.registry.uri=http://127.0.0.1:${server.port}/",
        "-Dlogging.file.name=assembly.log",
        "-jar",
        "server.jar",
    ]
    for db in ["config", "portal"]:
        cmd.insert(
            1,
            f"-Dspring.{db}-datasource.url=jdbc:h2:mem:apollo-{db}-db;mode=mysql;"
            "DB_CLOSE_ON_EXIT=FALSE;DB_CLOSE_DELAY=-1;BUILTIN_ALIAS_OVERRIDE=TRUE;DATABASE_TO_UPPER=FALSE",
        )
    return process(cmd, "server", work)


# Keep the server running. Only the probe's requests are interrupted.
class Relay(socketserver.BaseRequestHandler):
    enabled = threading.Event()

    def handle(self):
        if not self.enabled.is_set():
            return
        with (
            contextlib.suppress(OSError),
            socket.create_connection((HOST, 8080), timeout=80) as target,
        ):
            streams = [self.request, target]
            while True:
                readable, _, _ = select.select(streams, [], [], 80)
                if not readable:
                    return
                for s in readable:
                    buf = s.recv(65536)
                    if not buf:
                        return
                    (target if s is self.request else self.request).sendall(buf)


def exercise(server, cp):
    jvm = [
        "java",
        "-Dapp.id=qa-sdk-a",
        "-Dapollo.cluster=default",
        f"-Dapollo.meta=http://{HOST}:8080",
    ]

    def client(action, *params, options=(), cache_name="cache"):
        if server.poll() is not None:
            raise failure("server", "stopped unexpectedly")
        return jvm + [
            *options,
            f"-Dapollo.cache-dir={work / cache_name}",
            "-cp",
            cp,
            "SdkCheck",
            action,
            *params,
        ]

    def publish(value):
        run(client("publish", value), f"publish-{value}", work)

    for action in ["setup", "online", "isolate", "linked", "permissions"]:
        run(client(action), action, work)

    with socketserver.ThreadingTCPServer((HOST, 0), Relay) as relay:
        relay.daemon_threads = True
        blocked = f"-Dapollo.config-service=http://{HOST}:{relay.server_address[1]}/"
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        try:
            run(client("empty", options=[blocked], cache_name="empty-cache"), "empty", work)
            run(client("offline", options=[blocked]), "offline", work)
            with process(client("recover", options=[blocked]), "recover", work) as p:
                wait_for(p, (work / "ready").exists, "recover")
                publish("v3")
                Relay.enabled.set()
                finish(p, "recover", 50)
            Relay.enabled.clear()
            value = "v3"
            for boot in BOOTS:
                updated = f"updated-{boot}"
                exercise_boot(boot, jvm, blocked, publish, value, updated)
                value = updated
        finally:
            relay.shutdown()


def exercise_boot(boot, jvm, blocked, publish, value, updated):
    directory = work / boot
    directory.mkdir()
    # Make the configured cache path unusable so the executable JAR must fall back.
    (directory / "blocked").touch()
    common = jvm + BOOTS[boot] + [f"-Dapollo.cache-dir={directory / 'blocked'}"]
    launch = ["-jar", work / f"{boot}.jar"]
    online = common + [f"-Dexpect={value}", f"-Dnext={updated}"] + launch
    with process(online, boot, directory) as p:
        wait_for(p, (directory / "ready").exists, boot)
        publish(updated)
        finish(p, boot, 50)
    run(common + [blocked, f"-Dexpect={updated}"] + launch, f"{boot}-offline", directory)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--quick-start", type=Path, help=f"official {QUICK_START} release ZIP")
    parser.add_argument(
        "--cache",
        type=Path,
        default=Path.home() / ".cache/apollo-java-regression",
        help="location for the Maven repository, Quick Start ZIP and logs",
    )
    args = parser.parse_args()
    cache = args.cache.resolve()
    if cache == REPO or REPO in cache.parents:
        parser.error("--cache must be outside the SDK source tree")
    cache.mkdir(parents=True, exist_ok=True)
    results = Path(tempfile.mkdtemp(prefix="run-", dir=cache))
    print("Results " + str(results), flush=True)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    try:
        with tempfile.TemporaryDirectory(prefix="apollo-test-") as tmp:
            work = Path(tmp)
            version = candidate_version()
            check_ports()
            unpack(args.quick_start)
            cp = build(version)
            with start_server() as server:
                wait_for(server, ready, "server", 120)
                output(f"PASS Quick Start {QUICK_START} H2, Portal + Config + Admin ready")
                exercise(server, cp)
    except (KeyboardInterrupt, SystemExit):
        output("INTERRUPTED")
        raise
    except Exception as exc:
        output(f"FAIL {exc}")
        raise
    output("PASS all automated scenarios. Disposable server stopped.")
