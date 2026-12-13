"""本地核对 iS3 V1.0 契约与业务基线。仅需 Python 3.9+ 标准库，无网络请求。"""
from collections import Counter
from datetime import datetime
from decimal import Decimal
import argparse
import base64
import csv
import hashlib
import io
import json
from pathlib import Path
import re
import sqlite3
import sys
import zipfile
P=Path(__file__).resolve().parent
S=P/'samples'
def read(path): return json.loads(path.read_text(encoding='utf-8-sig'))
def require(value,reason):
    if not value: raise ValueError(reason)
def stamp(s): return datetime.fromisoformat(s)
def test_assets():
    meta=read(S/'assets.json')
    require(len({(x['assetId'],x['version']) for x in meta})==len(meta),'资料版本重复')
    for a in meta:
        data=(S/'files'/a['file']).read_bytes()
        require(len(data)==a['byteSize'] and hashlib.sha256(data).hexdigest()==a['sha256'],a['assetId']+' 文件校验失败')
def test_project_assets(require_official_files=True):
    def check_file(entry):
        path = entry['file']
        official = path in {
            'case-spatial/shatin/ns23/ns23.glb', 'case-spatial/shatin/ns23/ns23.ifc'
        } or re.fullmatch(r'case-guides/is3-(water|bridge|energy)-[0-9a-f]{12}\.zip', path) or (
            re.fullmatch(r'case-guides/is3-(bridge|energy)-inputs-[0-9a-f]{12}\.zip', path)
        )
        return require_official_files or not official or (S/'files'/path).is_file()

    project_assets=read(S/'project-assets.json')
    source_ids={asset['assetId'] for asset in read(S/'assets.json')}
    expected={'PRJ-SHATIN':'ENT-01','PRJ-BRIDGE':'SPAN-01','PRJ-SIPING':None}
    guides={'PRJ-SHATIN':'WATER','PRJ-BRIDGE':'BRIDGE','PRJ-SIPING':'ENERGY'}
    require(project_assets.keys()==expected.keys(),'工程资产清单的项目范围不一致')
    legacy=read(S/'files/display.gltf')
    registered=[]
    for project,object_id in expected.items():
        catalog=project_assets[project]
        sources=catalog['sampleAssetIds']
        require(len(set(sources))==len(sources) and set(sources)<=source_ids-{'DISPLAY'},project+' 样本资产引用无效')
        registered.extend(sources)
        records=catalog['scopedAssets']
        versions={(entry['assetId'],entry['version']):entry for entry in records}
        require(len(records)==len(versions),project+' 空间资产版本重复')
        for entry in records:
            if not check_file(entry):
                continue
            data=(S/'files'/entry['file']).read_bytes()
            require(len(data)==entry['byteSize'] and hashlib.sha256(data).hexdigest()==entry['sha256'],project+' 版本文件摘要不符')
        upgrade=catalog.get('setupUpgrade')
        scoped={entry['assetId']:entry for entry in records if entry['assetId']!='PROJECT-SETUP' or entry['version']=='1'}
        for upgrade in catalog.get('setupUpgrades',[upgrade] if upgrade else []):
            require(scoped['PROJECT-SETUP']['version']==upgrade['from'], project+' 配置迁移顺序错误')
            prior=versions[('PROJECT-SETUP',upgrade['from'])]
            require(prior['sha256']==upgrade['fromSha256'], project+' 旧配置摘要不符')
            scoped['PROJECT-SETUP']=versions[('PROJECT-SETUP',upgrade['to'])]

        geo={'GIS-MAP','GIS-SCENE','GIS-DEM','GIS-WHITE'}
        if project=='PRJ-SHATIN':
            geo|={'GIS-GLOBE','GIS-AERIAL','DUTY-MAP','SHATIN-NS23-GLB','SHATIN-NS23-IFC','SHATIN-NS23-SOURCES','SHATIN-NS23-REPLAY'}
        case=guides[project]
        archive_id='CASE-GUIDE-'+case
        setup_asset=scoped['PROJECT-SETUP']
        raw=(S/'files'/setup_asset['file']).read_bytes()
        require(hashlib.sha256(raw).hexdigest()==setup_asset['sha256'] and len(raw)==setup_asset['byteSize'],project+' 配置摘要不一致')
        setup=json.loads(raw)
        data_refs=[entry['asset'] for entry in setup.get('objectDatasets',[])]
        if sample:=setup.get('registry',{}).get('importSample'):
            data_refs.append(sample)
        geography=setup['geography']
        region=geography.get('region',{})
        regional_refs=[layer['asset'] for layer in region.get('imagery',[])]
        if terrain:=region.get('terrain'):
            regional_refs.append(terrain['asset'])
        require(all((ref['assetId'],ref['version']) in versions for ref in data_refs+regional_refs),
                project+' 对象数据、台账样例或区域地理资料版本缺失')
        required=geo|{archive_id,'PROJECT-SETUP'}|({'DISPLAY'} if object_id else set())
        inputs_id=archive_id+'-INPUTS'
        required.add(inputs_id)
        inputs=scoped[inputs_id]
        require(inputs['mediaType']=='application/zip' and inputs['file']==
                'case-guides/is3-'+case.lower()+'-inputs-'+inputs['sha256'][:12]+'.zip',project+' 资料包版本不匹配')
        if check_file(inputs):
            with zipfile.ZipFile(S/'files'/inputs['file']) as kit:
                field={'WATER':'depth_mm','BRIDGE':'crack_mm','ENERGY':'electricity_wh'}[case]
                history=[n for n in kit.namelist() if '历史' in n and n.endswith('.csv')]
                require(len(history)==(2 if case=='WATER' else 4),project+' 补录表数量错误')
                require(all(Path(n).suffix.lower() in {'.md','.txt','.csv','.asc','.glb','.fbx','.tif','.webp'}
                            for n in kit.namelist()),project+' 资料包包含非业务输入')
                for name in history:
                    rows=csv.reader(io.StringIO(kit.read(name).decode('utf-8-sig')))
                    require(next(rows)==['sampledAt','deviceId','channel','seq',field],name+' 历史模板字段错误')
                    require(all(len(row)==5 and (not row[4] or Decimal(row[4]).is_finite()) for row in rows),
                            name+' 末列须填写数字或留空')
        require(required|{ref['assetId'] for ref in data_refs+regional_refs}==set(scoped),project+' 资产清单与工程配置不符')
        require(setup['schemaVersion']==2 and setup['profile']['caseId']==case.lower() and setup['runs'] and setup['iot']['points'],
                project+' 当前样例修订缺少场景、运行或测点')
        if check_file(scoped[archive_id]):
            test_case_guide(scoped[archive_id],case,geo)
        for gis in geo:
            entry=scoped[gis]
            if not check_file(entry):
                continue
            payload=(S/'files'/entry['file']).read_bytes()
            require(entry['version']=='1' and len(payload)==entry['byteSize'] and
                    hashlib.sha256(payload).hexdigest()==entry['sha256'],project+' GIS 资料摘要不一致')
        scene=read(S/'files'/scoped['GIS-SCENE']['file'])
        grid=scene['grid']
        require(scene['projectId']==project and len(grid['heights'])==grid['cols']*grid['rows'] and
                any(isinstance(height,(int,float)) for height in grid['heights']) and len(scene['footprints'])>0,
                project+' 地形或建筑轮廓与当前项目不一致')
        if project=='PRJ-SHATIN':
            context=read(S/'files'/scoped['GIS-GLOBE']['file'])
            west,south,east,north=context['bounds']
            lon,lat,height=context['buildings']['origin']
            heights=base64.b64decode(context['heightsCm'],validate=True)
            require(context['projectId']==project and context['crs']=='EPSG:4326' and
                    context['verticalDatum']=='HKPD' and west<lon<east and south<lat<north and
                    (lon,lat,height)==(114.1917,22.3819,12) and context['buildings']['count']==715 and
                    len(heights)==2*context['rows']*context['columns'] and context['imagery']['assetId']=='GIS-AERIAL',
                    '沙田地球、航空影像、地貌高程和建筑白模须使用同一工程范围')
            anchor=setup['profile']['surveyedFacility']['anchor']
            terrain_asset=versions[(terrain['asset']['assetId'], terrain['asset']['version'])]
            regional_grid=read(S/'files'/terrain_asset['file'])
            require(anchor['verticalDatum']==context['verticalDatum']==terrain['verticalDatum']==regional_grid['verticalDatum']
                    and regional_grid['crs']=='EPSG:4326'
                    and len(base64.b64decode(regional_grid['heightsM'],validate=True))==2*regional_grid['rows']*regional_grid['columns'],
                    '区域格网与设施锚点须使用已登记的同一高程基准')
        if object_id is None:
            continue
        asset=scoped['DISPLAY']
        file=S/'files'/asset['file']
        data=file.read_bytes()
        require((asset['assetId'],asset['version'],asset['mediaType'])==('DISPLAY','1','model/gltf+json'),project+' 模型版本不一致')
        require(len(data)==asset['byteSize'] and hashlib.sha256(data).hexdigest()==asset['sha256'],project+' 模型摘要不一致')
        model=read(file)
        node=next(entry for entry in legacy['nodes'] if entry['extras']['objectId']==object_id)
        require(model=={**legacy,'nodes':[node],'scenes':[{'nodes':[0]}]},project+' 模型混入外部工程或改变原几何与节点变换')
    require(len(set(registered))==len(registered) and set(registered)==source_ids-{'DISPLAY'},'工程常规样本资产归属不完整或重叠')

