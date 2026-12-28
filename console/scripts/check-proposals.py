# /// script
# requires-python = ">=3.10"
# dependencies = ["openapi-spec-validator==0.7.2", "PyYAML>=6.0.2,<7", "jsonschema>=4.23,<5"]
# ///
"""用 uv run --script console/scripts/check-proposals.py 在本地核对交接表、开关与 OpenAPI 示例。"""

import re
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator, FormatChecker
from openapi_spec_validator import validate

CONSOLE = Path(__file__).resolve().parents[1]
DOCS = CONSOLE.parent / "docs/plans/console-renewal"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def main():
    spec = yaml.safe_load((DOCS / "PROPOSED.openapi.yaml").read_text(encoding="utf-8"))
    validate(spec)
    table = (DOCS / "INTERFACES.md").read_text(encoding="utf-8")
    features = (CONSOLE / "src/config/features.ts").read_text(encoding="utf-8")
    keys = set(re.findall(r"""has\(['"]([\w-]+)['"]\)""", features))
    listed = re.findall(r"^\|(I\d+)\|[^|]+\|`([^`]+)`\|[^|]+\|[^|]+\|`([^`]+)`\|$", table, re.M)
    actual = []
    inputs, outputs = {}, {}
    parameters = {}

    def validator(schema):
        # JSON Schema 的本地 $ref 以 OpenAPI 文档为根。所有示例都只读本地数据。
        return Draft202012Validator(
            {"components": spec["components"], **schema}, format_checker=FormatChecker()
        )

    def body(section):
        media = section["content"]["application/json"]
        validator(media["schema"]).validate(media["example"])
        return media["example"]

    for path, methods in spec["paths"].items():
        for method, operation in methods.items():
            name = operation["operationId"]
            flag = operation["x-console-feature"]
            require(flag in keys, f"{name} 引用了前端未声明的开关 {flag}")
            actual.append((operation["tags"][0], f"{method.upper()} {path}", flag))
            params = parameters[name] = {}
            for ref in operation.get("parameters", []):
                param = spec["components"]["parameters"][ref["$ref"].split("/")[-1]]
                if param.get("required") or "example" in param:
                    validator(param["schema"]).validate(param["example"])
                    params[param["name"]] = param["example"]
            if "requestBody" in operation:
                inputs[name] = body(operation["requestBody"])
            result = operation["responses"]["200"]
            if "content" in result:
                outputs[name] = body(result)

    require(sorted(actual) == sorted(listed), f"交接表与草案不一致 {set(actual) ^ set(listed)}")
    require(len(actual) == 17 and len(inputs) == 3 and len(outputs) == 16, "请核对操作和示例总数")
    for write, read in (
        ("submitIncidentAction", "readIncidentCommand"),
        ("submitExperimentCommand", "readExperimentCommand"),
    ):
        require(
            inputs[write]["commandId"] == outputs[write]["commandId"] == parameters[read]["commandId"]
            and outputs[write] == outputs[read],
            f"{write} 提交、响应和按原号回查的示例不一致",
        )

    # 防止结构合法但过度宽松的改动允许传入敏感字段或含义冲突的写入。
    event = inputs["sendExperienceBatch"]["events"][0]

    def intent(name):
        return {key: inputs[name][key] for key in ("commandId", "expectedVersion")}

    for model, example in (
        ("Batch", {"events": [{**event, "routeTemplate": "/login"}]}),
        ("Batch", {"events": [{**event, "url": "forbidden"}]}),
        ("IncidentAction", {**intent("submitIncidentAction"), "action": "TRANSFER"}),
        (
            "ExperimentCommand",
            {**intent("submitExperimentCommand"), "action": "CLEAR", "changes": {"enabled": True, "layers": []}},
        ),
    ):
        schema = spec["components"]["schemas"][model]
        require(not validator(schema).is_valid(example), f"{model} 未拒绝反例")
    print(f"{len(actual)} 个接口与开关、全部必填参数、{len(inputs) + len(outputs)} 份正文、两组回查和 4 个反例均通过")


if __name__ == "__main__":
    main()
