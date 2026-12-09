"""模型包的固定参数、完整性及内核版本契约。"""
from pathlib import Path
import hashlib
import json
import re

import numpy as np
import pandas as pd
from sklearn.preprocessing import StandardScaler

KERNEL_VERSION = 'v1-structure-1'
SCHEMA_VERSION = 1


def identifier(value):
    value = str(value)
    if not re.fullmatch(r'[A-Za-z0-9_-]+', value):
        raise ValueError(f'编号只能包含英文字母、数字、下划线和短横线：{value}')
    return value


def read_json(path):
    return json.loads(Path(path).read_text(encoding='utf-8-sig'))


def write_json(path, value):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + '\n', encoding='utf-8')


def file_hash(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def kernel_hash():
    digest = hashlib.sha256()
    for path in sorted(Path(__file__).parent.glob('*.py')):
        digest.update(path.name.encode('utf-8'))
        digest.update(path.read_bytes())
    return digest.hexdigest()


def seal_bundle(directory):
    directory = Path(directory)
    files = {p.relative_to(directory).as_posix(): file_hash(p) for p in sorted(directory.rglob('*'))
             if p.is_file() and p.name != 'model_integrity.json'}
    write_json(directory / 'model_integrity.json', files)


def load_bundle(directory, station_id=None):
    directory = Path(directory).resolve()
    checksums = read_json(directory / 'model_integrity.json')
    if not {'informer.pth', 'model_metadata.json'}.issubset(checksums):
        raise ValueError('模型包缺少必要的文件校验信息')
    for name, expected in checksums.items():
        path = (directory / name).resolve()
        if not path.is_relative_to(directory) or not path.is_file() or file_hash(path) != expected:
            raise ValueError(f'模型包文件缺失或校验失败：{name}')
    metadata = read_json(directory / 'model_metadata.json')
    if metadata['schema_version'] != SCHEMA_VERSION or metadata['kernel_version'] != KERNEL_VERSION:
        raise ValueError('模型包格式或推理内核版本不兼容')
    if metadata['kernel_sha256'] != kernel_hash():
        raise ValueError('模型包与当前推理内核代码不匹配，请使用配套发布版本')
    if station_id is not None and metadata['station_id'] != station_id:
        raise ValueError('模型包所属电站与预测任务不一致')
    identifier(metadata['station_id']); identifier(metadata['model_version'])
    features = metadata['feature_cols']
    if not features or features[0] != 'inflow' or len(set(features)) != len(features):
        raise ValueError('模型特征必须唯一且以 inflow 开始')
    runtime = metadata['runtime']
    if metadata.get('training_mode')=='all_data_short_informer':
        if (runtime.get('history_window_months')!=6 or runtime.get('label_window_months')!=6
                or runtime.get('forecast_horizon_months')!=12 or runtime.get('model_prediction_months')!=1):
            raise ValueError('短历史 Informer 仅支持 6 个月输入、逐月递推输出 12 个月')
    elif any(runtime[key] != 12 for key in ('history_window_months','label_window_months','forecast_horizon_months')):
        raise ValueError('当前 V1 仅支持 12 个月输入和 12 个月预测')
    weights = [metadata['informer_weight'], *metadata['informer_weight_by_month'].values()]
    if any(not np.isfinite(w) or not 0 <= w <= 1 for w in weights):
        raise ValueError('融合比例必须在 0 至 1 之间')
    if any(str(m) not in {str(i) for i in range(1,13)} for m in metadata['informer_weight_by_month']):
        raise ValueError('分月融合比例包含无效月份')
    scaler_from_metadata(metadata)
    return metadata


def scaler_from_metadata(metadata):
    values = metadata['scaler']
    size = len(metadata['feature_cols'])
    scaler = StandardScaler()
    scaler.mean_ = np.asarray(values['mean'], dtype=np.float64)
    scaler.scale_ = np.asarray(values['scale'], dtype=np.float64)
    scaler.var_ = np.asarray(values['var'], dtype=np.float64)
    if any(v.shape != (size,) or not np.isfinite(v).all() for v in (scaler.mean_,scaler.scale_,scaler.var_)) or (scaler.scale_ <= 0).any():
        raise ValueError('模型标准化参数无效')
    scaler.n_features_in_ = size
    scaler.n_samples_seen_ = int(values['n_samples_seen'])
    return scaler


def validate_frame(path, features, forecast_start=None, history_window=12):
    frame = pd.read_csv(path)
    missing = [name for name in ['time', *features] if name not in frame]
    if missing:
        raise ValueError(f'输入缺少必需字段：{missing}')
    frame['time'] = pd.to_datetime(frame['time'], errors='raise')
    frame = frame.sort_values('time').reset_index(drop=True)
    times = pd.DatetimeIndex(frame.time)
    if not len(times) or times.hasnans or times.has_duplicates or not times.equals(pd.date_range(times[0],times[-1],freq='MS')):
        raise ValueError('输入月份必须按月初连续且无重复')
    values = frame[features].to_numpy(dtype=float)
    if not np.isfinite(values).all() or (values == -999).any() or (frame.inflow <= 0).any():
        raise ValueError('输入特征缺失、含无效值或流量非正')
    if forecast_start is not None:
        start = pd.Timestamp(forecast_start)
        if pd.isna(start) or start != start.to_period('M').to_timestamp():
            raise ValueError('起报日期必须使用月初日期，例如 2026-10-01')
        required = pd.date_range(start-pd.DateOffset(months=history_window), periods=history_window, freq='MS')
        if not required.isin(times).all():
            raise ValueError(f'资料未完整覆盖起报前连续 {history_window} 个月，请先更新数据')
    return frame


def validate_training_history(frame, metadata):
    history = frame.loc[frame.time <= pd.Timestamp(metadata['train_end_date']), ['time', *metadata['feature_cols']]]
    fingerprint = hashlib.sha256(pd.util.hash_pandas_object(history, index=False).values.tobytes()).hexdigest()
    if fingerprint != metadata['training_history_sha256']:
        raise ValueError('训练期历史数据与模型包不一致，请恢复原资料或重新训练')
