"""Local import/native CPU checks. Run with the packaged interpreter, not system Python."""
import argparse
import csv
import io
import platform
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

parser = argparse.ArgumentParser()
parser.add_argument('--model', action='store_true', help='Run the real model using bundled historical sample data (no database writes)')
args = parser.parse_args()

print('interpreter=', sys.executable)
print('python=', platform.python_version(), 'architecture=', platform.machine(), 'libc=', platform.libc_ver())
if sys.version_info[:2] != (3, 11):
    raise SystemExit('This bundle requires its own Python 3.11 interpreter')
import numpy
import pandas
import scipy
import sklearn
import matplotlib
import torch
import fastapi
import uvicorn

for module in (numpy, pandas, scipy, sklearn, matplotlib, torch, fastapi, uvicorn):
    print(module.__name__, getattr(module, '__version__', 'unknown'))
value = torch.ones((4, 4)).matmul(torch.ones((4, 4)))
assert float(value.sum()) == 64
assert abs(float(numpy.linalg.det(numpy.eye(3))) - 1) < 1e-10
print('CPU_NATIVE_IMPORTS_OK; still verify /predict with the actual model on this server.')
if args.model:
    root = Path(__file__).resolve().parent
    if not (root / 'conf/longtermpython/stations.xml').is_file():
        root = Path(__file__).resolve().parents[2]
    sys.path.insert(0, str(root))
    from longtermpython.service.app import PredictRequest, predict
    config = ET.parse(root / 'conf/longtermpython/stations.xml').getroot()
    station = config.find('station')
    source = Path(station.attrib['featureCsv'])
    if not source.is_absolute():
        source = root / source
    frame = pandas.read_csv(source)
    latest = pandas.to_datetime(frame['time']).max()
    start = (latest.to_period('M') + 1).strftime('%Y-%m')
    result = predict(PredictRequest(stationId=station.attrib['id'], forecastStart=start,
                                   featureCsv=source.read_text(encoding='utf-8-sig')))
    rows = list(csv.DictReader(io.StringIO(result['forecastCsv'])))
    if len(rows) != 12:
        raise RuntimeError(f'Expected 12 monthly model results, got {len(rows)}')
    print('REAL_MODEL_SAMPLE_OK', 'station=', station.attrib['id'], 'start=', start,
          'months=', len(rows), 'model=', result['modelVersion'])
    print('Sample-only check; production database and Java end-to-end validation still required.')