def test_case_guide(entry, case, geo):
    package=S/'files'/entry['file']
    digest=hashlib.sha256(package.read_bytes()).hexdigest()
    require(entry['mediaType']=='application/zip' and entry['byteSize']==package.stat().st_size and
            entry['sha256']==digest and re.fullmatch(rf'[1-9][0-9]*-{digest[:12]}',entry['version']),case+' 配置包版本或摘要不一致')
    expected_originals={
        'WATER': {'GIS-DTM-ASC': 'shatin-landsd-dtm-5m.asc'},
        'BRIDGE': {'MODEL-BRIDGE-ORIGINAL':'a3f23d7dff5427b802a298c0659157b561ba5583fcf2d612dfc05dc76e3fe73b',
                   'MODEL-GAUGES':'cb56bfc89ed843a1aaa54ded00d261715da65fdfcbf27cbdedc2f027b640a71a'},
        'ENERGY': {'MODEL-CAMPUS-ORIGINAL':'240fdd8a2222d3de68d9ff587f98695bfbd685b4ccb8998549481fd3a1bcfe1f'},
    }
    with zipfile.ZipFile(package) as outer, zipfile.ZipFile(io.BytesIO(outer.read('02-assets.zip'))) as inner:
        project=json.loads(outer.read('01-project.json'))
        manifest={item['assetId']:item for item in json.loads(inner.read('assets.json'))['assets']}
        original={item['assetId']:item for item in json.loads(outer.read('08-source-inventory.json'))['sources']}
        setup=json.loads(inner.read('project-setup.json'))
        required_originals={'GIS-DEM','GIS-WHITE','GIS-NATIVE-IMAGE','GIS-NATIVE-FOOTPRINTS'}|expected_originals[case].keys()
        require(project['caseId']==case.lower() and geo<=manifest.keys() and required_originals<=original.keys(),
                case+' 配置包缺少匹配的原始模型或空间资料')
        for asset_id, source in original.items():
            file=manifest[asset_id]
            data=inner.read(file['path'])
            require(source['sha256']==file['sha256']==hashlib.sha256(data).hexdigest() and
                    source['byteSize']==len(data),case+' 原始文件校验失败 '+asset_id)
        for asset_id, source_ref in expected_originals[case].items():
            source=original[asset_id]
            require(source_ref in (source['sha256'],source['name']),case+' 原始模型与已知测试资料不一致')
        if setup['schemaVersion']==2:
            declared=setup['geography']
            regional=declared.get('region',{})
            refs=[declared['scene'],declared['image'],*declared.get('sources',[]),
                  *(row['asset'] for row in regional.get('imagery',[]))]
            if globe:=declared.get('globe'):
                refs.append(globe)
            if terrain:=regional.get('terrain'):
                refs.append(terrain['asset'])
            registration=setup['profile']['registration']
            refs.append({'assetId':registration['primaryAssetId'],'version':registration['primaryVersion']})
            if series:=setup['profile']['homePreview'].get('timeSeriesAsset'):
                refs.append(series)
            require(all(ref['assetId'] in manifest and manifest[ref['assetId']]['version']==ref['version'] for ref in refs),
                    case+' 复建包缺少显式配置所用的资产版本')
            require(setup['iot']['gatewayId'] and
                    (case!='WATER' or len(setup['flood']['sourceFrames'])==len(setup['flood']['times']) and setup['flood']['replay']),
                    case+' 复建包缺少采集网关或洪水回放配置')
        if case=='WATER':
            facility=setup['profile']['surveyedFacility']
            mesh=inner.read(manifest[facility['model']['assetId']]['path'])
            metadata=json.loads(inner.read(manifest['SHATIN-NS23-SOURCES']['path']))
            ifc=inner.read(manifest['SHATIN-NS23-IFC']['path'])
            original_facility=metadata['facility']
            anchor=facility['anchor']
            require(all(original_facility[k]==facility[k] for k in ('id','nameZh','nameEn','buttonZh','buttonEn','model','sourceZh','sourceEn'))
                    and all(anchor[k]==original_facility[k] for k in ('longitude','latitude'))
                    and abs(anchor['heightM']-metadata['gridOrigin'][2])<0.001 and anchor['verticalDatum']==metadata['verticalDatum']
                    and facility['id']=='NS23' and mesh[:4]==b'glTF'
                    and b'IFCMAPCONVERSION(' in ifc and b'EPSG:2326' in ifc and
                    sum(metadata['surfaceTriangles'].values())==275 and len(metadata['routeIds'])==2,
                    '沙田独立设施的测绘表面、线或定位缺失')
            ref=facility['replay']
            asset=manifest[ref['assetId']]
            payload=inner.read(asset['path'])
            require(ref=={'assetId':'SHATIN-NS23-REPLAY','version':'1'} and asset['version']==ref['version']
                    and ref['assetId'] not in original and payload==(S/'files/case-spatial/shatin/ns23/replay.json').read_bytes(),
                    '隧道模拟须独立归档并与项目资产一致')
            test_facility_replay(json.loads(payload),facility)
        if case=='ENERGY':
            model=json.loads(inner.read(manifest['MODEL-CAMPUS']['path']))
            require(model['asset']['extras']['sourceSha256']==original['MODEL-CAMPUS-ORIGINAL']['sha256'] and
                    {node['extras']['objectId'] for node in model['nodes']}=={'SPL_088','SPL_092','SPL_093','SPL_094'},
                    case+' 四栋已登记构件须来自原始模型')
