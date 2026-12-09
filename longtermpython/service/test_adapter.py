import copy
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from fastapi import HTTPException
from longtermpython.service import app


class AdapterTest(unittest.TestCase):
    def test_preserves_algorithm_settings_and_isolates_request(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'common').mkdir()
            (root / 'common/forecast_runner.py').touch()
            (root / 'weights.pth').touch()
            source = {'runtime': {'top_k_analogs': 3, 'seasonal_floor_quantile': .05},
                      'stations': [{'station_id': 'murong', 'enabled': True, 'feature_cols': ['inflow', 'B19'],
                                    'model_weights': 'weights.pth', 'informer_weight': 0,
                                    'informer_weight_by_month': {'10': .3}, 'data_path': 'original.csv'}]}
            before = copy.deepcopy(source)
            req = app.PredictRequest(stationId='murong', forecastStart='2026-10', featureCsv='time,inflow,B19\n2026-09-01,100,1\n')
            with patch.object(app, 'CONFIG', root / 'forecast_config.json'):
                config, runner = app._json_job(source, req, root / 'job1')
                self.assertEqual(before, source)
                self.assertEqual(source['runtime'], config['runtime'])
                self.assertEqual({'10': .3}, config['stations'][0]['informer_weight_by_month'])
                self.assertEqual('2026-10-01', config['forecast_start'])
                self.assertEqual(str(root / 'job1/features.csv'), config['stations'][0]['data_path'])
                self.assertEqual(str(root / 'job1/output'), config['stations'][0]['output_dir'])
                req.featureCsv = 'time,B19,inflow\n2026-09-01,1,100\n'
                with self.assertRaises(HTTPException): app._json_job(source, req, root / 'job2')
                req.stationId = 'missing'
                with self.assertRaises(HTTPException): app._json_job(source, req, root / 'job2')

    def test_legacy_config_health_is_unchanged(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'stations.xml'
            path.write_text('<longTermPython><station id="murong"/></longTermPython>', encoding='utf-8')
            with patch.object(app, 'CONFIG', path):
                self.assertEqual({'status': 'ok', 'stations': ['murong']}, app.health())


if __name__ == '__main__':
    unittest.main()
