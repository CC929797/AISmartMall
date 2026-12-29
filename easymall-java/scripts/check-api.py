"""静态核对两个前端 Api.js 的路径与本项目 Spring MVC 控制器，不访问运行中的服务。"""
import argparse
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
MAPPING = re.compile(r'^\s*@(?:Get|Post|Put|Delete|Patch|Request)Mapping\(\s*(?:(?:value|path)\s*=\s*)?"([^"]+)"', re.M)
DECLARATION = re.compile(r'^\s*(\w+)\s*:\s*(?:\([^)]*\)\s*=>\s*)?["`\'](/[^"`\']+)["`\']', re.M)


def normalize(path):
    path = path.split("?", 1)[0].removeprefix("/api/")
    return "/" + re.sub(r"\$?\{[^}]+\}", "{}", path.strip("/"))


def check(front, side):
    source = front / ("easymall-front-" + side) / "src"
    folder = ROOT / ("easymall-" + side) / "src/main/java/com/easymall/controller"
    routes = set()
    for controller in folder.glob("*Controller.java"):
        mappings = MAPPING.findall(controller.read_text(encoding="utf8"))
        if mappings:
            routes.update(normalize(mappings[0] + "/" + sub.strip("/")) for sub in mappings[1:])
    api = (source / "utils/Api.js").read_text(encoding="utf8")
    endpoints = dict(DECLARATION.findall(api))
    if not endpoints or not routes:
        raise ValueError("没有找到 API 声明或控制器，请检查项目路径")
    code = "\n".join(p.read_text(encoding="utf8") for p in source.rglob("*") if p.suffix in {".vue", ".js"})
    uses = set(re.findall(r"\bApi\.(\w+)", code)) - {"js"}
    missing = []
    for key, path in endpoints.items():
        target = normalize(path)
        # 动作接口按 actionId、消息号等拼接子路径，由浏览器及控制器测试分别验证操作。
        if key == "agentActions" and any(route.startswith(target + "/") for route in routes):
            continue
        if target not in routes:
            missing.append(path)
    undefined = sorted(uses - endpoints.keys())
    print(side, "声明", len(endpoints), "未匹配路径", missing, "未定义引用", undefined,
          "未发现直接引用", sorted(endpoints.keys() - uses))
    return bool(missing or undefined)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("frontend", type=Path, help="包含两个前端项目的仓库根目录")
    args = parser.parse_args()
    issues = [check(args.frontend, side) for side in ("web", "admin")]
    raise SystemExit(int(any(issues)))