def test_facility_replay(data,facility):
    anchor=facility['anchor']
    require(data['schemaVersion']==1 and data['kind']=='scenario-simulation' and data['unit']=='m'
            and data['objectId']==facility['id'] and data['modelRef']==facility['model']
            and data['coordinateSystem']=='facility-local-ENU' and data['verticalDatum']==anchor['verticalDatum']
            and data['referenceHeightM']==anchor['heightM'],'设施模拟绑定或量纲有误')
    areas={z['id']:z['areaM2'] for z in data['zones']}
    require(set(areas)=={'NW','MID','SE'} and abs(sum(areas.values())-215.5729)<.01,'实物边界和三段范围不一致')
    rows=data['frames']
    times=['08:15','08:20','08:25','08:30','08:35','08:40','08:45','08:50','08:55','09:00']
    require([r['time'] for r in rows]==['2026-11-16T'+t+':00+08:00' for t in times],'设施缺失模拟时次')
    volumes=[]
    for r in rows:
        zones=r['zones']
        require([z['zoneId'] for z in zones]==list(areas),'设施分区归属错误')
        for z in zones:
            require(z['depthM']>=0 and z['volumeM3']>=0 and 0<=z['wetAreaM2']<=areas[z['zoneId']]+.001
                    and (len(z['wetRing'])>=3 if z['wetAreaM2'] else z['wetRing']==[]),'设施水面无效')
        stored=sum(z['volumeM3'] for z in zones)
        require(abs(r['inflowM3']-r['drainedM3']-stored)<.0005,'设施模拟水量不守恒')
        volumes.append(round(stored,2))
    require(volumes[0]==0 and max(volumes)==volumes[7]==31.79 and volumes[-1]==19.65
            and len(set(volumes))==len(rows),'设施回放须呈现独立的积水与消退过程')

def schema(spec,sc,value):
    if 'oneOf' in sc:
        matches=0
        for choice in sc['oneOf']:
            try:schema(spec,choice,value);matches+=1
            except ValueError:pass
        require(matches==1,'输入应与一个结构相符');return
    if '$ref' in sc:
        return schema(spec,spec['components']['schemas'][sc['$ref'].split('/')[-1]],value)
    t=sc.get('type'); allowed=t if isinstance(t,list) else [t]
    vt=('null' if value is None else 'boolean' if isinstance(value,bool) else 'integer' if isinstance(value,int) else 'number' if isinstance(value,float) else 'string' if isinstance(value,str) else 'array' if isinstance(value,list) else 'object')
    require(vt in allowed or (vt=='integer' and 'number' in allowed),f'类型 {vt} / {allowed}')
    if 'enum' in sc:require(value in sc['enum'],'枚举 '+str(value))
    if vt=='object':
        props=sc.get('properties',{})
        require(all(k in value for k in sc.get('required',[])),'缺少字段 '+str(sc.get('required')))
        for k,v in value.items():
            if k in props:schema(spec,props[k],v)
            elif isinstance(sc.get('additionalProperties'),dict):schema(spec,sc['additionalProperties'],v)
            else:require(sc.get('additionalProperties',True) is not False,'未知字段 '+k)
    if vt=='array':
        for v in value:schema(spec,sc['items'],v)
    if vt in ('integer','number') and 'minimum' in sc: require(value>=sc['minimum'],'数值超下界')
    if vt=='string':
        require(len(value)>=sc.get('minLength',0),'空标识')
        if 'pattern' in sc:require(re.fullmatch(sc['pattern'],value),'表达式不符')
        if sc.get('format')=='date-time':require(stamp(value).utcoffset() is not None,'缺时区')
def test_apis():
    ops={}
    for name in ('platform','professional'):
        spec=read(P/(name+'.openapi.json')); require(spec['openapi']=='3.1.0','接口版本')
        for route,methods in spec['paths'].items():
            for method,o in methods.items():
                op=o['operationId']; require(op not in ops,'重复操作 '+op); ops[op]=(spec,o)
                require(set(re.findall(r'{(\w+)}',route))=={x['name'] for x in o.get('parameters',[]) if x['in']=='path'},'路径参数 '+route)
                req=o.get('requestBody',{}).get('content',{}).get('application/json')
                if req: schema(spec,req['schema'],req['example'] if 'example' in req else read(S/'requests'/(op+'.json')))
                for rs,r in o['responses'].items():
                    content=r.get('content', {}).get('application/json')
                    if content and 'example' in content: schema(spec,content['schema'],content['example'])
                    if content and '$ref' in content['schema']:require(content['schema']['$ref'].split('/')[-1] in spec['components']['schemas'],'未定义返回类型')
    vd=read(S/'requests/verifyDisplay.json');require('outcome' not in vd,'verifyDisplay不应由客户端自报outcome');
    for f,op in {'previewWithTemplate':'previewImport','previewConflict':'previewImport','secondary-missing':'createRun','secondary-complete':'createRun','bridge':'createRun','recompute':'createRun','receiptWithEvidence':'recordReceipt','saveSceneSuitgp':'saveScene'}.items():
        spec,o=ops[op];schema(spec,o['requestBody']['content']['application/json']['schema'],read(S/'requests'/(f+'.json')))
    platform=ops['getManifest'][0]
    for n in ('example-manifest','manifest-bridge','manifest-interior','manifest-crack','manifest-energy'):
        schema(platform,platform['components']['schemas']['Manifest'],read(S/(n+'.json')))
    return len(ops)
def test_registry(c):
    with (S/'registry.csv').open(encoding='utf-8-sig') as f: rows=list(csv.DictReader(f))
    mapped=read(S/'requests/previewWithTemplate.json')
    fields=c['registryTemplate']['fieldMap']
    require([{'rowNo':r['rowNo'],**{k:r['values'][v] for k,v in fields.items()}} for r in mapped['sourceRows']]==c['cleanRows'],'复制字段模板后与标准入参不同')
    repeats={k for k,v in Counter(x['objectId'] for x in rows).items() if v>1}
    require(repeats=={'PT-01'},'未检出冲突行')
    known={c['root']['objectId'],*(o['objectId'] for o in c['seedObjects'])}
    valid=[]
    for row in c['cleanRows']:
        if row['parentId'] in known:known.add(row['objectId']);valid.append(row['rowNo'])
    require(valid==c['approvedRows'] and 'PT-03' not in known,'依赖检查')
def test_iot(c):
    lines=[json.loads(l) for l in (S/'telemetry.ndjson').read_text().splitlines()]
    state={}; last={}; kinds=[]; factor=Decimal(str(c['bindingTemplate']['factor']))
    binding={(x['deviceId'],x['channel']): x['pointId'] for x in c['bindings']}
    for a in lines:
        channel=(a['deviceId'],a['channel']); require(channel in binding,'测点未绑定')
        key=(*channel,a['sampledAt'],a['seq']); raw=a['payload']['depth_mm']
        if key in state:kinds.append('duplicate' if state[key]==raw else 'conflict'); continue
        state[key]=raw; earlier=channel in last and a['sampledAt']<last[channel]; last[channel]=max(a['sampledAt'],last.get(channel,''))
        kinds.append('missing' if raw is None else 'late' if earlier else 'stored')
    require(kinds==['stored','duplicate','conflict','late','missing','stored'],'报文分流')
    require(Decimal(lines[0]['payload']['depth_mm'])*factor==Decimal('0.120'),'DEV-01单位换算')
    require(lines[5]['deviceId']=='DEV-02' and binding[(lines[5]['deviceId'],lines[5]['channel'])]=='PT-02' and Decimal(lines[5]['payload']['depth_mm'])*factor==Decimal('0.080'),'DEV-02复用模板0.080m换算错误')
