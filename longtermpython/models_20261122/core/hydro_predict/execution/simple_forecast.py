"""按本次固定或起报时点统计参数直接预测，不递推、不覆盖已训练模型。"""
from pathlib import Path
import numpy as np
import pandas as pd
from .simple_seasonal import forecast_from_model, month_start
from ..kernel.bundle import write_json
from ..output.report import write_forecast_outputs


def single_simple_forecast(station, forecast_start):
    params = station.get('_active_parameters',station['_parameters'])
    start = month_start(forecast_start)
    reference_start = month_start(params['observations_end']) + pd.DateOffset(months=1)
    # 先按封包约定校验，后续起报只按自然月读取固定季节值，不重新拟合。
    forecast_from_model(params, reference_start)
    future = pd.date_range(start, periods=12, freq='MS')
    indices = future.month.to_numpy()-1
    values = np.asarray(params['monthly_values'], dtype=float)[indices]
    counts = np.asarray(params['monthly_observation_counts'], dtype=int)[indices]
    frame = pd.read_csv(station['data_path'], parse_dates=['time'])
    actual = frame.set_index('time').inflow.reindex(future).to_numpy(float)
    result = pd.DataFrame({'forecast_month':future.strftime('%Y-%m'), 'actual_inflow':actual,
        'informer_forecast':np.nan, 'upstream_correction':np.zeros(12), 'upstream_corrected_forecast':values,
        'analog_forecast':np.nan, 'corrected_raw':values, 'seasonal_floor':np.nan, 'corrected_forecast':values,
        'historical_same_month_count':counts, 'unobserved_calendar_month':counts == 0})
    write_forecast_outputs(result, pd.DataFrame(), Path(station['output_dir']), station, start)
    write_json(Path(station['output_dir'])/'case_statistics.json',{'parameters':params,
               'context':station.get('_statistics_context',{})})
