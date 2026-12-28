import argparse
import hashlib
import json
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

parser = argparse.ArgumentParser()
parser.add_argument("--base")
parser.add_argument("--write-contract", action="store_true")
parser.add_argument("--vulnerabilities", type=Path)
args = parser.parse_args()


def check_ide_configuration():
    configs = [
        config
        for path in Path(".run").glob("*.run.xml")
        for config in ET.parse(path).findall("configuration")
        if config.get("name") == "Order API (IDE)"
    ]
    if len(configs) != 1:
        raise SystemExit("Order API (IDE) 실행 구성을 하나만 유지하세요.")
    config = configs[0]
    module = config.find("module")
    options = {option.get("name"): option.get("value") for option in config.findall("option")}
    if (
        module is None
        or module.get("name") != "spring-hexagonal-order-api.main"
        or options.get("MAIN_CLASS_NAME") != "dev.sandbox.order.OrderApplication"
        or options.get("ALTERNATIVE_JRE_PATH") != "$PROJECT_DIR$/.local/jdk25"
        or options.get("ALTERNATIVE_JRE_PATH_ENABLED") != "true"
        or options.get("WORKING_DIRECTORY", "$PROJECT_DIR$") != "$PROJECT_DIR$"
        or config.find("shortenClasspath[@name='ARGS_FILE']") is None
        or config.find("envs/env[@name='SPRING_PROFILES_ACTIVE'][@value='local']") is None
        or config.find(
            "envs/env[@name='SPRING_CONFIG_ADDITIONAL_LOCATION']"
            "[@value='file:./.local/config/application-local.yml']"
        ) is None
    ):
        raise SystemExit("IntelliJ main 모듈, OrderApplication, JDK 25, local 설정과 인수 파일을 확인하세요.")
    launch = json.loads(Path(".vscode/launch.json").read_text(encoding="utf-8"))
    java = [item for item in launch["configurations"] if item.get("name") == config.get("name")]
    if (
        len(java) != 1
        or java[0].get("mainClass") != options["MAIN_CLASS_NAME"]
        or java[0].get("classPaths") != ["$Runtime"]
        or java[0].get("shortenCommandLine") != "argfile"
        or java[0].get("env") != {e.get("name"): e.get("value") for e in config.findall("envs/env")}
    ):
        raise SystemExit("VS Code의 실행 클래스, 런타임 경로, 프로필과 인수 파일을 확인하세요.")
    print("IntelliJ and VS Code run configurations verified")


def check_findings(report):
    results = json.loads(report.read_text(encoding="utf-8")).get("Results", [])
    packages = {p["Name"] for r in results for p in r.get("Packages", [])}
    if "org.springframework:spring-webmvc" not in packages or "org.postgresql:postgresql" not in packages:
        raise SystemExit("배포 JAR의 의존성 목록이 비어 있거나 불완전합니다.")
    observed = {
        " ".join(v[key] for key in ("PkgName", "InstalledVersion", "VulnerabilityID", "Severity"))
        for result in results for v in result.get("Vulnerabilities", [])
        if v["Severity"] in ("HIGH", "CRITICAL")
    }
    known = set(Path("config/trivy-baseline.txt").read_text().splitlines())
    print(f"Trivy packages={len(packages)} HIGH/CRITICAL={len(observed)}")
    for item in sorted(observed):
        print("known" if item in known else "NEW", item)
    if observed - known:
        raise SystemExit("새로운 높은 위험도의 탐지 항목을 검토하세요.")


def contract():
    document = json.loads(Path("build/openapi.json").read_text(encoding="utf-8"))
    parts = {f"{method} {path}": value for path, methods in document.pop("paths").items()
             for method, value in methods.items()}
    parts.update({f"schema {name}": value for name, value in document["components"].pop("schemas").items()})
    document.pop("servers", None)
    parts["api"] = document
    digests = {}
    for name, value in sorted(parts.items()):
        content = json.dumps(value, sort_keys=True, separators=(",", ":")).encode()
        digests[name] = {"sha256": hashlib.sha256(content).hexdigest()}
    path = Path("config/openapi-contract.json")
    if args.write_contract:
        path.write_bytes((json.dumps(digests, indent=2) + "\n").encode("utf-8"))
        return
    expected = json.loads(path.read_text(encoding="utf-8"))
    changed = sorted(key for key in expected.keys() | digests.keys() if expected.get(key) != digests.get(key))
    if changed:
        raise SystemExit("OpenAPI 변경 확인 필요\n" + "\n".join(changed))
    print(f"OpenAPI verified={len(parts)}")


def git(*command):
    return subprocess.check_output(["git", *command], text=True, encoding="utf-8")


def changed_lines(base):
    root = "src/main/java/"
    if not base or not base.strip("0"):
        return None
    revision = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}").strip()
    diff = git("diff", "--no-ext-diff", "--unified=0", revision, "--", root)
    lines = set()
    for line in diff.splitlines():
        if line.startswith("+++ b/"):
            file = line[6:]
        match = re.match(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@", line)
        if match:
            start = int(match[1])
            lines.update((file, n) for n in range(start, start + int(match[2] or 1)))
    for file in git("ls-files", "--others", "--exclude-standard", root).splitlines():
        if file.endswith(".java"):
            lines.update((file, n) for n, _ in enumerate(Path(file).read_text(encoding="utf-8").splitlines(), 1))
    return lines


def coverage():
    changes = changed_lines(args.base)
    totals = {name: [0, 0, 0, 0] for name in ("all", "core", "changed")}
    report = ET.parse("build/reports/jacoco/test/jacocoTestReport.xml")
    for package in report.findall("package"):
        package_name = package.get("name")
        for source in package.findall("sourcefile"):
            path = "src/main/java/" + package_name + "/" + source.get("name")
            for line in source.findall("line"):
                buckets = ["all"]
                if re.search(r"/(domain|application)(/|$)", package_name):
                    buckets.append("core")
                if changes is None or (path, int(line.get("nr"))) in changes:
                    buckets.append("changed")
                for bucket in buckets:
                    stats = totals[bucket]
                    stats[0] += int(line.get("ci")) > 0
                    stats[1] += 1
                    stats[2] += int(line.get("cb"))
                    stats[3] += int(line.get("cb")) + int(line.get("mb"))
    failed = []
    for name, (minimum_lines, minimum_branches) in {
        "all": (94, 81), "core": (99, 87), "changed": (94, 80)
    }.items():
        hit, total, taken, branches = totals[name]
        print(f"{name} lines={hit}/{total} branches={taken}/{branches}")
        if not total and name != "changed":
            failed.append(name)
        if hit * 100 < minimum_lines * total or taken * 100 < minimum_branches * branches:
            failed.append(name)
    if failed:
        raise SystemExit("커버리지 기준 미달 " + ", ".join(failed))


if args.vulnerabilities:
    check_findings(args.vulnerabilities)
else:
    contract()
    if not args.write_contract:
        check_ide_configuration()
        coverage()