def test_water(c):
    from decimal import ROUND_FLOOR
    scene=c['scene'];require(len(scene['view']['eye'])==3 and len(scene['view']['target'])==3 and len(scene['colorRamp'])==len(scene['breaksM'])+1,'相机或色标结构')
    g=c['spatial']; xy=g['xy']; target=c['water']; pix=Decimal(str(g['cellSizeM'])); half=Decimal('0.5')*pix
    def rc_ul(e,n,xul,yul):
        col=int(((Decimal(str(e))-xul)/pix).to_integral_value(rounding=ROUND_FLOOR))+1
        row=int(((yul-Decimal(str(n)))/pix).to_integral_value(rounding=ROUND_FLOOR))+1
        return [row,col]
    # 整幅与分块统一由外包左上角 (xul, yul) 换算行列号（首像元中心须先还原半格 2.5m，严禁把首像元中心当左上角）
    full_xul,full_yul=Decimal(str(g['fullUpperLeftCenter'][0]))-half,Decimal(str(g['fullUpperLeftCenter'][1]))+half
    tile_xul,tile_yul=Decimal(str(g['windowUpperLeftCenter'][0]))-half,Decimal(str(g['windowUpperLeftCenter'][1]))+half
    require(rc_ul(xy[0],xy[1],full_xul,full_yul)==g['rasterRowCol'] and rc_ul(xy[0],xy[1],tile_xul,tile_yul)==g['tileRowCol'],'北入口整幅或分块行列换算错误')
    # 东西向（E=267.5分界）与南北向（N=-292.5分界）跨格边界对断言，防止半格(2.5m)偏移漏检
    ew_ns_cases=[
        (267.6,-295.0,[284,381],[42,18],[Decimal('0.140'),Decimal('0.310')]),
        (267.4,-295.0,[284,380],[42,17],[Decimal('0.144'),Decimal('0.313')]),
        (270.0,-292.6,[284,381],[42,18],[Decimal('0.140'),Decimal('0.310')]),
        (270.0,-292.4,[283,381],[41,18],[Decimal('0.142'),Decimal('0.312')]),
    ]
    for i,t in enumerate(('0815','0830')):
        lines=(S/'files'/('depth-'+t+'.asc')).read_text().splitlines()
        hdr={q.split()[0].lower():Decimal(q.split()[1]) for q in lines[:6]};r,col=g['rasterRowCol']
        nrows,ncols=int(hdr['nrows']),int(hdr['ncols'])
        require(len(lines)-6==nrows and len(lines[6].split())==ncols and hdr['cellsize']==pix,'栅格尺寸或像元边长异常')
        asc_xul,asc_yul=hdr['xllcorner'],hdr['yllcorner']+hdr['nrows']*pix
        require((asc_xul,asc_yul)==(full_xul,full_yul)==(Decimal('-1632.50'),Decimal('1122.50')),'ASC头推导左上角与首像元中心不一致')
        # 1) 保留原北入口 (270,-295) 两帧净水深与外水位越槛断言
        d=Decimal(lines[6+r-1].split()[col-1]); level=d+Decimal(str(target['groundM']))
        require(d==Decimal(str(target['outerDepthM'][i])) and level==Decimal(str(target['outerLevelM'][i])),'入口原值或换算错误')
        require((level>Decimal(str(target['sillM'])))==bool(i),'越槛示例')
        # 2) 校验东西、南北两组跨格边界点（整幅与分块同一左上角规则）
        for be,bn,exp_full,exp_tile,exp_vals in ew_ns_cases:
            fr,fc=rc_ul(be,bn,asc_xul,asc_yul); tr,tc=rc_ul(be,bn,tile_xul,tile_yul)
            require([fr,fc]==exp_full and [tr,tc]==exp_tile,f'跨格点({be},{bn})行列换算偏移: {[fr,fc]}/{[tr,tc]}')
            require(Decimal(lines[6+fr-1].split()[fc-1])==exp_vals[i],f'{t}帧跨格点({be},{bn})取值错误')
        # 3) 坐标级区分 NoData=-9999 掩膜格 (-1630,1120)->(1,1) 与有效干格 0.0m (-1630,-295)->(284,1)
        nr,nc=rc_ul(-1630.0,1120.0,asc_xul,asc_yul); zr,zc=rc_ul(-1630.0,-295.0,asc_xul,asc_yul)
        require([nr,nc]==[1,1] and Decimal(lines[6+nr-1].split()[nc-1])==hdr['nodata_value']==Decimal('-9999'),'NoData掩膜格核验失败')
        require([zr,zc]==[284,1] and Decimal(lines[6+zr-1].split()[zc-1])==Decimal('0'),'0m有效干格核验失败')
    require(target['measuredM']==[.12,None],'采集时间')
def test_bridge(c):
    g=read(S/'files/display.gltf');b=read(S/'files/bridge-values.json');m=read(S/'files/mesh-bridge.json')['nodes'][0]
    require(g['nodes'][m['displayNode']]['extras']['objectId']==b['objectId']==m['objectId'] and b['node']==m['id']==128,'节点到构件')
    blob=base64.b64decode(g['buffers'][0]['uri'].split(',',1)[1]);require(len(blob)==g['buffers'][0]['byteLength'],'模型内置几何')
    require([Decimal(str(d))*1000 for _,d in b['frames']]==[Decimal('2.00'),Decimal('3.20')] and b['positive']=='down','有限元原值')
def test_workflow(c):
    req=lambda n:read(S/'requests'/(n+'.json'))
    need={'BOUND','ROOM'}
    require(need-{a['assetId'] for a in req('secondary-missing')['inputs']}==need,'缺项分支')
    child=req('secondary-complete');require(need=={a['assetId'] for a in child['inputs']} and child['parentRunId']==c['run']['runId'],'下游依赖')
    track=read(S/'files/boundary.json');require(len(track['series'])>2 and all(stamp(a[0])<stamp(b[0]) for a,b in zip(track['series'],track['series'][1:])),'补齐时程')
    interior=read(S/'files/inside-curve.json');require(interior['quantity']=='interiorDepth' and abs(interior['frames'][1][1]-.110)>1e-6,'室内曲线独立')
    replay=req('recompute');require(replay['runId']!=c['run']['runId'] and replay['parentRunId']==c['run']['runId'],'复算关联')
    man=read(S/'example-manifest.json');require(man['taskId']=='W01' and [f['simulationTime'] for f in man['files']]==c['water']['times'],'任务与成果清单')
    p=read(S/'files/plan.json');require(stamp(p['validFrom'])<=stamp(c['demoClock'])<stamp(p['validUntil']),'预案有效期')
    rec=req('recordReceipt');proof=req('receiptWithEvidence');require(rec['stage']=='delivered' and 'evidenceRef' not in rec and proof['evidenceRef']['assetId']=='PROOF','终端回执')
    require(read(S/'files/terminal-proof.json')['target']==c['publication']['target'] and c['publication']['mode']=='sandbox','沙箱终端')
    sync=req('syncSelected')
    require(sync['eventId']==req('bridge')['eventId']=='E-B01' and sync['resultManifest']['spatialRef']=='BRIDGE-ENU', '桥梁同步必须引用本工程事件与坐标基准')
    require([(a['assetId'],a['version']) for a in sync['files']]==[(a['assetId'],a['version']) for a in sync['assetRefs']],'车载清单')
