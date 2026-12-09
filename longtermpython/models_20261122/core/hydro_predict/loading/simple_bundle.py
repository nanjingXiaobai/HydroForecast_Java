"""统计模型独立加载，不依赖训练端，也不修改原 Informer 内核。"""
from pathlib import Path
import numpy as np
import pandas as pd
from ..kernel.bundle import file_hash, read_json, identifier
from ..execution import simple_seasonal


def load_simple_bundle(directory, station_id, version):
    directory = Path(directory).resolve()
    checks = read_json(directory/'model_integrity.json')
    required = {'model_metadata.json', 'statistics.json', 'climate_factor_importance.csv', 'climate_factor_importance.json'}
    if set(checks) != required or {p.name for p in directory.iterdir()} != required | {'model_integrity.json'}:
        raise ValueError('统计模型包文件集合不完整或含未登记文件')
    for name, expected in checks.items():
        if file_hash(directory/name) != expected:
            raise ValueError(f'统计模型文件校验失败：{name}')
    meta = read_json(directory/'model_metadata.json')
    params = read_json(directory/'statistics.json')
    if meta.get('schema_version') != simple_seasonal.MODEL_SCHEMA or meta.get('engine_version') != simple_seasonal.MODEL_SCHEMA:
        raise ValueError('统计模型格式不兼容')
    if meta.get('engine_sha256') != file_hash(simple_seasonal.__file__):
        raise ValueError('统计模型与配套算法不匹配')
    identifier(meta['station_id']); identifier(meta['model_version'])
    if meta['station_id'] != station_id or meta['model_version'] != version:
        raise ValueError('统计模型所属电站或模型版本不匹配')
    simple_seasonal.forecast_from_model(params, meta['forecast_start'])
    for key in ['observations_start', 'observations_end', 'observed_month_count', 'forecast_horizon_months', 'unit', 'inference_strategy', 'uses_ocean']:
        if meta.get(key) != params[key]:
            raise ValueError(f'模型说明与统计参数不一致：{key}')
    if (meta.get('training_method') != params['method'] or meta.get('feature_cols') != ['inflow']
            or meta.get('analog_status', {}).get('enabled') is not False):
        raise ValueError('统计模型方法或相似过程声明不一致')
    table = pd.read_csv(directory/'climate_factor_importance.csv')
    payload = read_json(directory/'climate_factor_importance.json')
    if (len(table) != 8 or table.code.duplicated().any()
            or not set(table.code).issubset({f'B{i}' for i in range(1, 27)})
            or payload.get('sum_constraint') != 100 or payload.get('index_range') != [0, 100]):
        raise ValueError('海温关联指数格式无效')
    try:
        pd.testing.assert_frame_equal(table, pd.DataFrame(payload['factors'])[table.columns], check_dtype=False,
                                      check_exact=False, rtol=1e-12, atol=1e-12)
    except (AssertionError, KeyError) as exc:
        raise ValueError('海温指数 CSV 与 JSON 不一致') from exc
    raw = table.combined_score.to_numpy(float)
    expected = raw/raw.sum()*100 if raw.sum() > 0 else np.zeros(len(raw))
    if (not np.isfinite(raw).all() or (raw < 0).any() or table.is_model_input.any()
            or not np.allclose(table.importance_index, expected, rtol=1e-12, atol=1e-12)):
        raise ValueError('海温指数归一化或入模标记无效')
    return meta, params
