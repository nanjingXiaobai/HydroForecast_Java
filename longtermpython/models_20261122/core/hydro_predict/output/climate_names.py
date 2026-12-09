"""原始 Word 说明中海温编号的中文名称，仅用于展示。"""
from pathlib import Path
from ..kernel.bundle import read_json


def load_ocean_names():
    path = Path(__file__).resolve().parents[3]/'docs/ocean_factors/ocean_names.json'
    names = read_json(path)['names']
    if (set(names) != {f'B{i}' for i in range(1, 27)}
            or any(not isinstance(name, str) or not name.strip() for name in names.values())):
        raise ValueError('海温指数中文名称表不完整，必须包含 B1 至 B26')
    return names