def test_mock_cases():
    # 核对桥梁裂缝监测报警模拟算法（C01=0.14>0.10, C04=0.11>0.10 触发 High 报警）
    ck=read(S/'files/bridge-crack-metrics.json')
    mx=Decimal(str(ck['rule']['maxValue']))
    highs=[x['objectId'] for x in ck['items'] if Decimal(str(x['crackWidth']))>mx and x['alarmStatus']=='High']
    require(highs==['C01','C04'],'桥梁裂缝模拟报警判据异常')
    # 核对建筑能耗监测模拟算法（yearElectricity / buildingArea 分级着色）
    en=read(S/'files/building-energy-metrics.json')
    for x in en['items']:
        ratio=round(x['yearElectricity']/x['buildingArea'],1)
        require(abs(ratio-x['value'])<=0.1,'建筑单位面积能耗核算误差')
        expected_color=('rgb(0,255,0)' if x['value']<85 else 'rgb(0,0,255)' if x['value']<100 else 'rgb(255,0,0)')
        require(x['color']==expected_color,'建筑能耗条件着色不符')
    # 核对 AI Agent 权限边界（dryRun 允许 config_assistant，commitBlueprint 严禁 config_assistant）
    plat=read(P/'platform.openapi.json')
    require('config_assistant' in plat['paths']['/blueprints/dry-run']['post']['x-roles'],'dryRun应开放给config_assistant')
    require('config_assistant' not in plat['paths']['/blueprints/{blueprintId}/commit']['post']['x-roles'],'commitBlueprint严禁开放给config_assistant')
    for route,ms in plat['paths'].items():
        for m,o in ms.items():
            if any(k in o['operationId'] for k in ('commit','publish','approve','revoke','dispatch')):
                require('config_assistant' not in o.get('x-roles',[]),'写库或审批接口越权开放给AI: '+o['operationId'])
def test_sql(c):
    db=sqlite3.connect(':memory:');db.execute('PRAGMA foreign_keys=ON');db.executescript((P/'core.sql').read_text())
    def deny(query,args,reason):
        try:db.execute(query,args)
        except sqlite3.IntegrityError:return
        raise ValueError(reason)
    pid=c['projectId'];db.execute('INSERT INTO project (project_id,name,case_id) VALUES (?,?,?)',(pid,'概念验证','verification'))
    for k in ('AREA-01','FAC-001','ENT-01','PT-01'):db.execute('INSERT INTO facility VALUES (?,?,?,?)',(pid,k,'facility',k))
    db.execute('INSERT INTO object_relation VALUES (?,?,?,?,NULL)',(pid,'ENT-01','FAC-001','2026-01-01'))
    deny('INSERT INTO object_relation VALUES (?,?,?,?,NULL)',(pid,'ENT-01','AREA-01','2026-02-01'),'多重有效归属')
    deny('INSERT INTO object_relation VALUES (?,?,?,?,NULL)',(pid,'PT-01','BAD','2026-02-01'),'缺上级')
    db.execute('INSERT INTO event_record (project_id,event_id,object_id,source_time,summary) VALUES (?,?,?,?,?)',(pid,'E-W01','AREA-01',c['demoClock'],'模拟'))
    db.execute('INSERT INTO service_version VALUES (?,?,?,?,?)',(pid,'A04-M-01','demo.1','fixture','{}'))
    for a in read(S/'assets.json'):
        db.execute('INSERT INTO asset_version (project_id,asset_id,version,media_type,byte_size,sha256,storage_key,scope) VALUES (?,?,?,?,?,?,?,?)',
                   (pid,a['assetId'],a['version'],a['mediaType'],a['byteSize'],a['sha256'],a['file'],'sandbox'))
    db.execute('INSERT INTO business_run (project_id,run_id,event_id,object_id,service_id,service_ver,snapshot_id,snapshot_json,scenario_start,task_id,compute,ingest,display_state) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)',(pid,'R-W01','E-W01','AREA-01','A04-M-01','demo.1','SNAP-W1','{}',c['run']['scenarioStart'],'W01','succeeded','failed','pending'))
    db.execute('UPDATE business_run SET ingest=?,revision=revision+1 WHERE project_id=? AND run_id=? AND revision=0',('ready',pid,'R-W01'))
    require(db.execute('SELECT compute,ingest,task_id FROM business_run').fetchone()==('succeeded','ready','W01'),'补取后的计算状态')
    db.execute('INSERT INTO command_log VALUES (?,?,?,?,?,?,?)',(pid,'user','createRun','W01-v1','hash-A','R-W01','done'))
    deny('INSERT INTO command_log VALUES (?,?,?,?,?,?,?)',(pid,'user','createRun','W01-v1','hash-B','R-W02','done'),'重复请求')
    for r in c['run']['inputs']:db.execute('INSERT INTO run_input VALUES (?,?,?,?)',(pid,'R-W01',r['assetId'],r['version']))
    db.execute('INSERT INTO principal_role VALUES (?,?,?,?)',(pid,'drafter','operator',c['demoClock']))
    deny('INSERT INTO principal_role VALUES (?,?,?,?)',(pid,'bad','unknown_role',c['demoClock']),'非法角色标识')
    db.execute('INSERT INTO project_spatial VALUES (?,?,?,?,?)',(pid,114.1917,22.3819,'DEMO-ENU','{}'))
    db.execute('INSERT INTO meta_dict VALUES (?,?,?,?,?,?,?)',(pid,'mon_water_depth','1','timeseries','入口水深','{}','published'))
    db.execute('INSERT INTO meta_dict VALUES (?,?,?,?,?,?,?)',(pid,'facility_entrance','1','general','通道入口主表','{}','published'))
    db.execute('INSERT INTO model_job VALUES (?,?,?,?,?,?,?,?,?,?)',(pid,'MDL-JOB-01','DISPLAY','1','interactive','gltf','builtin',None,'{}','published'))
    deny('INSERT INTO model_job VALUES (?,?,?,?,?,?,?,?,?,?)',(pid,'MDL-JOB-02','DISPLAY','1','interactive','rvt','suitgp',None,'{}','queued'),'SUITGP模式缺工程号')
    db.execute('INSERT INTO model_job VALUES (?,?,?,?,?,?,?,?,?,?)',(pid,'MDL-JOB-02','DISPLAY','1','interactive','rvt','suitgp','SUITGP-PRJ-DEMO-01','{}','published'))
    db.execute('INSERT INTO iot_product VALUES (?,?,?,?,?,?)',(pid,'PROD-WATER-GAUGE','1','mon_water_depth','1','{}'))
    task=(pid,'IOT-TASK-DEPTH-01')
    db.execute('INSERT INTO iot_task (project_id,task_code,product_id,product_ver,protocol,endpoint_json,state) VALUES (?,?,?,?,?,?,?)',
               (*task,'PROD-WATER-GAUGE','1','mqtt','{}','online'))
    feedback='SELECT listener_generation,listener_status,listener_seen_at FROM iot_task WHERE project_id=? AND task_code=?'
    require(db.execute(feedback,task).fetchone()==(1,None,None),'订阅回执初始状态')
    update_feedback='UPDATE iot_task SET listener_status=?,listener_seen_at=? WHERE project_id=? AND task_code=?'
    db.execute(update_feedback,('online',c['demoClock'],*task))
    require(db.execute(feedback,task).fetchone()==(1,'online',c['demoClock']),'订阅回执可按工程任务回读')
    deny(update_feedback,('unknown',c['demoClock'],*task),'非法订阅回执状态')
    db.execute('INSERT INTO twin_group VALUES (?,?,?,?,?,?,?,?,?,?)',(pid,'TWIN-ENT-GROUP','TPL-FLOOD-ENTRANCE','入口孪生组','DISPLAY','facility_entrance','1','{}','[]','published'))
    db.execute('INSERT INTO service_version VALUES (?,?,?,?,?)',(pid,'ALARM-PY-01','1.0','plugin','{}'))
    db.execute('INSERT INTO principal_role VALUES (?,?,?,?)',(pid,'agent-bot','config_assistant',c['demoClock']))
    db.execute('INSERT INTO twin_blueprint VALUES (?,?,?,?,?,?,?,?,?)',(pid,'BP-01','1','agent-bot','config_assistant','{}','{}',None,'dryRunPassed'))
    deny('INSERT INTO twin_blueprint VALUES (?,?,?,?,?,?,?,?,?)',(pid,'BP-02','1','agent-bot','config_assistant','{}','{}','agent-bot','committed'),'AI助手越权自批蓝图')
    db.execute('INSERT INTO twin_blueprint VALUES (?,?,?,?,?,?,?,?,?)',(pid,'BP-02','1','agent-bot','config_assistant','{}','{}','data-human','committed'))
    db.execute('INSERT INTO algo_registration VALUES (?,?,?,?,?,?,?,?,?)',(pid,'ALGO-BRIDGE-CRACK','mock.1','mock_builtin','tabular_json','twin_metric','snake_case','{}','/mock/pro/v1/algorithms/ALGO-BRIDGE-CRACK/invoke-mock'))
    db.execute('INSERT INTO iot_preview VALUES (?,?,?,?,?,?,?)',(pid,'IOT-P1','hash-iot','{}','[]', 'previewed', c['demoClock']))
    db.execute('INSERT INTO sync_batch VALUES (?,?,?,?,?,?,?)',(pid,'CAR-01','SYNC-01','CAR-R-B01','digest-1','accepted','{}'))
    db.execute('UPDATE business_run SET origin_node=?,sync_batch_id=? WHERE project_id=? AND run_id=?',('CAR-01','SYNC-01',pid,'R-W01'))
    pub=(pid,'PUB-01','1','E-W01','drafter','SIM-DISPLAY-01','display','2026-11-16T01:00:00Z','approver','2026-11-16T00:36:00Z','fixture-hash',None,None,'{}','sandbox','approved')
    deny('INSERT INTO publication VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',(*pub[:8],'drafter',*pub[9:]),'草拟人自审')
    deny('INSERT INTO publication VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',(*pub[:9],None,*pub[10:]),'缺批准时间')
    db.execute('INSERT INTO publication VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',pub)
    db.execute('INSERT INTO publication VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',(pid,'PUB-01','2','E-W01','drafter','SIM-DISPLAY-01','display','2026-11-16T01:00:00Z','approver','2026-11-16T00:36:00Z','fixture-hash','approver','2026-11-16T00:37:00Z','{}','sandbox','revoked'))
    base=(pid,'PUB-01','1','ACK-01','SIM-DISPLAY-01')
    db.execute('INSERT INTO terminal_receipt VALUES (?,?,?,?,?,?,?,?,?)',(*base,'delivered',c['demoClock'],None,None))
    deny('INSERT INTO terminal_receipt VALUES (?,?,?,?,?,?,?,?,?)',(*base[:3],'ACK-02',base[4],'displayed',c['demoClock'],None,None),'缺终端证明')
    db.execute('INSERT INTO terminal_receipt VALUES (?,?,?,?,?,?,?,?,?)',(*base[:3],'ACK-02',base[4],'displayed',c['demoClock'],'PROOF','1'))
    db.execute('INSERT INTO twin_iot_unified_binding VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',(pid,'UNI-BIND-ENT01','fixed','GW-CPP-01','DEV-01','h','PT-01','PROD-WATER-GAUGE','1','suitgp','SUITGP-PRJ-DEMO-01','BIM-ENT-NORTH-01','{}','[]','{}','active'))
    deny('INSERT INTO twin_iot_unified_binding VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',(pid,'UNI-BIND-BAD','fixed','GW-CPP-01','DEV-09','h','PT-01','PROD-WATER-GAUGE','1','suitgp',None,'BIM-ENT-NORTH-01','{}','[]','{}','active'),'SUITGP一体化绑定缺工程号')
    db.execute('INSERT INTO twin_iot_unified_binding VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',(pid,'UNI-BIND-VEH01','vehicle','GW-CAR-01','DEV-CAR-01','disp','PT-01','PROD-WATER-GAUGE','1','builtin',None,'GLTF-SPAN-01','{}','[]','{}','active'))
    require((S/'background-attribution.txt').is_file(),'缺少说明文件');require(not db.execute('PRAGMA foreign_key_check').fetchall(),'外键异常');db.close()

