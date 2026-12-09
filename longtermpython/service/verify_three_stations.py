"""Read-only delivery-fixture smoke check. Not a production database integration test."""
import csv
import io
import json
import sys
from pathlib import Path
from longtermpython.service import app

app.CONFIG = Path(sys.argv[1]).resolve()
config = json.loads(app.CONFIG.read_text(encoding='utf-8-sig'))
for station in config['stations']:
    if not station.get('enabled', False):
        continue
    result = app.predict(app.PredictRequest(stationId=station['station_id'],
        forecastStart=config['forecast_start'][:7],
        featureCsv=(app.CONFIG.parent / station['data_path']).read_text(encoding='utf-8-sig')))
    actual = list(csv.DictReader(io.StringIO(result['forecastCsv'])))
    reference = list(csv.DictReader((app.CONFIG.parent / station['output_dir'] / 'forecast_prediction.csv').open(encoding='utf-8-sig')))
    assert len(actual) == len(reference) == 12
    assert [r['forecast_month'] for r in actual] == [r['forecast_month'] for r in reference]
    delta = max(abs(float(a['corrected_forecast']) - float(b['corrected_forecast'])) for a,b in zip(actual, reference))
    print(station['station_id'], 'months=', len(actual), 'max_reference_delta=', delta, flush=True)
