#!/bin/bash
set -euo pipefail
unset PYTHONHOME PYTHONPATH
export PYTHONNOUSERSITE=1
bundle_dir="$(cd "$(dirname "$0")" && pwd)"
deploy_dir="${1:?Usage: bash install.sh /absolute/new/deployment/directory}"
case "$deploy_dir" in /*) ;; *) echo 'Deployment directory must be absolute' >&2; exit 1;; esac
if [ -e "$deploy_dir" ]; then
  echo 'Use a new deployment directory; this installer does not overwrite an existing deployment.' >&2
  exit 1
fi
if [ "$(uname -m)" != x86_64 ]; then echo 'This package requires x86_64' >&2; exit 1; fi
cd "$bundle_dir"
sha256sum -c SHA256SUMS
mkdir -p "$deploy_dir/runtime" "$deploy_dir/logs" "$deploy_dir/tmp" "$deploy_dir/cache"
tar -xzf "$bundle_dir"/runtime/*.tar.gz -C "$deploy_dir/runtime"
cp -a "$bundle_dir/payload/." "$deploy_dir/"
runtime_python="$deploy_dir/runtime/python/bin/python3.11"
"$runtime_python" --version
"$runtime_python" -m venv "$deploy_dir/longtermpython/.venv"
env_python="$deploy_dir/longtermpython/.venv/bin/python"
"$env_python" -m pip install --no-index --find-links="$bundle_dir/wheelhouse" -r "$bundle_dir/requirements.txt"
"$env_python" -m pip check
cp "$bundle_dir/start.sh" "$bundle_dir/native_env.sh" "$bundle_dir/check_runtime.py" "$deploy_dir/"
# Make all model paths absolute so Java and Python can run in different working directories.
"$env_python" - "$deploy_dir" <<'PY'
import sys
from pathlib import Path
from xml.etree import ElementTree as ET
root = Path(sys.argv[1])
path = root / 'conf/longtermpython/stations.xml'
doc = ET.parse(path)
for node in [doc.getroot(), *doc.getroot().findall('station')]:
    for key in ('runnerPath', 'featureCsv', 'factorScoresCsv', 'modelWeights'):
        value = node.get(key)
        if value and not Path(value).is_absolute():
            node.set(key, str(root / value))
doc.write(path, encoding='utf-8', xml_declaration=True)
PY
export MPLBACKEND=Agg MPLCONFIGDIR="$deploy_dir/cache" TMPDIR="$deploy_dir/tmp" PYTHONNOUSERSITE=1
source "$deploy_dir/native_env.sh"
"$env_python" "$deploy_dir/check_runtime.py" --model
echo "Installed candidate runtime at $deploy_dir"
echo "Next: bash $deploy_dir/start.sh"
echo "Java option (before -jar): -Dlongtermpython.config=$deploy_dir/conf/longtermpython/stations.xml"
