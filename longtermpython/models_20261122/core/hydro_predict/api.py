"""供现场后端调用的稳定入口，配置是唯一人工维护的运行设置。"""
from pathlib import Path
from .execution.runner import run
from .kernel.bundle import read_json


def predict(config_path=None, station_id=None, task_id=None):
    config_path = config_path or Path(__file__).resolve().parents[2]/'forecast_config.json'
    outputs = run(config_path, station_id=station_id, task_id=task_id)
    return {'status':'complete','stations':[read_json(path/'forecast_result.json') for path in outputs]}


def check(config_path=None, station_id=None):
    config_path = config_path or Path(__file__).resolve().parents[2]/'forecast_config.json'
    return run(config_path, station_id=station_id, check_only=True)


def backtest(config_path=None,station_id=None,task_id=None):
    config_path=config_path or Path(__file__).resolve().parents[2]/'forecast_config.json'
    outputs=run(config_path,station_id=station_id,task_id=task_id,run_mode='backtest')
    return {'status':'complete','run_mode':'backtest','stations':[read_json(path/'forecast_result.json') for path in outputs]}
