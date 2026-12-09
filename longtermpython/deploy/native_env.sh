#!/bin/bash
# Source from install.sh and start.sh after creating the bundled virtualenv.
# Old glibc has limited late-loaded static TLS slots; preload the two bundled
# OpenMP runtimes before Python imports numpy, sklearn and torch.
site_packages="$deploy_dir/longtermpython/.venv/lib/python3.11/site-packages"
shopt -s nullglob
sklearn_openmp=("$site_packages"/scikit_learn.libs/libgomp*.so*)
torch_openmp=("$site_packages"/torch/lib/libgomp*.so*)
shopt -u nullglob
if [ "${#sklearn_openmp[@]}" -ne 1 ] || [ "${#torch_openmp[@]}" -ne 1 ]; then
  echo 'Bundled scikit-learn or PyTorch OpenMP library is missing/ambiguous.' >&2
  return 1
fi
export LD_PRELOAD="${sklearn_openmp[0]} ${torch_openmp[0]}${LD_PRELOAD:+ $LD_PRELOAD}"
