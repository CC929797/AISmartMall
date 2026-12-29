"""步骤 26。本地和 CI 共用测试入口，普通检查不启动开发配置和供应商评测。"""
import argparse
from collections import Counter
import json
from pathlib import Path
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
ENV = ROOT.parent / "runtime/phase0/baseline.env"
MODULES = [p.parent for p in ROOT.glob("easymall-*/pom.xml")]
REQUIRED = {"WebAuthenticationBoundaryTest", "AdminPasswordProtocolTest",
            "AgentActionControllerTest", "ChatResponseBoundaryTest", "RecentOrderServiceTest"}


def reports():
    # 工作区可能保留之前的 XML，只统计这次写入的报告。
    return {p: p.stat().st_mtime_ns for module in MODULES
            for p in (module / "target/surefire-reports").glob("TEST-*.xml")}


def integration_args():
    if not ENV.is_file():
        raise SystemExit("请先按 README 准备隔离库及 runtime/phase0/baseline.env")
    # 只读检查指定项目，避免误用开发库或在普通测试中自动建库。
    compose = ["docker", "compose", "-p", "easymall-baseline", "--env-file", str(ENV),
               "-f", "compose.baseline.yml"]
    live = subprocess.check_output([*compose, "ps", "--format", "{{.Service}} {{.Health}}"],
                                   cwd=ROOT, text=True).splitlines()
    for name in ("mysql", "redis", "elasticsearch"):
        if name + " healthy" not in live:
            raise SystemExit(f"隔离服务 {name} 未就绪，请检查 docker compose ps")
    switches = ["task.mysql", "order.mysql", "refund.mysql", "ai.mysql",
                "legacy.redis", "ai.mcp.redis", "ai.mcp.business", "search.es"]
    return ["-Dtask.mysql.env-file=" + ENV.as_posix(),
            "-Dai.mysql.env-file=" + ENV.as_posix(), *[f"-D{s}.integration=true" for s in switches]]


def run_integration(cmd, before):
    # Web 与 MCP 不互相依赖。先验证 Web，再用本轮 Surefire 的实际类路径启动 MCP 独立客户端。
    first = subprocess.run([*cmd, "-pl", "easymall-common,easymall-admin,easymall-web",
                            "-Dtest=*IT,!BaselineSmokeIT", "test"], cwd=ROOT)
    if first.returncode:
        return first
    web = ROOT / "easymall-web/target"
    xml = web / "surefire-reports/TEST-com.easymall.component.SearchProjectionEsIT.xml"
    if not xml.exists() or xml.stat().st_mtime_ns == before.get(xml):
        raise SystemExit("缺少本轮 Web 测试报告，不能使用历史类路径")
    cp = ET.parse(xml).find(".//property[@name='surefire.test.class.path']")
    if cp is None or not cp.get("value"):
        raise SystemExit("Web 测试类路径不可用")
    args = web / "mcp-client.args"
    classpath = cp.get("value").replace(chr(92), "/")
    args.write_text(f'-Dfile.encoding=UTF-8 -cp "{classpath}"\n', encoding="utf8")
    return subprocess.run([*cmd, "-pl", "easymall-mcp", "-am", "-Dtest=Mcp*IT",
                           "-Dsurefire.failIfNoSpecifiedTests=false", "-DfailIfNoTests=false",
                           "-Dai.mcp.web.args=" + args.as_posix(), "test"], cwd=ROOT)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--integration", action="store_true", help="仅运行隔离 MySQL/Redis/ES 集成测试")
    parser.add_argument("--maven", default=shutil.which("mvn"))
    parser.add_argument("--maven-repo", type=Path)
    parser.add_argument("--offline", action="store_true")
    opts = parser.parse_args()
    if not opts.maven:
        parser.error("未找到 Maven，请传入 --maven")
    cmd = [opts.maven, "-B", "-ntp", "-Dmaven.test.skip=false", "-DskipTests=false",
           "-Deval17.enabled=false"]
    if opts.maven_repo:
        cmd.append("-Dmaven.repo.local=" + opts.maven_repo.resolve().as_posix())
    if opts.offline:
        cmd.append("-o")
    if opts.integration:
        cmd.extend(integration_args())
    before = reports()
    result = run_integration(cmd, before) if opts.integration else subprocess.run(
        [*cmd, "-DfailIfNoTests=true", "test"], cwd=ROOT)
    executed = set()
    totals = Counter()
    per_module = {}
    for path, stamp in reports().items():
        if before.get(path) == stamp:
            continue
        suite = ET.parse(path).getroot()
        name = suite.get("name").split(".")[-1]
        counts = Counter({k: int(suite.get(k, 0)) for k in ("tests", "failures", "errors", "skipped")})
        counts["passed"] = counts["tests"] - counts["failures"] - counts["errors"] - counts["skipped"]
        if counts["passed"]:
            executed.add(name)
        totals.update(counts)
        per_module.setdefault(path.parents[2].name, Counter()).update(counts)
    required = ({p.stem for m in MODULES for p in (m / "src/test/java").rglob("*IT.java")}
                - {"BaselineSmokeIT"}) if opts.integration else REQUIRED
    missing = sorted(required - executed)
    empty = [m.name for m in MODULES if not per_module.get(m.name, {}).get("passed")]
    report = dict(mode="integration" if opts.integration else "regular", totals=totals,
                  modules=per_module, missing=missing, emptyModules=empty, mavenExit=result.returncode)
    print(json.dumps(report, ensure_ascii=False), flush=True)
    if result.returncode or missing or empty or totals["errors"] or totals["failures"]:
        return 1
    if opts.integration:
        return int(totals["skipped"] > 0)
    return subprocess.run([sys.executable, "-B", "-X", "utf8", "evals/test_phase25.py"], cwd=ROOT).returncode


if __name__ == "__main__":
    sys.exit(main())
