"""Identify new case-dependent branches in the shared application and service code."""
from collections import Counter
from pathlib import Path
import json
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
BASELINE = ROOT / 'scripts/project-coupling-baseline.json'
SOURCES = ('services/is3-web/src', 'services/is3-base-java/src/main/java',
           'services/is3-analysis-worker/legacy/app', 'services/iot-py-service', 'services/iot-cpp-gateway/src')
# Seeds and official import adapters register sample assets. They do not select the current project.
SEED_FILES = {'OfficialProjects.java', 'RegistryDemoBootstrap.java', 'OfficialCaseRegistry.java'}
BUSINESS = r"""(?:['"](?:water|bridge|energy|default|PRJ-SHATIN|PRJ-BRIDGE|PRJ-SIPING|TJ-DEMO)['"]|OfficialProjects\.(?:SHATIN|BRIDGE|SIPING))"""
COMPARE = r'(?:===?|!==?|\.equals\(|\bin\s*\[|\.includes\()'
SAMPLE_ID = r"""['"](?:PT-0[12]|ENT-01|BRG-01|R-W01|G-W1|C0[1-4]|SPL_0(?:88|9[234])|RES-(?:W01|B01))['"]"""
SCOPE_FIELD = r'(?:caseId|case_id|projectId|project_id|\bproject\b)'
OBJECT_FIELD = r'(?:objectId|object_id|object_scope|resultId|result_id|gridVersion|pointId|point_id|runId|run_id)'
LINE_OR_WRAP = r'[^;{}]{0,45}'
ASSET_ID = r"""['"](?:GIS-SCENE|GIS-MAP|GIS-GLOBE|GIS-DEM|GIS-WHITE|DISPLAY|BRIDGE-FBX|BRIDGE-CRACK-FBX|BUILDINGS-FBX)['"]"""
RULES = {
    '业务标签或示范工程选择': re.compile(SCOPE_FIELD + LINE_OR_WRAP + COMPARE + r'\s*(?:null\s*\?\s*)?' + BUSINESS
                             + '|' + BUSINESS + r'\s*' + COMPARE + LINE_OR_WRAP + SCOPE_FIELD, re.IGNORECASE),
    '示范业务对象选择': re.compile(OBJECT_FIELD + r'(?:\(\))?\s*' + COMPARE + r'\s*' + SAMPLE_ID
                             + '|' + SAMPLE_ID + r'\s*' + COMPARE + LINE_OR_WRAP + OBJECT_FIELD, re.IGNORECASE),
    '业务标签分派': re.compile(r'(?m)^[ \t]*(?:return\s+)?(?:switch\s*\(|match[ \t]+)\s*[^;{}:\n]{0,72}' + SCOPE_FIELD),
    '示范资产名称与目录表': re.compile(r'\b(?:assetsByCase|spatialAssetFiles|caseMeta)\b\s*(?:[:=(])'
                                  r'|(?:assetId|asset_id)\s*' + COMPARE + r'\s*' + ASSET_ID
                                  + '|' + ASSET_ID + r'\.equals\(\s*(?:\w+\.)?(?:assetId|asset_id)'),
    '资产版本固定取值': re.compile(
        r'\b(?:primaryVersion|sourceVersion|inputVersion|modelVersion|assetVersion|(?:ref|asset|layer|model|part|spec)\.version)\s*\?\?\s*[\'"]1[\'"]'
        r'|\b(?:assetId|asset_id)\s*:\s*' + ASSET_ID + r'\s*,\s*version\s*:\s*[\'"]1[\'"]'
        r'|(?:/assets/|\$\{[^}]{1,70}\}/)\S{0,95}/versions/1/content'),
    '项目时区固定取值': re.compile(r"""(?:\btimeZone\s*:\s*['"]Asia/(?:Shanghai|Hong_Kong)['"]|\?\s*['"]Asia/(?:Shanghai|Hong_Kong)['"]\s*:)"""),
    '地理与设施基准固定取值': re.compile(r"""\b(?:verticalDatum|regionalBasemap|terrainDatum|backgroundDatum)\s*(?::|==?=?|=)\s*['"](?:HKPD|hong-kong|EPSG:2326|DEMO-Z)['"]|(?:[·|]|&middot;)\s*HKPD\b"""),
    '试采网关固定取值': re.compile(r"""(?:['"]GW-CPP-01['"]|\b(?:host|broker)\s*(?:\.value)?\s*[:=]\s*(?:ref\(\s*)?['"]127\.0\.0\.1['"]|\bport\s*\.value\s*=\s*1883\b)"""),
    '示范产品或监听固定取值': re.compile(r"""['"](?:PROD-WATER-GAUGE|IOT-TASK-DEPTH-01)['"]|is3/poc/\$\{[^}]+\}"""),
    '示范运行指标文案': re.compile(r"""<(?:strong|small|span)\b[^>]*>\s*(?:128 MiB|RING_BUFFER_MB · GW-CPP-01)\b"""),
    '业务标签缺省占位': re.compile(r"""\b(?:caseId|case_id)\b['"]?\s*(?::|=|\?\?|\|\||,|or\b)\s*['"]default['"]""", re.IGNORECASE),
    '旧设施基准字段': re.compile(r'\bheightHKPD\b'),
}

