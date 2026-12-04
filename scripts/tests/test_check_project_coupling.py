import unittest
from pathlib import Path
from runpy import run_path


CHECKER = run_path(str(Path(__file__).resolve().parents[1] / 'check-project-coupling.py'))
source_hits = CHECKER['source_hits']


class ProjectCouplingTest(unittest.TestCase):
    def test_known_runtime_consumer_regressions(self):
        cases = {
            "main.cpp": 'env("IS3_MQTT_TOPIC", "is3/poc/#")',
            "FloodGridPreview.vue": ".marker { left: 63.42%; top: 70.88% }",
            "pointCatalog.ts": "objects.filter(o => o.kind === 'point')",
            "TwinMetricTable.java": 'row.path("crackWidth")',
            "BridgeFemAndRecomputeCompareView.vue": "<button>核对两帧</button>",
            "Quad4kSyncWallView.vue": "<button>北入口</button>",
            "EdgeBoardComputeMonitorView.vue": "const target = state.resultIds?.[0]",
            "RegistryImportWorkbenchView.vue": "templateId ?? 'REG-FACILITY'",
        }
        for name, source in cases.items():
            with self.subTest(name=name):
                self.assertTrue(list(source_hits(source, Path(name).suffix, name)))
                self.assertFalse(list(source_hits(source, Path(name).suffix, "other")))

    def test_flags_retired_label_defaults_and_facility_access(self):
        for source in ("caseId: 'default'", "project?.caseId ?? 'default'", 'body.get("case_id", "default")'):
            with self.subTest(source=source):
                self.assertIn('业务标签缺省占位', [name for name, _ in source_hits(source, '.ts')])
        for source in ('facility.heightHKPD', 'meta["heightHKPD"]', 'heightHKPD: number'):
            with self.subTest(source=source):
                self.assertIn('旧设施基准字段', [name for name, _ in source_hits(source, '.ts')])

    def test_flags_multiline_case_branch_and_preserves_its_context(self):
        hits = list(source_hits("""
if (current.caseId
  ===
  'bridge') {
  showBridge()
}
""", '.ts'))
        self.assertIn(('业务标签或示范工程选择', "if (current.caseId === 'bridge') {"), hits)

    def test_flags_professional_object_dispatch(self):
        hits = list(source_hits("""
if (
    query.object_id
    != "ENT-01"
):
    return []
""", '.py'))
        self.assertIn(('示范业务对象选择', 'query.object_id != "ENT-01"'), hits)

    def test_flags_case_scope_aliased_through_computed(self):
        source = """
const scope = computed(() => project.caseId)
const selected = { detail: scope.value }
if (scope.value === 'bridge') return seededTemplates
const status = ref('bridge')
if (status.value === 'bridge') update()
"""
        self.assertEqual(list(source_hits(source, '.vue')), [
            ('业务标签别名分派', "if (scope.value === 'bridge') return seededTemplates"),
        ])

    def test_comments_and_navigation_names_do_not_trigger_rules(self):
        source = """
// if (projectId === 'PRJ-SHATIN') reset()
/* const scope = { verticalDatum: 'HKPD' } */
function switchProject(projectId: string) { return 'No matching project'; }
return api.json('/poc/v1/project-setup')
"""
        self.assertEqual(list(source_hits(source, '.ts')), [])

    def test_flags_versioned_asset_templates_and_fixed_region(self):
        source = """
const path = `/assets/${assetId}/versions/1/content`
const otherPath = `/assets/${assetId}/versions/${version}/content`
const terrain = { verticalDatum: 'HKPD' }
"""
        hits = list(source_hits(source, '.vue'))
        self.assertEqual([rule for rule, _ in hits], ['资产版本固定取值', '地理与设施基准固定取值'])

    def test_flags_default_product_listener_host_and_fake_gateway_metrics(self):
        source = """
const defaultTaskCode = 'IOT-TASK-DEPTH-01'
host.value = '127.0.0.1'
port.value = 1883
topic.value = `is3/poc/${product.dictionaryCode}`
<strong>128 MiB</strong>
const endpoint = product.endpoint
"""
        hits = list(source_hits(source, '.vue'))
        self.assertEqual([rule for rule, _ in hits].count('试采网关固定取值'), 2)
        self.assertEqual([rule for rule, _ in hits].count('示范产品或监听固定取值'), 2)
        self.assertIn(('示范运行指标文案', '<strong>128 MiB</strong>'), hits)


if __name__ == '__main__':
    unittest.main()
