#!/bin/bash
set -euo pipefail
unset PYTHONHOME PYTHONPATH
deploy_dir="$(cd "$(dirname "$0")" && pwd)"
cd "$deploy_dir"
export LONGTERM_PYTHON_CONFIG="$deploy_dir/conf/longtermpython/stations.xml"
export MPLBACKEND=Agg
export MPLCONFIGDIR="$deploy_dir/cache/matplotlib"
export TMPDIR="$deploy_dir/tmp"
export PYTHONNOUSERSITE=1
export LC_ALL=C.UTF-8
mkdir -p "$MPLCONFIGDIR" "$TMPDIR"
source "$deploy_dir/native_env.sh"
exec "$deploy_dir/longtermpython/.venv/bin/python" -m uvicorn \
  longtermpython.service.app:app --host 127.0.0.1 --port 8099 --workers 1
