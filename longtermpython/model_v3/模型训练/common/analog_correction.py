"""Compatibility import for tests and legacy training-side imports.

The implementation lives in ``模型预测/common/analog_correction.py`` because
Analog is a prediction-time post-processing step.
"""

from __future__ import annotations

import importlib.util
import sys
from pathlib import Path

_IMPLEMENTATION = (
    Path(__file__).resolve().parents[2]
    / "模型预测"
    / "common"
    / "analog_correction.py"
)
_SPEC = importlib.util.spec_from_file_location("prediction_analog_correction", _IMPLEMENTATION)
if _SPEC is None or _SPEC.loader is None:
    raise ImportError(f"无法加载 Analog 实现: {_IMPLEMENTATION}")
_MODULE = importlib.util.module_from_spec(_SPEC)
sys.modules.setdefault("prediction_analog_correction", _MODULE)
_SPEC.loader.exec_module(_MODULE)

for _name in dir(_MODULE):
    if not _name.startswith("_"):
        globals()[_name] = getattr(_MODULE, _name)
