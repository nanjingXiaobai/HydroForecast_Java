"""合并表或径流、海温分表转换为内核输入，保留原始数值文本精度。"""
from io import StringIO
from pathlib import Path
import pandas as pd


def read_source_text(station):
    source = station['input'] if 'input' in station else {'mode':'merged_csv','data_path':station['data_path']}
    mode = source.get('mode', 'merged_csv')
    time_column = source.get('time_column', 'time')
    inflow_column = source.get('inflow_column', 'inflow')
    ocean_names = source.get('ocean_columns', {})
    features = station['feature_cols']

    def read(path):
        if not path or not Path(path).is_file():
            raise FileNotFoundError(f"{station['station_id']} 输入文件不存在：{path}")
        frame = pd.read_csv(path, dtype=str, keep_default_na=False, encoding='utf-8-sig')
        if time_column not in frame:
            raise ValueError(f'输入缺少时间列：{time_column}')
        times = pd.to_datetime(frame[time_column], errors='raise')
        if times.isna().any() or times.duplicated().any() or (times != times.dt.to_period('M').dt.to_timestamp()).any():
            raise ValueError('输入月份必须为月初、无缺失且无重复')
        frame['_month_key'] = times
        return frame.sort_values('_month_key')

    flows = read(source.get('data_path') if mode == 'merged_csv' else source.get('inflow_path'))
    if inflow_column not in flows:
        raise ValueError(f'输入缺少流量列：{inflow_column}')
    canonical = pd.DataFrame({'time':flows['_month_key'].dt.strftime('%Y-%m-%d'), 'inflow':flows[inflow_column]}).reset_index(drop=True)
    ocean_features = [f for f in features if f != 'inflow']
    ocean = flows if mode == 'merged_csv' else (read(source.get('ocean_path')) if ocean_features else None)
    if ocean is not None:
        ocean = ocean.set_index('_month_key').reindex(pd.DatetimeIndex(flows['_month_key']))
        for code in ocean_features:
            column = ocean_names.get(code, code)
            if column not in ocean:
                raise ValueError(f'海温输入缺少模型所需因子：{code}（列名 {column}）')
            canonical[code] = ocean[column].to_numpy()
        if 'ocean_is_estimated' in ocean:
            canonical['ocean_is_estimated'] = ocean['ocean_is_estimated'].to_numpy()
    return canonical.to_csv(index=False)


def parse_input(text):
    return pd.read_csv(StringIO(text), parse_dates=['time'])
