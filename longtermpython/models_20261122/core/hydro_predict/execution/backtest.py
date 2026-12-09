"""逐起报回测和实况对照，明确区分完整目标、部分实况与资料不足。"""
import pandas as pd
from ..validation.checks import validate_station_input
from ..kernel.bundle import write_json
from ..output.response import safe
from .statistics_policy import InsufficientHistoryError


def prepare_cases(station,text,frame):
    settings=station['backtest']
    starts=pd.date_range(settings['start'],settings['end'],freq=f"{settings['step_months']}MS")
    cases=[]
    for start in starts:
        case={**station,'forecast_start':start.strftime('%Y-%m-%d')}
        case['_save_plots']=settings.get('save_plots',station.get('_save_plots',True))
        try:
            validate_station_input(case,case['forecast_start'],text)
        except InsufficientHistoryError as exc:
            history=frame.loc[frame.time<start]
            case['_case_status']='insufficient_history'
            case['_case_reason']=str(exc)
            case['_statistics_context']={'parameter_policy':'as_of_origin','parameter_source':'unavailable',
                'case_type':'historical_backtest','parameter_observation_count':len(history),
                'parameter_observations_end':history.time.max().strftime('%Y-%m-%d') if len(history) else None,
                'uses_observations_on_or_after_origin':False,'temporary_origin_parameters':False,
                'stored_model_parameters_modified':False,'independent_test':False,'note':str(exc)}
        cases.append(case)
    return cases


def execute_backtest(root,config,station,text,frame,cases,out,task_id,execute_case):
    out.mkdir(parents=True,exist_ok=False)
    responses=[]
    monthly=[]
    rows=[]
    for case in cases:
        child=out/case['forecast_start'][:7]
        payload=execute_case(root,config,case,text,frame,child,task_id)
        evaluation=payload['evaluation']
        full=evaluation['full_horizon_metrics'] or {}
        observed=evaluation['observed_month_metrics'] or {}
        rows.append({'forecast_start':case['forecast_start'],'status':payload['status'],
            'case_type':payload.get('case_type','historical_backtest'),
            'parameter_policy':station['backtest']['parameter_policy'],
            'actual_month_count':evaluation['available_actual_month_count'],'scored_month_count':evaluation['scored_month_count'],
            'MAE':observed.get('mae'),'RMSE':observed.get('rmse'),'observed_mean_relative_error_pct':observed.get('mean_relative_error_pct'),
            'R12_pct':full.get('R12_pct'),'Rmax_pct':full.get('Rmax_pct'),'Rsum_pct':full.get('Rsum_pct'),
            'peak_month_matches':full.get('peak_month_matches'),'overall_pass':full.get('overall_pass'),
            'reason':payload.get('reason','')})
        detail=pd.read_csv(child/'forecast_prediction.csv')
        detail.insert(0,'forecast_start',case['forecast_start'])
        monthly.append(detail)
        responses.append({key:payload[key] for key in ['forecast_start','status','forecasts','evaluation','analog_processes','data_quality','output_dir']})
        if payload.get('reason'): responses[-1]['reason']=payload['reason']
        responses[-1]['case_type']=payload.get('case_type','historical_backtest')
    complete=[p for p in responses if p['evaluation']['complete_12_month_evaluation']]
    passed=sum(p['evaluation']['full_horizon_metrics']['overall_pass'] for p in complete)
    unavailable=sum(p['status']=='insufficient_history' for p in responses)
    result={'schema_version':1,'station_id':station['station_id'],'station_name':station['station_name'],
        'status':'complete','run_mode':'backtest','model_version':station['_metadata']['model_version'],
        'model_type':station['model_type'],'climate_factor_importance':payload['climate_factor_importance'],
        'unit':'m³/s','forecast_horizon_months':12,
        'parameter_policy':station['backtest']['parameter_policy'],'independent_test':False,
        'note':'仅以完整十二个月实况计算业务达标率；部分实况只报告对应月份误差。拟合对照不等同于独立回测。',
        'summary':{'case_count':len(cases),'forecast_available_case_count':len(cases)-unavailable,
            'insufficient_history_case_count':unavailable,'complete_evaluated_case_count':len(complete),
            'partial_evaluated_case_count':sum(0<p['evaluation']['scored_month_count']<12 for p in responses),
            'overall_pass_count':passed,'overall_pass_rate':passed/len(complete) if complete else None},
        'cases':responses,'output_dir':str(out)}
    pd.DataFrame(rows).to_csv(out/'逐起报误差汇总.csv',index=False,encoding='utf-8-sig')
    pd.concat(monthly,ignore_index=True).to_csv(out/'全部起报逐月对照.csv',index=False,encoding='utf-8-sig')
    write_json(out/'forecast_result.json',safe(result))
    write_json(out/'回测汇总.json',safe({k:v for k,v in result.items() if k!='cases'}))
