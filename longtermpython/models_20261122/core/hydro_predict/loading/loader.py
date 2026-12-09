"""将已发布模型包解析为一次预测需要的固定参数。"""
from pathlib import Path
from ..kernel.bundle import identifier, load_bundle, read_json
from .simple_bundle import load_simple_bundle


def resolve_model(root, station):
    sid=station['station_id']
    version=identifier(station['model_version'])
    directory=Path(station.get('model_path',root/'stations'/sid/'models'/version))
    if not directory.is_absolute(): directory=root/directory
    directory=directory.resolve()
    declared=read_json(directory/'model_metadata.json')
    if declared.get('training_mode')=='all_data_short_informer':
        raise ValueError('旧单月递推模型已停用，请选择审核后的统计模型')
    if declared.get('schema_version')=='simple-seasonal-1':
        metadata,params=load_simple_bundle(directory,sid,version)
        return {'station_name':station.get('station_name',metadata['station_name']), 'model_dir':str(directory),
            'model_type':'simple_seasonal','model_weights':str(directory/'statistics.json'),'feature_cols':['inflow'],
            '_metadata':metadata,'_parameters':params}
    metadata=load_bundle(directory,sid)
    if metadata['model_version']!=version:
        raise ValueError('模型目录版本与模型说明不一致')
    return {'station_name':station.get('station_name',metadata['station_name']),'model_weights':str(directory/'informer.pth'),
        'model_dir':str(directory),'model_type':'informer_v1',
        'feature_cols':metadata['feature_cols'],'informer_weight':metadata['informer_weight'],
        'informer_weight_by_month':metadata['informer_weight_by_month'],'_metadata':metadata}