def test_multiparty_and_iot_twin():
    plat=read(P/'platform.openapi.json')
    human = {'project_admin', 'iot_engineer', 'operator', 'authorizer', 'viewer'}
    for name in ('AuthLoginRequest', 'AuthSession', 'AuthTestAccount'):
        actual = plat['components']['schemas'][name]['properties']['role']['enum']
        require(set(actual) == human, '浏览器岗位必须只包含五个人工岗位：'+name)
    for path, method, allowed in (
        ('/observations', 'post', {'adapter'}),
        ('/iot/telemetry-replays', 'post', {'iot_engineer'}),
        ('/iot/tasks', 'post', {'iot_engineer'}),
        ('/publications', 'post', {'operator'}),
        ('/publications/{publicationId}/approve', 'post', {'authorizer'}),
        ('/publications/{publicationId}/dispatch', 'post', {'worker'}),
        ('/publications/{publicationId}/receipts', 'post', {'adapter'}),
    ):
        require(set(plat['paths'][path][method]['x-roles']) == allowed, '操作岗位边界与契约不符：'+path)
    for path, method, name in [('/project-members','get','listProjectMembers'),('/project-members','post','grantProjectMember'),('/project-members/{accountId}','delete','revokeProjectMember')]:
        operation = plat['paths'][path][method]
        require(operation['operationId']==name and set(operation['x-roles'])=={'project_admin'}, '工程成员管理岗位与接口不符 '+name)
    for path, method, op in [('/project-setup','get','getProjectSetup'),('/project-setup/preview','post','previewProjectSetup'),('/project-setup/publications','post','publishProjectSetup')]:
        require(plat['paths'][path][method]['operationId']==op,'缺少工程配置修订操作 '+op)
    expected_auth = {('/auth/login','post'):'authLogin',('/auth/logout','post'):'authLogout',
                     ('/auth/me','get'):'getAuthSession',('/projects','get'):'listProjects'}
    require(all(plat['paths'][route][method]['operationId'] == op for (route,method),op in expected_auth.items()),
            '授权会话和工程列表缺少平台接口')
    for route, name, roles in (
        ('/dictionaries', 'listDictionaryVersions', {'viewer', 'project_admin'}),
        ('/runs', 'listRuns', {'viewer'}),
        ('/models/jobs', 'listModelJobs', {'viewer'}),
        ('/twins/groups', 'listTwinGroups', {'viewer'}),
        ('/scenes', 'listSceneVersions', {'viewer'}),
        ('/results', 'listReadyResults', {'viewer'}),
        ('/iot/tasks', 'listIotTasks', {'iot_engineer', 'project_admin'}),
        ('/iot/templates', 'listIotTemplates', {'viewer', 'iot_engineer', 'project_admin'}),
        ('/iot/twin-bindings', 'getIotTwinWorkspace', {'viewer', 'iot_engineer', 'project_admin'}),
    ):
        operation=plat['paths'][route]['get']
        require(operation['operationId']==name and set(operation['x-roles'])==roles,
                '已登记目录接口的岗位范围：'+route)
    publish_template=plat['paths']['/iot/templates']['post']
    require(publish_template['operationId']=='publishIotTemplate' and set(publish_template['x-roles'])=={'iot_engineer','project_admin'},
            '独立发布换算模板须限定于物联接入岗和数据管理员')
    details = plat['paths']['/publications/{publicationId}/versions/{version}/details']['get']
    require(details['operationId'] == 'getPublicationDetails' and set(details['x-roles']) == {'operator', 'authorizer'},
            '指定版本签发详情必须限制于草拟岗和独立签发岗')
    details_params = read(S/'requests/getPublicationDetails.json')
    require(set(details_params) == {p['name'] for p in details['parameters']}, '详情样例缺少精确版本或签发单编号')
    for param in details['parameters']:
        schema(plat, param['schema'], details_params[param['name']])
    for model in ('Publication','PubState'):
        modes = plat['components']['schemas'][model]['properties']['mode']['enum']
        require(set(modes) == {'sandbox','operational'}, f'{model} 通道枚举不一致')
    unify_op=plat['paths']['/iot/twin-bindings:unify']['post']
    require('config_assistant' not in unify_op['x-roles'],'unifyIotTwinBinding严禁开放给AI直写')
    req_u=read(S/'requests/unifyIotTwinBinding.json')
    ex_u=unify_op['responses']['200']['content']['application/json']['example']
    py_disp=ex_u['pythonDispatchSnakeCase']
    require(py_disp['gateway_id']==req_u['gatewayId'] and py_disp['device_id']==req_u['deviceId'] and py_disp['channel_code']==req_u['channelCode'] and py_disp['point_id']==req_u['pointId'],'C++/Python IoT camelCase->snake_case 映射不一致')
    mcp_ex=plat['paths']['/mcp/manifest']['get']['responses']['200']['content']['application/json']['example']
    parties={s['ownerParty'] for s in mcp_ex['servers']}
    require(parties=={'ours','chengjian','tongyan'},'MCP适配清单未完整覆盖我方、城建与同岩三方能力')
    dc=(P/'docker-compose.poc.yml').read_text(encoding='utf-8')
    require(all(k in dc for k in ('127.0.0.1:28381:8080','is3.ontobase.ai','is3-iot-cpp-gateway','is3-iot-py-service','is3-base-api','SPRING_THREADS_VIRTUAL_ENABLED','UseZGC','SPRING_DATASOURCE_URL','is3-web','stub-data-pg','stub-s3-seaweed','stub-agent-harness','stub-tongyan-algo','DATA_BACKEND_MODE','AGENT_PLATFORM_URL','SUITGP_BASE_URL','IS3_SITE')),'缺少Java 21主栈、三方分工或双态切换容器编排项')
