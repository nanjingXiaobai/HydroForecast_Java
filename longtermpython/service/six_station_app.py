"""HTTP adapter for the 2026-11-22 model. Model algorithms remain in the delivered bundle."""
from pathlib import Path
import copy
import csv
import io
import json
import os
import sys
import tempfile
import threading
import uuid

from fastapi import FastAPI, HTTPException
from pydantic import BaseModel, Field

os.environ.setdefault('MPLBACKEND', 'Agg')
ROOT = Path(__file__).resolve().parents[1] / 'models_20261122'
sys.path.insert(0, str(ROOT / 'core'))
from hydro_predict.api import predict as model_predict
from hydro_predict.configuration.config import load_task
from hydro_predict.validation.sources import read_source_text, parse_input

app = FastAPI(title='Six station forecast', docs_url=None, redoc_url=None)
LOCK = threading.RLock()
CONFIG = ROOT / 'forecast_config.json'


class PredictRequest(BaseModel):
    stationId: str = Field(min_length=1, max_length=64)
    forecastStart: str = Field(pattern=r'^\d{4}-(0[1-9]|1[0-2])$')
    featureCsv: str = Field(min_length=10, max_length=5_000_000)
    estimatedOceanMonths: list[str] = Field(default_factory=list)


@app.get('/health')
def health():
    config = json.loads(CONFIG.read_text(encoding='utf-8-sig'))
    return {'status': 'ok', 'adapterVersion': 'six-station-20261201',
            'stations': [s['station_id'] for s in config['stations'] if s['enabled']]}


def prepare(request, station):
    """Use the model's immutable training reference; site data remains authoritative afterwards."""
    import pandas as pd
    source = parse_input(request.featureCsv)
    required = ['time', *station['feature_cols']]
    if list(source.columns) != required:
        raise ValueError('Java输入列与模型特征顺序不一致，应为' + ','.join(required))
    if source.time.duplicated().any():
        raise ValueError('Java输入月份重复')
    start = pd.Timestamp(request.forecastStart + '-01')
    if (source.time >= start).any():
        raise ValueError('模型输入不得包含起报月及之后的数据')
    metadata = station['_metadata']
    cutoff = pd.Timestamp(metadata.get('train_end_date', metadata.get('observations_end')))
    reference = parse_input(read_source_text(station))
    training = reference.loc[(reference.time <= cutoff) & (reference.time < start), required]
    # Historical statistical forecasts still use only records strictly before their origin.
    merged = pd.concat([training, source.loc[source.time > cutoff, required]], ignore_index=True)
    merged = merged.sort_values('time').reset_index(drop=True)
    estimate = set(request.estimatedOceanMonths)
    if len(required) > 2:
        merged['ocean_is_estimated'] = [d.strftime('%Y-%m') in estimate and d > cutoff for d in merged.time]
    warning = ('模型训练期采用本次模型包配套历史资料（截至' + cutoff.strftime('%Y-%m')
               + '）；训练期之后采用后台取数及已标记补值；不改写数据库实测。')
    return merged.to_csv(index=False, date_format='%Y-%m-%d'), [warning]


@app.post('/predict')
def predict(request: PredictRequest):
    try:
        with LOCK, tempfile.TemporaryDirectory(prefix='ltp-six-') as temp:
            work = Path(temp)
            _, config, stations = load_task(CONFIG, request.stationId)
            station = stations[0]
            input_text, warnings = prepare(request, station)
            data = work / 'input.csv'
            data.write_text(input_text, encoding='utf-8')
            chosen = copy.deepcopy(next(s for s in config['stations'] if s['station_id'] == request.stationId))
            chosen.pop('ocean_path', None)
            chosen['input'] = {'mode': 'merged_csv', 'data_path': str(data)}
            chosen['forecast_start'] = request.forecastStart + '-01'
            config['stations'] = [chosen]
            config['runtime'] = {'output_root': str(work / 'results'), 'device': 'cpu', 'torch_threads': 1, 'save_plots': False}
            config_path = work / 'config.json'
            config_path.write_text(json.dumps(config, ensure_ascii=False), encoding='utf-8')
            result = model_predict(config_path, station_id=request.stationId, task_id=uuid.uuid4().hex)['stations'][0]
            output = Path(result.pop('output_dir'))
            def read(name):
                path = output / name
                return path.read_text(encoding='utf-8-sig') if path.is_file() else ''
            # Strip the estimate marker for the legacy Java historic comparison parser.
            rows = list(csv.reader(io.StringIO(input_text)))
            if rows[0][-1] == 'ocean_is_estimated': rows = [r[:-1] for r in rows]
            history = io.StringIO(); csv.writer(history, lineterminator='\n').writerows(rows)
            return {'forecastCsv': read('forecast_prediction.csv'), 'modelVersion': result['model_version'],
                    'similarCsv': read('analogs/analog_similar_periods.csv'),
                    'similarHistoryCsv': read('analogs/analog_similar_history.csv'),
                    'similarFutureCsv': read('analogs/analog_similar_future_inflow.csv'),
                    'inputCsv': history.getvalue(), 'modelResult': result, 'warnings': warnings}
    except (ValueError, KeyError) as exc:
        raise HTTPException(422, str(exc)) from exc
    except Exception as exc:
        raise HTTPException(422, '模型计算失败: ' + str(exc)) from exc
