"""Offline runtime and model check; executes all six stations with delivered samples."""
from .six_station_app import CONFIG, PredictRequest, predict
from hydro_predict.configuration.config import load_task
from hydro_predict.validation.sources import read_source_text

def main():
    _, _, stations = load_task(CONFIG)
    for station in stations:
        response = predict(PredictRequest(stationId=station['station_id'],
            forecastStart=station['forecast_start'][:7],featureCsv=read_source_text(station)))
        if len(response['modelResult']['forecasts']) != 12:
            raise RuntimeError('Expected 12 forecast months')
        print('MODEL_OK',station['station_id'],flush=True)
    print('ALL_SIX_MODELS_OK',flush=True)

if __name__=='__main__': main()
