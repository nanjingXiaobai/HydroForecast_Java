"""校验现场输入与已训练模型，禁止现场静默重训或读取未来资料。"""
import numpy as np
import pandas as pd
from ..kernel.bundle import validate_training_history
from ..execution.simple_seasonal import observed_before, fit_model, month_start
from .sources import read_source_text, parse_input
from ..execution.statistics_policy import prepare_statistics


def validate_station_input(station, forecast_start, input_text=None):
    frame = parse_input(input_text if input_text is not None else read_source_text(station))
    start = month_start(forecast_start)
    times = pd.DatetimeIndex(frame.time)
    if (not len(times) or times.hasnans or times.has_duplicates
            or not times.equals(pd.date_range(times[0], times[-1], freq='MS'))):
        raise ValueError('输入月份必须连续且无重复')
    history_mask=frame.time < start
    values = frame.loc[history_mask,station['feature_cols']].to_numpy(float)
    flow=frame.inflow.to_numpy(float)
    if (not np.isfinite(values).all() or (values == -999).any()
            or not np.isfinite(flow).all() or (flow <= 0).any()):
        raise ValueError('输入流量或海温缺失、含无效值或流量非正')
    if 'ocean_is_estimated' in frame:
        if not frame.loc[history_mask,'ocean_is_estimated'].astype(str).str.lower().isin(['true','false','1','0','1.0','0.0']).all():
            raise ValueError('ocean_is_estimated 必须明确填写 true/false 或 1/0')
    if station['model_type'] == 'informer_v1':
        observed_before(frame,start)
        if start <= pd.Timestamp(station['_metadata']['train_end_date']):
            raise ValueError('不能把使用未来训练资料的 Informer 用于训练期内起报')
        required = pd.date_range(start-pd.DateOffset(months=12), periods=12, freq='MS')
        if not required.isin(times).all():
            raise ValueError('资料未覆盖起报前连续12个月')
        validate_training_history(frame, station['_metadata'])
    else:
        prepare_statistics(station,frame,start)
    return frame
