"""历史起报的临时统计参数与已训练曲线对照；不覆盖模型包。"""
import numpy as np
import pandas as pd
from .simple_seasonal import fit_model, observed_before, month_start


class InsufficientHistoryError(ValueError):
    pass


def prepare_statistics(station, frame, start):
    start=month_start(start)
    trained=station['_parameters']
    reference_start=month_start(trained['observations_end'])+pd.DateOffset(months=1)
    backtest=station.get('run_mode')=='backtest'
    policy=station.get('backtest',{}).get('parameter_policy','as_of_origin') if backtest else (
        'as_of_origin' if start<reference_start else 'trained_fixed')
    if policy=='as_of_origin':
        earlier=frame.loc[frame.time<start]
        count=len(earlier)
        if count==0:
            raise InsufficientHistoryError('起报前没有实测流量，不能生成仅用当时资料的预报')
        history=observed_before(frame,start)
        if trained['method']=='monthly_mean':
            missing=sorted(set(range(1,13))-set(history.time.dt.month))
            if missing:
                raise InsufficientHistoryError(f'起报前只有 {count} 个月资料，历史同月均值缺少自然月 {missing}')
        elif count<6:
            raise InsufficientHistoryError(f'年度周期曲线至少需 6 个月起报前实测，目前只有 {count} 个月')
        active=fit_model(frame,start,trained['method'])
        source='origin_statistics'
        case_type='historical_backtest' if backtest or start<reference_start else 'forecast'
    elif policy=='trained_model_replay':
        active=trained
        source='trained_model'
        case_type='in_sample_comparison' if start<reference_start else 'trained_model_comparison'
    else:
        observed_before(frame,start)
        # 正常未来预报仍沿用固定已训练参数，并核对原训练期；不使用新增流量更新曲线。
        reproduced=fit_model(frame,reference_start,trained['method'])
        for key in ['observations_start','observations_end','observed_month_count','monthly_observation_counts']:
            if reproduced[key]!=trained[key]:
                raise ValueError('输入未完整保留统计模型的原训练期资料')
        if not np.allclose(reproduced['monthly_values'],trained['monthly_values'],rtol=1e-10,atol=1e-9):
            raise ValueError('统计模型训练期历史流量与固定参数不一致')
        active=trained
        source='trained_model'
        case_type='forecast'
    uses_later_data=month_start(active['observations_end'])>=start
    context={'parameter_policy':policy,'parameter_source':source,'case_type':case_type,
        'parameter_observations_start':active['observations_start'],
        'parameter_observations_end':active['observations_end'],'parameter_observation_count':active['observed_month_count'],
        'uses_observations_on_or_after_origin':bool(uses_later_data),
        'independent_test':False,'temporary_origin_parameters':source=='origin_statistics',
        'stored_model_parameters_modified':False,
        'unobserved_calendar_months':[i+1 for i,n in enumerate(active['monthly_observation_counts']) if n==0],
        'note':'按起报前已知资料临时计算原统计方法参数，不使用目标期实况。' if source=='origin_statistics' else (
            '使用含起报后资料的已训练曲线与实况做拟合对照，不能称为独立历史回测。' if uses_later_data else
            '按自然月读取固定已训练季节参数，不吸收现场新增流量。')}
    station['_active_parameters']=active
    station['_statistics_context']=context
    return active
