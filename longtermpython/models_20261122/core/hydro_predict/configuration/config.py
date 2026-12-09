"""每站各自设置起报、模型和现场输入；仅维护一个配置文件。"""
from pathlib import Path
from ..kernel.bundle import identifier, read_json
from ..loading.loader import resolve_model
from ..execution.simple_seasonal import month_start


def load_task(config_path, station_id=None, run_mode=None):
    root = Path(__file__).resolve().parents[3]
    config = read_json(Path(config_path).resolve())
    if config.get('schema_version') not in {1, 2}:
        raise ValueError('预测配置版本无效')
    stations = config.get('stations', [])
    ids = [identifier(s['station_id']) for s in stations]
    if len(ids) != len(set(ids)):
        raise ValueError('电站编号重复')
    for station in stations:
        if type(station.get('enabled')) is not bool:
            raise ValueError('各站 enabled 必须为 true 或 false')
    selected = [s for s in stations if s['enabled'] and (station_id is None or s['station_id'] == station_id)]
    if not selected:
        raise ValueError('指定电站不存在或未启用' if station_id else '没有启用任何电站')
    runtime = {'output_root':'results','device':'cpu','torch_threads':1,'save_plots':True, **config.get('runtime', {})}
    if (runtime['device'] not in {'cpu', 'cuda', 'auto'} or type(runtime['torch_threads']) is not int
            or runtime['torch_threads'] < 1 or type(runtime['save_plots']) is not bool):
        raise ValueError('device、torch_threads 或 save_plots 配置无效')
    if not isinstance(runtime['output_root'], str) or not runtime['output_root'].strip():
        raise ValueError('output_root 必须为非空路径')
    config['runtime'] = runtime
    resolved = []
    for station in selected:
        start_value = station.get('forecast_start', config.get('forecast_start'))
        if start_value is None:
            raise ValueError('每个电站必须配置起报时间')
        start = month_start(start_value)
        if station.get('forecast_horizon_months',12) != 12:
            raise ValueError('已训练模型固定直接输出十二个月，不可改为其他预测长度')
        model = resolve_model(root,station)
        mode=run_mode or station.get('run_mode','forecast')
        if mode not in {'forecast','backtest'}:
            raise ValueError('run_mode 只能为 forecast 或 backtest')
        backtest={'parameter_policy':'as_of_origin','step_months':1,**station.get('backtest',{})}
        if backtest['parameter_policy'] not in {'as_of_origin','trained_model_replay'}:
            raise ValueError('回测 parameter_policy 必须为 as_of_origin 或 trained_model_replay')
        if type(backtest['step_months']) is not int or backtest['step_months']<1:
            raise ValueError('回测 step_months 必须为正整数')
        if 'save_plots' in backtest and type(backtest['save_plots']) is not bool:
            raise ValueError('回测 save_plots 必须为 true 或 false')
        if mode=='backtest':
            first=month_start(backtest.get('start',start_value))
            last=month_start(backtest.get('end',start_value))
            if first>last: raise ValueError('回测开始月份不能晚于结束月份')
            backtest.update(start=first.strftime('%Y-%m-%d'),end=last.strftime('%Y-%m-%d'))
            if model['model_type']=='informer_v1' and backtest['parameter_policy']!='as_of_origin':
                raise ValueError('原Informer只沿用固定权重的原技术路径，不支持统计曲线拟合对照')
        if station.get('parameters_mode', 'trained_fixed') != 'trained_fixed':
            raise ValueError('现场预测仅调用已训练参数，不自动重算模型')
        if 'input' in station:
            source = station['input'].copy()
        elif station.get('ocean_path'):
            source = {'mode':'separate_csv','inflow_path':station.get('data_path'),
                      'ocean_path':station['ocean_path']}
        else:
            source = {'mode':'merged_csv','data_path':station.get('data_path')}
        if source.get('mode') not in {'merged_csv', 'separate_csv'}:
            raise ValueError('输入 mode 必须为 merged_csv 或 separate_csv')
        if (not isinstance(source.get('ocean_columns',{}),dict)
                or any(not isinstance(source.get(key,default),str) or not source.get(key,default).strip()
                       for key,default in [('time_column','time'),('inflow_column','inflow')])
                or source.get('time_column','time') == source.get('inflow_column','inflow')):
            raise ValueError('输入列名或 ocean_columns 映射配置无效')
        if any(not isinstance(value,str) or not value.strip() for value in source.get('ocean_columns',{}).values()):
            raise ValueError('ocean_columns 的现场列名必须为非空字符串')
        for key in ['data_path', 'inflow_path', 'ocean_path']:
            value = source.get(key)
            if value is not None:
                path = Path(value)
                source[key] = str((path if path.is_absolute() else root/path).resolve())
        if not source.get('data_path' if source['mode']=='merged_csv' else 'inflow_path'):
            raise ValueError('电站输入文件路径未配置')
        resolved.append({**station, **model, 'input':source, 'forecast_start':start.strftime('%Y-%m-%d'),
                         'run_mode':mode,'backtest':backtest,
                         'parameters_mode':'trained_fixed','_execution':runtime,'_save_plots':runtime['save_plots']})
    return root, config, resolved
