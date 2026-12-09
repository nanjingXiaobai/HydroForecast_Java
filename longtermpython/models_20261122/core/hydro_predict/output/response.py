"""统一的后端、前端 JSON，所有缺测值输出 null。"""
import math
import numpy as np
import pandas as pd
from ..kernel.bundle import read_json, write_json
from .evaluation import evaluate_result
from .climate_names import load_ocean_names


def safe(value):
    if isinstance(value, dict): return {str(k):safe(v) for k,v in value.items()}
    if isinstance(value, (list, tuple)): return [safe(v) for v in value]
    if isinstance(value, (np.bool_, bool)): return bool(value)
    if isinstance(value, (np.integer, int)): return int(value)
    if isinstance(value, (np.floating, float)): return float(value) if math.isfinite(value) else None
    if isinstance(value, pd.Timestamp): return value.strftime('%Y-%m-%d')
    return value


def write_response(out, station, frame):
    meta = station['_metadata']
    result = pd.read_csv(out/'forecast_prediction.csv')
    importance = pd.read_csv(out/'climate_factor_importance.csv')
    names = load_ocean_names()
    importance['name_zh'] = importance.code.map(names)
    if importance.name_zh.isna().any():
        raise ValueError('海温关联指数包含无法识别中文名称的编号')
    importance['is_model_input'] = importance.code.isin([f for f in station['feature_cols'] if f != 'inflow'])
    if len(importance) != 8 or not np.isclose(importance.importance_index.sum(),100):
        raise ValueError('模型包海温关联指数不是八个因子或合计不为100')
    importance.to_csv(out/'climate_factor_importance.csv',index=False,encoding='utf-8-sig')
    detail_path = out/'climate_factor_importance.json'
    if detail_path.exists():
        detail = read_json(detail_path)
        for factor in detail['factors']:
            factor['name_zh'] = names[factor['code']]
        write_json(detail_path,safe(detail))
    if station['model_type']=='informer_v1':
        analog = read_json(out/'analogs/analog_rankings.json')
        analog['enabled'] = True
        method = 'informer_analog_v1'
        trained_end = meta['train_end_date']
    else:
        analog = {'enabled':False,'status':'disabled','reason':'短资料电站暂不开展历史相似过程','processes':[]}
        method = meta['training_method']
        trained_end = meta['observations_end']
    estimate = []
    if 'ocean_is_estimated' in frame:
        flags = frame.ocean_is_estimated.astype(str).str.lower().isin(['true','1','1.0'])
        estimate = frame.loc[flags & (frame.time < pd.Timestamp(station['forecast_start'])), 'time'].dt.strftime('%Y-%m').tolist()
    payload = {'schema_version':1,'station_id':station['station_id'],'station_name':station['station_name'],
        'status':station.get('_case_status','complete'),'model_version':meta['model_version'],'model_type':station['model_type'],
        'run_mode':station.get('run_mode','forecast'),
        'method':method,'forecast_start':station['forecast_start'],
        'forecast_end':str(result.forecast_month.iloc[-1]),'forecast_horizon_months':12,'unit':'m³/s',
        'forecasts':result.to_dict('records'),'analog_processes':analog,
        'climate_factor_importance':{'display_name':'气候因子综合关联指数','source':'trained_model',
            'normalization':'display_score_share_sum_100','sum':float(importance.importance_index.sum()),
            'factors':importance.to_dict('records')},
        'data_quality':{'input_start':frame.time.min().strftime('%Y-%m'),
            'input_end':frame.time.max().strftime('%Y-%m'),'input_month_count':len(frame),
            'estimated_ocean_months_in_current_input':estimate,
            'estimated_ocean_months_used_for_trained_index':meta.get('estimated_ocean_months_in_history',[]),
            'unobserved_calendar_months_in_training':meta.get('unobserved_calendar_months',[]),
            'trained_observations_end':trained_end,'parameters_mode':'trained_fixed',
            'statistical_parameters_updated_on_site':False,'caveat':meta.get('caveat','')},
        'evaluation':evaluate_result(result),'output_dir':str(out)}
    if station['model_type']=='simple_seasonal':
        context=station.get('_statistics_context',{})
        payload['data_quality']['statistics_context']=context
        payload['data_quality']['parameters_mode']=context.get('parameter_policy','trained_fixed')
        payload['data_quality']['parameter_note']=context.get('note','')
        payload['data_quality']['unobserved_calendar_months_in_this_case']=context.get('unobserved_calendar_months',[])
        payload['case_type']=context.get('case_type','forecast')
        payload['forecast_available']=station.get('_case_status')!='insufficient_history'
        if station.get('_case_reason'): payload['reason']=station['_case_reason']
    write_json(out/'forecast_result.json',safe(payload))
    return safe(payload)