def test_agent_execution_dag():
    require((P/'AGENT_CODING_GUIDE.md').is_file(),'缺少 AGENT_CODING_GUIDE.md')
    dag=read(P/'agent-tasks.json')
    require(dag.get('specVersion')=='V1.0','agent-tasks.json 版本必须为 V1.0')
    steps=dag['steps']
    require([s['stepId'] for s in steps]==[f'Step-{i}' for i in range(14)],'十四步执行计划编号必须严格为 Step-0..Step-13')
    seen=set()
    plat=read(P/'platform.openapi.json'); pro=read(P/'professional.openapi.json')
    plat_ops={o['operationId'] for ms in plat['paths'].values() for o in ms.values()}
    pro_ops={o['operationId'] for ms in pro['paths'].values() for o in ms.values()}
    all_ops=plat_ops|pro_ops
    covered_ops=set()
    for s in steps:
        require(all(d in seen for d in s['dependsOn']),'DAG前置依赖顺序非法或成环: '+s['stepId'])
        seen.add(s['stepId'])
        require(bool(s['gateCommand'].strip()) and len(s['targetPaths'])>0,'步骤缺少目标路径或Gate命令: '+s['stepId'])
        if s['stepId']=='Step-13':
            require('deploy-153.sh' not in s['gateCommand'],'Step-13 自动Gate严禁直接调用远端部署脚本 deploy-153.sh')
            require('stage13A_restrictedTrial' in s.get('manualReleaseStages',{}) and 'stage13B_publicRelease' in s.get('manualReleaseStages',{}),'Step-13 必须显式拆分 13A 受限试部署与 13B 单独审批公网放行')
        for op in s['contractOperations']:
            require(op in all_ops,f'{s["stepId"]} 引用了未知的契约 operationId: {op}')
            covered_ops.add(op)
        for sf in s['sampleFiles']:
            require((P/sf).is_file(),f'{s["stepId"]} 引用了不存在的契约或样本文件: {sf}')
    require(covered_ops==all_ops,f'执行计划未100%覆盖全部平台与专业侧 OpenAPI 操作，遗漏: {all_ops-covered_ops}')
    ui=read(P/'ui-routes-spec.json'); pages=ui['pages']
    require(ui.get('specVersion')=='V1.0','ui-routes-spec.json 版本必须为 V1.0')
    require(len(pages)==28 and [p['pageId'] for p in pages]==[f'P{i:02d}' for i in range(1,29)],'UI路由规格必须严格包含P01..P28共28个独立页面')
    auth = ui['authRoute']
    require(auth['routePath'] == '/login' and auth.get('public') is True and set(auth['boundOperations']) == {'authLogin','getAuthSession'}, '登录路由契约不完整')
    require((P/'services/is3-web'/auth['componentFile']).is_file(), '登录页面缺失')
    designs = ui['magicPathDesignBaseline']
    expected_ids = ['AUTH','SPEC','HOME',*(p['pageId'] for p in pages)]
    require([entry['pageId'] for entry in designs] == expected_ids, 'MagicPath 定稿须覆盖全部 31 项')
    require(ui['magicPathProjectId'] == '476186867658797056'
            and len({x['componentId'] for x in designs}) == len({x['revisionId'] for x in designs}) == 31
            and all(re.fullmatch(r'[0-9]{18}', x[key]) for x in designs for key in ('componentId','revisionId')),
            'MagicPath 项目和定稿编号不完整')
    require([x['routePath'] for x in designs[3:]] == [x['routePath'] for x in pages], 'MagicPath 定稿路由与业务路由不一致')
    r2_designs = {x['pageId']: x['r2InteractionDesign'] for x in designs if 'r2InteractionDesign' in x}
    require(set(r2_designs) == {'P02','P04','P05','P06','P16','P17'}
            and all(d['section'] and d['previewUrl'].startswith('https://designs.magicpath.ai/v1/')
                    and all(re.fullmatch(r'[0-9]{18}', d[k]) for k in ('componentId','revisionId'))
                    for d in r2_designs.values()), 'R2 页面交互须登记 MagicPath 修订与预览')
    r3_designs = {x['pageId']: x['r3InteractionDesign'] for x in designs if 'r3InteractionDesign' in x}
    require(set(r3_designs) == {'P10','P17','P19','P20','P21'}
            and all(d['section'] and d['previewUrl'].startswith('https://designs.magicpath.ai/v1/')
                    and all(re.fullmatch(r'[0-9]{18}', d[k]) for k in ('componentId','revisionId'))
                    for d in r3_designs.values()), 'R3 页面交互须登记 MagicPath 修订与预览')
    r4_designs = {x['pageId']: x['r4InteractionDesign'] for x in designs if 'r4InteractionDesign' in x}
    require(set(r4_designs) == {'P11','P12','P13','P14','P23','P27'}
            and all(d['section'] and d['previewUrl'].startswith('https://designs.magicpath.ai/v1/')
                    and all(re.fullmatch(r'[0-9]{18}', d[k]) for k in ('componentId','revisionId'))
                    for d in r4_designs.values()), 'R4 页面交互须登记 MagicPath 修订与预览')
    require(len({p['routePath'] for p in pages})==28 and len({p['componentFile'] for p in pages})==28,'28个页面routePath与componentFile必须唯一且独立')
    req_page_fields=('allowedRoles','dataSourceMode','contractBoundaryNote','verifiableAction','expectedState','hardwareBoundary')
    for p in pages:
        require(all(op in plat_ops for op in p['boundOperations']),f"{p['pageId']} 浏览器端严禁直接绑定专业侧/mock/pro/v1或未知接口: {set(p['boundOperations'])-plat_ops}")
        require(len(p['boundOperations'])>0 and all(bool(p.get(k)) for k in req_page_fields),f"{p['pageId']} 缺少可测行为、角色或数据来源边界字段")