# These checks are scoped to runtime consumers. Seed data and protocol enumerations remain valid.
CONSUMER_RULES = (
    ({"main.cpp", "mqtt_listeners.hpp"}, "网关订阅固定前缀", r"""["']is3/poc/#["']"""),
    ({"FloodGridPreview.vue"}, "栅格测点固定屏幕坐标", r"""(?:left|top)\s*:\s*(?:63\.42|70\.88)%"""),
    ({"pointCatalog.ts", "TwinIotUnifiedStudioView.vue", "RealtimeSignalAndSpectrumLabView.vue", "TwinIotUnifyService.java"},
     "测点目录只识别单一类别", r"""\bkind\s*===?\s*['"](?:monitor_point|point)['"]|['"]point['"]\.equals\(\w+\.kind\(\)"""),
    ({"AnalysisResultStore.java","TwinMetricTable.java"}, "对象指标指定示例字段", r"""(?:path|get|has)\(\s*["']crackWidth["']"""),
    ({"BridgeFemAndRecomputeCompareView.vue"}, "复算说明固定帧数", r"""两帧|two frames"""),
    ({"MultiHazardTwinCockpitView.vue","Quad4kSyncWallView.vue"}, "场景固定地点或时刻", r"""沙田区域|北入口|08:15 原始基准"""),
    ({"EdgeBoardComputeMonitorView.vue"}, "算力页面默认首项成果", r"""(?:resultIds|result_ids)\s*(?:\?\.)?\[0\]"""),
    ({"RegistryImportWorkbenchView.vue"}, "台账模板固定编号", r"""['"]REG-FACILITY['"]"""),
)

JS_TOKEN = re.compile(r"""'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|`(?:\\.|[^`\\])*`|(?P<comment>/\*.*?\*/|//[^\n]*|<!--.*?-->)""", re.DOTALL)
PY_TOKEN = re.compile(r"""'''[\s\S]*?'''|"{3}[\s\S]*?"{3}|'(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|(?P<comment>\#[^\n]*)""")
SCOPE_ALIAS = re.compile(r'\b(?:const|let)\s+([A-Za-z_]\w*)\s*=\s*(?:computed\(\s*\(\s*\)\s*=>\s*)?'
                         r'[\w.]+\??\.(?:caseId|projectId)\b')


def source_hits(source, suffix, filename=None):
    tokens = PY_TOKEN if suffix == '.py' else JS_TOKEN
    source = tokens.sub(lambda match: re.sub(r'[^\n]', ' ', match.group()) if match.group('comment') else match.group(), source)
    rules = list(RULES.items())
    rules.extend((rule, re.compile(pattern, re.IGNORECASE)) for files, rule, pattern in CONSUMER_RULES if filename in files)
    if suffix in {'.ts', '.vue'}:
        for alias in sorted(set(SCOPE_ALIAS.findall(source))):
            value = r'\b' + re.escape(alias) + r'(?:\.value)?'
            rules.append(('业务标签别名分派', re.compile(value + r'\s*' + COMPARE + r'\s*' + BUSINESS)))
    for name, pattern in rules:
        ranges = set()
        for match in pattern.finditer(source):
            start = source.rfind('\n', 0, match.start()) + 1
            end = source.find('\n', match.end())
            end = len(source) if end < 0 else end
            if (start, end) in ranges:
                continue
            ranges.add((start, end))
            yield name, ' '.join(source[start:end].split())


def inventory():
    matches = Counter()
    for relative in ('scripts/preview-project-setup-upgrade.py', 'scripts/shatin-subway/simulate.py', 'verify.py'):
        pattern = RULES['旧设施基准字段']
        for line in (ROOT / relative).read_text(encoding='utf-8').splitlines():
            if pattern.search(line):
                matches[(relative, '旧设施基准字段', line.strip())] += 1
    for root in SOURCES:
        for path in (ROOT / root).rglob('*'):
            if path.suffix not in {'.vue', '.ts', '.java', '.py', '.cpp', '.h', '.hpp'} or path.name in SEED_FILES:
                continue
            if set(path.relative_to(ROOT / root).parts) & {'generated','node_modules','dist','test','tests','build','target','.venv'}:
                continue
            for name, source in source_hits(path.read_text(encoding='utf-8'), path.suffix, path.name):
                matches[(str(path.relative_to(ROOT)), name, source)] += 1
    return matches

def check():
    current = inventory()
    rows = json.loads(BASELINE.read_text(encoding='utf-8'))
    for row in rows:
        if not all(row.get(field) for field in ('scope', 'basis', 'exit')):
            raise ValueError('已审查项缺少使用范围、依据或退出条件 ' + row['file'])
    reviewed = Counter({(row['file'], row['rule'], row['source']): row['count'] for row in rows})
    new = current - reviewed
    if new:
        raise ValueError('发现待审的工程专用分支\n' + '\n'.join(f'{file} · {rule} · {line}' for file,rule,line in new))
    stale = reviewed - current
    if stale:
        raise ValueError('复核清单含已移除项\n' + '\n'.join(f'{file} · {rule} · {line}' for file,rule,line in stale))
    return sum(current.values())

if __name__ == '__main__':
    if sys.argv[1:] == ['--inventory']:
        print(json.dumps([{'file': file, 'rule': rule, 'source': line, 'count': count}
                          for (file, rule, line), count in sorted(inventory().items())], ensure_ascii=False, indent=2))
        sys.exit(0)
    try: print(f'已有记录的工程专用分支 {check()} 处，新增 0 处')
    except ValueError as error: sys.exit(str(error))
