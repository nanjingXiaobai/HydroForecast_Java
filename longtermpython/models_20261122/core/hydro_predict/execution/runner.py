"""按站读取配置、冻结输入，运行现场预报或历史回测。"""
import argparse
import contextlib
from datetime import datetime
from pathlib import Path
import shutil
import uuid
from threading import RLock

import numpy as np
import pandas as pd
import torch

from ..configuration.config import load_task
from ..kernel.bundle import file_hash, identifier, write_json
from ..validation.sources import read_source_text,parse_input
from ..validation.checks import validate_station_input
from ..output.response import write_response
from ..output.climate_names import load_ocean_names
from ..output.report import write_forecast_outputs
from .forecast import _single_forecast

_RUN_LOCK=RLock()


def execute_case(root,config,station,text,frame,out,task_id):
    out.mkdir(parents=True,exist_ok=False)
    metadata=station['_metadata']
    snapshot=out/'input_snapshot.csv'
    snapshot.write_text(text,encoding='utf-8-sig')
    record={'task_id':task_id,'station_id':station['station_id'],'forecast_start':station['forecast_start'],
        'model_version':metadata['model_version'],'model_type':station['model_type'],
        'run_mode':station.get('run_mode','forecast'),
        'kernel_version':metadata.get('kernel_version',metadata.get('engine_version')),
        'source':station['input'],'input_sha256':file_hash(snapshot),
        'model_sha256':file_hash(station['model_weights']),
        'metadata_sha256':file_hash(Path(station['model_dir'])/'model_metadata.json'),'status':'running'}
    write_json(out/'task.json',record)
    write_json(out/'config_snapshot.json',config)
    try:
        active={**station,'data_path':str(snapshot),'output_dir':str(out)}
        with (out/'run.log').open('w',encoding='utf-8') as log:
            with contextlib.redirect_stdout(log),contextlib.redirect_stderr(log):
                if station.get('_case_status')=='insufficient_history':
                    future=pd.date_range(station['forecast_start'],periods=12,freq='MS')
                    actual=frame.set_index('time').inflow.reindex(future).to_numpy(float)
                    result=pd.DataFrame({'forecast_month':future.strftime('%Y-%m'),'actual_inflow':actual,
                        'informer_forecast':np.nan,'analog_forecast':np.nan,'corrected_raw':np.nan,
                        'seasonal_floor':np.nan,'corrected_forecast':np.nan})
                    write_forecast_outputs(result,pd.DataFrame(),out,active,pd.Timestamp(station['forecast_start']))
                    print(station['_case_reason'])
                else:
                    _single_forecast(root,active,metadata.get('runtime',{'forecast_horizon_months':12}),station['forecast_start'])
        analog_files=list(out.glob('analog_*'))
        if analog_files:
            similar=out/'analogs'; similar.mkdir()
            for path in analog_files: path.rename(similar/path.name)
        for name in ['climate_factor_importance.csv','climate_factor_importance.json']:
            source=Path(station['model_dir'])/name
            if source.exists(): shutil.copy2(source,out/name)
        payload=write_response(out,station,frame)
        write_json(out/'evaluation.json',payload['evaluation'])
        if (out/'case_statistics.json').exists(): record['case_parameters_sha256']=file_hash(out/'case_statistics.json')
        record['status']=station.get('_case_status','complete')
        return payload
    except BaseException as exc:
        record.update(status='failed',error=str(exc))
        raise
    finally:
        write_json(out/'task.json',record)


def run(config_path,station_id=None,output_root=None,task_id=None,check_only=False,run_mode=None):
    with _RUN_LOCK:
        return _run(config_path,station_id,output_root,task_id,check_only,run_mode)


def _run(config_path,station_id=None,output_root=None,task_id=None,check_only=False,run_mode=None):
    root,config,stations=load_task(config_path,station_id,run_mode)
    load_ocean_names()
    runtime=config['runtime']
    if runtime['device']=='cuda' and not torch.cuda.is_available():
        raise ValueError('配置要求 CUDA，但当前环境不可用；可改为 cpu 或 auto')
    torch.set_num_threads(runtime['torch_threads'])
    prepared=[]
    for station in stations:
        text=read_source_text(station)
        if station['run_mode']=='backtest':
            from .backtest import prepare_cases
            frame=parse_input(text)
            cases=prepare_cases(station,text,frame)
        else:
            frame=validate_station_input(station,station['forecast_start'],text)
            cases=None
        prepared.append((station,text,frame,cases))
    if check_only:
        diagnostics=[]
        for station,text,frame,cases in prepared:
            item={'station_id':station['station_id'],'model_type':station['model_type'],
                'model_version':station['_metadata']['model_version'],'forecast_start':station['forecast_start'],
                'model_path':station['model_dir'],'run_mode':station['run_mode'],
                'required_columns':['time',*station['feature_cols']],'input_end':frame.time.max().strftime('%Y-%m'),'status':'ready'}
            if cases is not None:
                item.update(backtest_case_count=len(cases),usable_case_count=sum(c.get('_case_status')!='insufficient_history' for c in cases),
                            insufficient_history_count=sum(c.get('_case_status')=='insufficient_history' for c in cases))
            diagnostics.append(item)
        import json
        print(json.dumps(diagnostics,ensure_ascii=False,indent=2))
        return diagnostics
    task_id=identifier(task_id or runtime.get('task_id') or (datetime.now().strftime('%Y%m%d_%H%M%S')+'_'+uuid.uuid4().hex[:8]))
    destination=Path(output_root if output_root is not None else runtime['output_root'])
    if not destination.is_absolute(): destination=root/destination
    destination=destination.resolve()
    outputs=[]
    for station,text,frame,cases in prepared:
        part='backtest' if cases is not None else station['forecast_start'][:7]
        out=destination/station['station_id']/part/task_id
        if out.exists(): raise FileExistsError(f'任务目录已存在，不能覆盖：{out}')
        outputs.append(out)
    for (station,text,frame,cases),out in zip(prepared,outputs):
        if cases is not None:
            from .backtest import execute_backtest
            execute_backtest(root,config,station,text,frame,cases,out,task_id,execute_case)
        else:
            execute_case(root,config,station,text,frame,out,task_id)
        print(f"{station['station_id']} {station['run_mode']} 完成：{out}",flush=True)
    return outputs


def main():
    parser=argparse.ArgumentParser(description='按各站配置独立预报或历史回测，一次直接输出十二个月')
    parser.add_argument('--config',default=str(Path(__file__).resolve().parents[3]/'forecast_config.json'))
    parser.add_argument('--station',help='仅运行指定且已启用的电站')
    parser.add_argument('--output-root',help='临时覆盖输出根目录')
    parser.add_argument('--task-id',help='唯一任务编号，不覆盖已有任务')
    parser.add_argument('--check-only',action='store_true',help='只校验配置、模型和输入，不执行预报')
    parser.add_argument('--backtest',action='store_true',help='按每站 backtest 设置执行历史回测')
    args=parser.parse_args()
    run(args.config,args.station,args.output_root,args.task_id,args.check_only,'backtest' if args.backtest else None)


if __name__=='__main__': main()
