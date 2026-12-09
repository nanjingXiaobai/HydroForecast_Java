"""Prepare an offline Linux candidate bundle on a connected Windows/Linux machine."""
import argparse
import hashlib
import json
import shutil
import subprocess
import sys
import tarfile
import urllib.request
from pathlib import Path
from xml.etree import ElementTree as ET
from audit_glibc import audit

ROOT = Path(__file__).resolve().parents[2]
RELEASE = "20261013"
ASSET = "cpython-3.11.17+20261013-x86_64-unknown-linux-gnu-install_only.tar.gz"


def fetch(url, destination):
    request = urllib.request.Request(url, headers={"User-Agent": "longtermpython-offline-preparation"})
    with urllib.request.urlopen(request, timeout=120) as response, destination.open("wb") as handle:
        shutil.copyfileobj(response, handle)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--finalize", action="store_true", help="Re-audit and finish an already downloaded candidate")
    args = parser.parse_args()
    output = args.output.resolve()
    if output.exists() and not args.finalize:
        raise RuntimeError("Output must be a new directory; existing bundles are never overwritten")
    if args.finalize and not (output / "runtime" / ASSET).is_file():
        raise RuntimeError("Finalize requires the previously downloaded runtime")
    (output / "runtime").mkdir(parents=True, exist_ok=args.finalize)
    (output / "wheelhouse").mkdir(exist_ok=args.finalize)
    manifest = ROOT / "longtermpython/deploy/requirements-linx219.txt"
    shutil.copy2(manifest, output / "requirements.txt")
    print("Downloading independent Linux Python runtime", flush=True)
    request = urllib.request.Request(f"https://api.github.com/repos/astral-sh/python-build-standalone/releases/tags/{RELEASE}",
                                     headers={"User-Agent": "longtermpython-offline-preparation"})
    with urllib.request.urlopen(request, timeout=60) as response:
        release = json.load(response)
    asset = next(item for item in release["assets"] if item["name"] == ASSET)
    runtime = output / "runtime" / ASSET
    if not args.finalize:
        fetch(asset["browser_download_url"], runtime)
    digest = "sha256:" + hashlib.sha256(runtime.read_bytes()).hexdigest()
    if asset.get("digest") != digest:
        raise RuntimeError("Runtime digest is unavailable or does not match the upstream release")
    common = [sys.executable, "-m", "pip", "download", "--only-binary=:all:", "--python-version", "311",
              "--implementation", "cp", "--abi", "cp311", "--platform", "manylinux_2_17_x86_64",
              "--platform", "manylinux2014_x86_64", "--platform", "manylinux2010_x86_64",
              "--platform", "manylinux1_x86_64", "--platform", "linux_x86_64", "--dest", str(output / "wheelhouse")]
    print("Downloading CPU-only torch", flush=True)
    if not args.finalize:
        subprocess.run(common + ["--no-deps", "--index-url", "https://download.pytorch.org/whl/cpu", "torch==2.6.0+cpu"], check=True)
    print("Downloading all remaining dependencies", flush=True)
    subprocess.run(common + (["--no-index"] if args.finalize else []) +
                   ["--find-links", str(output / "wheelhouse"), "-r", str(manifest)], check=True)
    audit(output)
    payload = output / "payload"
    if args.finalize and payload.exists():
        if payload.parent != output:
            raise RuntimeError("Refusing to replace payload outside the candidate bundle")
        shutil.rmtree(payload)
    for name in ("service", "model", "model_v3"):
        shutil.copytree(ROOT / "longtermpython" / name, payload / "longtermpython" / name,
                        ignore=shutil.ignore_patterns("__pycache__", "*.pyc", "*.log"), dirs_exist_ok=args.finalize)
    # Older Linx/tar locales can extract UTF-8 archive path names differently from
    # SHA256SUMS. Keep every deployed file name ASCII, including model directories.
    for name in ("model", "model_v3"):
        model_root = payload / "longtermpython" / name
        for source_name, target_name in (("模型预测", "forecast"), ("模型训练", "training")):
            source = model_root / source_name
            if source.exists():
                source.rename(model_root / target_name)
    # The predictor and training compatibility shim import each other by path.
    for script in (payload / "longtermpython").rglob("*.py"):
        source = script.read_text(encoding="utf-8")
        adjusted = (source.replace('"模型训练"', '"training"').replace("'模型训练'", "'training'")
                   .replace('"模型预测"', '"forecast"').replace("'模型预测'", "'forecast'"))
        if adjusted != source:
            script.write_text(adjusted, encoding="utf-8", newline="\n")
    config = ET.parse(ROOT / "conf/longtermpython/stations.xml")
    for node in [config.getroot(), *config.getroot().findall("station")]:
        for key in ("runnerPath", "featureCsv", "factorScoresCsv", "modelWeights"):
            value = node.get(key)
            if value:
                node.set(key, value.replace("/模型预测/", "/forecast/").replace("/模型训练/", "/training/"))
    for station in config.getroot().findall("station"):
        if station.get("rainfallTest") == "true":
            station.set("rainfallSenid", "")
            station.set("rainfallTest", "false")
    (payload / "conf/longtermpython").mkdir(parents=True, exist_ok=args.finalize)
    config.write(payload / "conf/longtermpython/stations.xml", encoding="utf-8", xml_declaration=True)
    for name in ("install.sh", "start.sh", "native_env.sh", "check_runtime.py", "OFFLINE-LINX.md"):
        (output / name).write_text((Path(__file__).parent / name).read_text(encoding="utf-8"), encoding="utf-8", newline="\n")
    non_ascii = [path.relative_to(output).as_posix() for path in output.rglob("*")
                 if not path.relative_to(output).as_posix().isascii()]
    if non_ascii:
        raise RuntimeError(f"Bundle file names must be ASCII; found {len(non_ascii)} incompatible paths")
    checksums = []
    for path in sorted(output.rglob("*")):
        if path.is_file() and path.name != "SHA256SUMS":
            checksums.append(hashlib.sha256(path.read_bytes()).hexdigest() + "  " + path.relative_to(output).as_posix())
    (output / "SHA256SUMS").write_text("\n".join(checksums) + "\n", encoding="utf-8", newline="\n")
    destination = output.with_suffix(".tar.gz")
    with tarfile.open(destination, "w:gz") as handle:
        handle.add(output, arcname=output.name)
    print(f"CANDIDATE_BUNDLE={destination}", flush=True)
    print("This bundle has not been executed on Linx. Run the included checks on the target server.", flush=True)


if __name__ == "__main__":
    main()
