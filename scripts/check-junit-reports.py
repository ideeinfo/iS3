"""发布时检查各测试类已实际执行，包含因缺依赖而整类未运行的情况。"""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def check(module):
    suites = {p.stem for p in (module / "src/test/java").rglob("*Test.java")}
    reports = list((module / "target/surefire-reports").glob("TEST-*.xml"))
    completed = set()
    count = 0
    for file in reports:
        suite = ET.parse(file).getroot()
        name = suite.attrib["name"].split(".")[-1]
        cases = suite.findall("testcase")
        if not cases or len(cases) != int(suite.attrib["tests"]) or any(
            int(suite.attrib.get(key, 0)) for key in ("skipped", "errors", "failures")
        ) or any(suite.find(".//" + key) is not None for key in ("skipped", "error", "failure")):
            raise ValueError(f"{name} 存在未执行或失败的测试")
        completed.add(name)
        count += len(cases)
    if not suites or suites - completed:
        raise ValueError(f"必跑测试类缺失 {sorted(suites - completed)}")
    print(f"发布测试核验通过，{len(completed)} 类，{count} 项，零跳过")


if __name__ == "__main__":
    check(Path(sys.argv[1] if len(sys.argv) > 1 else "services/is3-base-java"))
