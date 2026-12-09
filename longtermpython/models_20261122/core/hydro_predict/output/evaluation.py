"""实况与预报误差；不足十二个月时仅计算已有月份误差。"""
import numpy as np


def attach_errors(result):
    result=result.copy()
    actual=result.actual_inflow.to_numpy(float)
    predicted=result.corrected_forecast.to_numpy(float)
    valid=np.isfinite(actual)&np.isfinite(predicted)&(actual>0)
    difference=np.where(valid,predicted-actual,np.nan)
    result['signed_error']=difference
    result['absolute_error']=np.abs(difference)
    result['absolute_relative_error_pct']=np.where(valid,np.abs(difference)/actual*100,np.nan)
    return result


def evaluate_result(result):
    actual=result.actual_inflow.to_numpy(float)
    predicted=result.corrected_forecast.to_numpy(float)
    actual_valid=np.isfinite(actual)&(actual>0)
    valid=actual_valid&np.isfinite(predicted)
    count=int(valid.sum())
    metrics=None
    if count:
        error=predicted[valid]-actual[valid]
        metrics={'mae':float(np.abs(error).mean()),'rmse':float(np.sqrt(np.mean(error**2))),
                 'mean_relative_error_pct':float((np.abs(error)/actual[valid]).mean()*100)}
    full=None
    if len(result)==12 and count==12:
        r12=metrics['mean_relative_error_pct']
        rmax=float(abs(predicted.max()-actual.max())/actual.max()*100)
        rsum=float(abs(predicted.sum()-actual.sum())/actual.sum()*100)
        peak=bool(np.argmax(predicted)==np.argmax(actual))
        below=lambda x,y: bool(x<y and not np.isclose(x,y,rtol=0,atol=1e-12))
        full={'R12_pct':r12,'Rmax_pct':rmax,'Rsum_pct':rsum,'peak_month_matches':peak,
              'actual_peak_month':str(result.forecast_month.iloc[int(np.argmax(actual))]),
              'forecast_peak_month':str(result.forecast_month.iloc[int(np.argmax(predicted))]),
              'overall_pass':below(r12,30) and below(rmax,20) and peak and below(rsum,20)}
    return {'target_month_count':12,'available_actual_month_count':int(actual_valid.sum()),
        'scored_month_count':count,'complete_12_month_evaluation':full is not None,
        'observed_month_metrics':metrics,'full_horizon_metrics':full,
        'note':'四项业务指标按完整十二个月计算。' if full is not None else (
            f'仅有 {int(actual_valid.sum())}/12 个月实况，部分月份误差不能作为完整十二个月达标成绩。'
            if count else '没有有效的实况与预报配对，不计算误差。')}