def test_r3_governance_and_budget():
    dc=(P/'docker-compose.poc.yml').read_text(encoding='utf-8')
    cpus=[Decimal(m) for m in re.findall(r'^\s+cpus:\s*([0-9.]+)\s*$',dc,re.M)]
    mems=[int(m) for m in re.findall(r'^\s+mem_limit:\s*(\d+)m\s*$',dc,re.M)]
    require(len(cpus)==10 and len(mems)==10,f'docker-compose.poc.yml 10个容器必须全部声明 cpus 与 mem_limit，实际 {len(cpus)}/{len(mems)}')
    require(sum(cpus)<=Decimal('3.00') and sum(mems)<=8192,f'固定端容器总配额超出 3.0核/8192MiB 预算: cpus={sum(cpus)}, mem={sum(mems)}m')
    # 核对 P08 规约精确包含 DEV-02 0.080 m 且不含 0.055 笔误
    ui=read(P/'ui-routes-spec.json')
    p08=[p for p in ui['pages'] if p['pageId']=='P08'][0]
    require('0.080 m' in p08['expectedState'] and 'DEV-02' in p08['expectedState'] and '0.055' not in json.dumps(ui,ensure_ascii=False),'P08水尺第6条DEV-02验收值必须精确为0.080 m')
    # 核对 Step-13 预检包含 check-deploy-guardrails.py，且 13B 方法+完整路径白名单/封禁单 100% 匹配 platform.openapi.json 真实路由
    dag=read(P/'agent-tasks.json')
    s13=[s for s in dag['steps'] if s['stepId']=='Step-13'][0]
    require('check-deploy-guardrails.py' in s13['gateCommand'] and 'rollbackIsolationRule' in s13.get('manualReleaseStages',{}),'Step-13 必须纳入 check-deploy-guardrails.py 预检与仅回滚iS3规则')
    gov=dag.get('publicReleaseGovernance13B',{})
    plat=read(P/'platform.openapi.json')
    real_method_paths={f"{m.upper()} /poc/v1{r}" for r,ms in plat['paths'].items() for m in ms.keys()}
    allow_set=set(gov.get('publicAllowlist13B',[]))
    deny_set=set(gov.get('mustDenyPlatformOps13B',[]))
    require(len(allow_set)>0 and allow_set<=real_method_paths,f'13B白名单存在非真实OpenAPI路径: {allow_set-real_method_paths}')
    require(len(deny_set)>0 and deny_set<=real_method_paths,f'13B封禁反向验收单存在非真实OpenAPI路径: {deny_set-real_method_paths}')
    require(allow_set.isdisjoint(deny_set),'13B白名单与必拒名单存在冲突交集')
    reads={path for path in real_method_paths if path.startswith('GET ')}
    lan_only={f"{m.upper()} /poc/v1{r}" for r,ms in plat['paths'].items() for m,op in ms.items()
              if op.get('x-lan-only') is True}
    require((reads-lan_only)<=allow_set and lan_only<=deny_set,'443 公网读范围与内网 API 隔离声明不一致')
    for must_block in ('POST /poc/v1/publications/{publicationId}/dispatch','POST /poc/v1/observations'):
        require(must_block in deny_set and must_block not in allow_set,f'13B 未保留既有公网写操作范围: {must_block}')
    for doc_name in ('README.md','AGENT_CODING_GUIDE.md'):
        txt=(P/doc_name).read_text(encoding='utf-8')
        require('V0.2-R3' in txt,f'{doc_name} 缺少修订号 V0.2-R3')
        for stale in ('Step 0 ～ Step 9','Step-0` 至 `Step-9','（Step-10）','dispatch-simulated','0.055'):
            require(stale not in txt,f'{doc_name} 残留错误路径或旧值: {stale}')

def check_coupling():
    from runpy import run_path
    run_path(str(Path(__file__).resolve().parent/'scripts/check-project-coupling.py'))['check']()

def check_manual():
    from runpy import run_path
    run_path(str(P/'scripts/check-manual.py'))['check']()

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--production', action='store_true', help='在不分发历史外部模型和案例 ZIP 的源码环境核对生产门禁')
    args=parser.parse_args()
    c=read(S/'case.json')
    for name,fn in [
        ('共有代码的工程分支增量检查',check_coupling),
        ('操作手册配图、引用与锚点',check_manual),
        ('版本文件的大小及摘要',test_assets),
        ('工程资产归属、模型摘要与单工程节点',lambda:test_project_assets(not args.production)),
        ('接口引用、参数与示例类型',test_apis),
        ('台账冲突及依赖',lambda:test_registry(c)),
        ('报文重送、乱序、缺测与模板复用',lambda:test_iot(c)),
        ('原栅格、分块定位与入口外水位',lambda:test_water(c)),
        ('节点映射、原模型与位移换算',lambda:test_bridge(c)),
        ('子任务、回放、预案、终端与车载资料',lambda:test_workflow(c)),
        ('三大案例模拟算法与AI蓝图权限边界',test_mock_cases),
        ('数据库约束及补取状态',lambda:test_sql(c)),
        ('Java 21主栈、三方分工、C++/Python物联孪生一体化与双态编排',test_multiparty_and_iot_twin),
        ('AI Agent十四步DAG拓扑、28页可测契约与浏览器BFF隔离',test_agent_execution_dag),
        ('V1.0 契约、8GiB/3核预算与分阶段发布规则',test_r3_governance_and_budget),
    ]:
        ret=fn();print('通过  '+name+(f'（{ret}项操作）' if ret else ''))
if __name__=='__main__':
    try:main()
    except Exception as ex:print('核对失败：'+str(ex), file=sys.stderr);sys.exit(1)
