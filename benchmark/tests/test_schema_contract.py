"""The validator must uphold the published schemas on whatever it is given.

The JSON Schema files describe the interchange format. The standard-library
validator is what CI and ingestion jobs run, so every rule a schema declares
has to change the validator's answer. This module walks each schema beside a
complete, otherwise valid synthetic instance, breaks one declared rule at a
time and requires an issue for each break. A malformed manifest must produce
issues, never a traceback, so the same walk also puts an array or an object in
place of every value, at every node of every instance.

Everything here is synthetic; see synthetic.py.
"""

from __future__ import annotations

import json
import re
import tempfile
import unittest
from pathlib import Path
from typing import Any, Callable, Iterator

from benchmark.tests import synthetic
from benchmark.tools.kirsch_benchmark import (
    validate_benchmark,
    validate_capture_package,
    validate_scan_package,
)

SCHEMA_DIRECTORY = Path(__file__).resolve().parent.parent / "schema"

# Keywords this module reads. Any other keyword in a schema declares a rule
# that nothing here checks, so the walk stops and says so.
READ_KEYWORDS = {
    "$schema", "$id", "$defs", "$ref", "title", "description", "format",
    "type", "enum", "const", "required", "properties", "additionalProperties",
    "items", "prefixItems", "minItems", "maxItems", "minLength", "maxLength",
    "pattern", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum",
    "allOf", "if", "then",
}

JSON_SAMPLES: dict[str, Any] = {
    "object": {},
    "array": [],
    "string": "x",
    "integer": 1,
    "number": 1.5,
    "boolean": True,
    "null": None,
}

# Case name -> schema and validator. The scan schema has three instances
# because one scan cannot be accepted, in review and failed at the same time.
CASES: dict[str, tuple[str, Callable[[Path], list]]] = {
    "benchmark": ("benchmark-manifest-v0.1.schema.json", validate_benchmark),
    "capture": ("capture-package-v0.1.schema.json", validate_capture_package),
    "scan accepted": ("scan-package-v1.schema.json", validate_scan_package),
    "scan review": ("scan-package-v1.schema.json", validate_scan_package),
    "scan failed": ("scan-package-v1.schema.json", validate_scan_package),
}

_Replace = Callable[[Any], Any]
_Node = tuple[dict[str, Any], str, Any, _Replace]


_DOCUMENTS: dict[str, dict[str, Any]] = {}


def _load(name: str) -> dict[str, Any]:
    """The parsed schema, shared so that one schema node is always one object."""
    if name not in _DOCUMENTS:
        _DOCUMENTS[name] = json.loads((SCHEMA_DIRECTORY / name).read_text(encoding="utf-8"))
    return _DOCUMENTS[name]


def _resolve(
    node: dict[str, Any], document: dict[str, Any], file_name: str, trail: str
) -> tuple[dict[str, Any], dict[str, Any], str, str]:
    """Follows $ref; returns the node, its document, the document's name and the node's path there."""
    while "$ref" in node:
        reference = node["$ref"]
        if reference.startswith("#/"):
            trail, node = file_name + reference, document
            for part in reference[2:].split("/"):
                node = node[part]
        else:
            file_name, document = reference, _load(reference)
            trail, node = reference, document
    return node, document, file_name, trail


def _is_type(value: Any, declared: str) -> bool:
    if declared == "object":
        return isinstance(value, dict)
    if declared == "array":
        return isinstance(value, list)
    if declared == "string":
        return isinstance(value, str)
    if declared == "boolean":
        return isinstance(value, bool)
    if declared == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if declared == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool)
    return value is None


def _json_type(value: Any) -> str:
    """The JSON type name of a value; an integer is reported as integer, not number."""
    for name in ("boolean", "integer", "number", "string", "array", "object", "null"):
        if _is_type(value, name):
            return name
    raise TypeError(repr(value))


def _other_types(declared: str) -> list[Any]:
    """One sample of every JSON type but [declared]; an integer is also a number."""
    return [
        sample
        for name, sample in JSON_SAMPLES.items()
        if name != declared and not (declared == "number" and name == "integer")
    ]


def _satisfies(condition: dict[str, Any], value: Any, document: dict[str, Any], file_name: str) -> bool:
    """Evaluates an `if` clause far enough to know whether its `then` applies."""
    condition, document, file_name, _ = _resolve(condition, document, file_name, "")
    if "const" in condition and value != condition["const"]:
        return False
    if "enum" in condition and value not in condition["enum"]:
        return False
    if "type" in condition and not _is_type(value, condition["type"]):
        return False
    if isinstance(value, dict):
        if any(key not in value for key in condition.get("required", [])):
            return False
        for key, subschema in condition.get("properties", {}).items():
            if key in value:
                subschema, document, file_name, _ = _resolve(subschema, document, file_name, "")
                if "const" in subschema and value[key] != subschema["const"]:
                    return False
                if "enum" in subschema and value[key] not in subschema["enum"]:
                    return False
    return True


def _walk(
    schema: dict[str, Any],
    value: Any,
    document: dict[str, Any],
    file_name: str,
    trail: str,
    replace: _Replace,
) -> Iterator[_Node]:
    """Every schema node beside the instance value it describes, in document order.

    `replace` rebuilds the whole instance with this node changed, so a caller
    can break one rule without touching the valid original.
    """
    schema, document, file_name, trail = _resolve(schema, document, file_name, trail)
    unread = set(schema) - READ_KEYWORDS
    assert not unread, f"{trail} declares {sorted(unread)}, which this test does not read"
    yield schema, trail, value, replace
    if isinstance(value, dict):
        for key, subschema in schema.get("properties", {}).items():
            if key in value:
                yield from _walk(
                    subschema, value[key], document, file_name, f"{trail}/properties/{key}",
                    lambda updated, key=key: replace({**value, key: updated}),
                )
    if isinstance(value, list):
        items = schema.get("items")
        if items:
            for index, item in enumerate(value):
                yield from _walk(
                    items, item, document, file_name, f"{trail}/items",
                    lambda updated, index=index: replace([*value[:index], updated, *value[index + 1 :]]),
                )
        for index, subschema in enumerate(schema.get("prefixItems", [])):
            if index < len(value):
                yield from _walk(
                    subschema, value[index], document, file_name, f"{trail}/prefixItems/{index}",
                    lambda updated, index=index: replace([*value[:index], updated, *value[index + 1 :]]),
                )
    for index, member in enumerate(schema.get("allOf", [])):
        if "if" in member:
            if _satisfies(member["if"], value, document, file_name):
                then = member.get("then", {})
                yield from _walk(then, value, document, file_name, f"{trail}/allOf/{index}/then", replace)
        else:
            yield from _walk(member, value, document, file_name, f"{trail}/allOf/{index}", replace)


def _declared_properties(
    schema: dict[str, Any], document: dict[str, Any], file_name: str, trail: str, seen: set[int]
) -> dict[tuple[int, str], str]:
    """Every property key every object node declares, keyed by node and name."""
    schema, document, file_name, trail = _resolve(schema, document, file_name, trail)
    if id(schema) in seen:
        return {}
    seen.add(id(schema))
    declared = {(id(schema), key): f"{trail}/properties/{key}" for key in schema.get("properties", {})}
    properties = schema.get("properties", {})
    children = [(subschema, f"{trail}/properties/{key}") for key, subschema in properties.items()]
    if "items" in schema:
        children.append((schema["items"], f"{trail}/items"))
    prefixed = list(enumerate(schema.get("prefixItems", [])))
    children += [(subschema, f"{trail}/prefixItems/{index}") for index, subschema in prefixed]
    for index, member in enumerate(schema.get("allOf", [])):
        children.append((member.get("then", {}) if "if" in member else member, f"{trail}/allOf/{index}"))
    for subschema, where in children:
        declared.update(_declared_properties(subschema, document, file_name, where, seen))
    return declared


def _outside(pattern: str) -> str | None:
    """A sample the pattern rejects, or None when none of the samples is one."""
    expression = re.compile(pattern)
    return next(
        (
            sample
            for sample in ("ZZ", "0" * 63, "/absolute", "../outside", "zz not an id", "")
            if not expression.search(sample)
        ),
        None,
    )


def _breaks(schema: dict[str, Any], value: Any) -> Iterator[tuple[str, Any]]:
    """One violating replacement for each rule this node declares on this value."""
    declared = schema.get("type")
    if declared:
        for sample in _other_types(declared):
            yield f"is not of type {declared}", sample
    for keyword, outsider in (
        ("enum", lambda members: "zz-not-a-member" if isinstance(members[0], str) else 99),
        ("const", lambda constant: "zz-not-the-constant" if isinstance(constant, str) else not constant),
    ):
        if keyword in schema:
            yield f"violates {keyword}", outsider(schema[keyword])
            # A list or an object is not a member either, and is the shape
            # a hand-edited manifest is most likely to give an enumeration.
            for container in ([], {}):
                yield f"violates {keyword}", container
    if isinstance(value, str):
        if "minLength" in schema:
            yield "is shorter than minLength", "x" * max(schema["minLength"] - 1, 0)
        if "maxLength" in schema:
            yield "is longer than maxLength", value + "x" * (schema["maxLength"] + 1)
        if "pattern" in schema:
            sample = _outside(schema["pattern"])
            if sample is None:
                raise AssertionError(f"no sample rejects the pattern {schema['pattern']}")
            yield "does not match pattern", sample
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        for keyword, worse in (
            ("minimum", lambda bound: bound - 1),
            ("maximum", lambda bound: bound + 1),
            ("exclusiveMinimum", lambda bound: bound),
            ("exclusiveMaximum", lambda bound: bound),
        ):
            if keyword in schema:
                yield f"violates {keyword}", worse(schema[keyword])
    if isinstance(value, list):
        if schema.get("minItems", 0) >= 1:
            yield "is shorter than minItems", []
        if "maxItems" in schema:
            yield "is longer than maxItems", [*value, "x"]
    if isinstance(value, dict):
        for key in schema.get("required", []):
            yield f"lacks required {key}", None
        if schema.get("additionalProperties") is False and schema.get("properties"):
            yield "has a property outside properties", None


class SchemaContractTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.manifests = synthetic.export(Path(self.temporary.name))

    def _verdict(self, case: str, manifest: dict[str, Any]) -> tuple[str, Any]:
        """Writes and validates one manifest: "clean", its issues, or the exception.

        The valid original is written back afterwards. The capture case shares
        its file with the accepted scan, which checks that file's hash, so a
        mutated capture left on disk would make every later scan look checked.
        """
        path, original = self.manifests[case]
        try:
            path.write_text(json.dumps(manifest), encoding="utf-8")
            try:
                issues = CASES[case][1](path)
            except Exception as error:  # A traceback is exactly what must not happen.
                return "raised", f"{type(error).__name__}: {error}"
            return ("issues", issues) if issues else ("clean", None)
        finally:
            path.write_text(json.dumps(original), encoding="utf-8")

    def _nodes(self, case: str) -> Iterator[_Node]:
        schema_name = CASES[case][0]
        document = _load(schema_name)
        yield from _walk(
            document, self.manifests[case][1], document, schema_name, schema_name, lambda updated: updated
        )

    def test_synthetic_instances_are_valid(self) -> None:
        # This holds the suite's only complete confirmatory manifest. Without
        # a valid one, two confirmatory rules that contradict each other
        # would show up only as a rejection.
        for case, (_, manifest) in self.manifests.items():
            with self.subTest(case=case):
                self.assertEqual(("clean", None), self._verdict(case, manifest))

    def test_synthetic_instances_reach_every_property_the_schemas_declare(self) -> None:
        reached: dict[str, set[tuple[int, str]]] = {}
        for case, (schema_name, _) in CASES.items():
            reached.setdefault(schema_name, set())
            for schema, _, value, _ in self._nodes(case):
                if isinstance(value, dict):
                    reached[schema_name].update((id(schema), key) for key in value)
        for schema_name, present in reached.items():
            document = _load(schema_name)
            declared = _declared_properties(document, document, schema_name, schema_name, set())
            unreached = sorted(
                trail for (node, key), trail in declared.items() if (node, key) not in present
            )
            with self.subTest(schema=schema_name):
                self.assertEqual([], unreached, "no synthetic instance exercises these properties")

    def test_every_rule_the_schemas_declare_changes_the_verdict(self) -> None:
        # One schema node describes many values (every asset, every capture,
        # and for the scan schema three whole instances). Each rule is broken
        # once per schema node: nothing in the validator tells two values the
        # same node describes apart.
        tried: dict[str, set[tuple[int, str, str]]] = {}
        for case, (schema_name, _) in CASES.items():
            with self.subTest(case=case):
                problems: list[str] = []
                seen = tried.setdefault(schema_name, set())
                for schema, trail, value, replace in self._nodes(case):
                    for rule, replacement in _breaks(schema, value):
                        key = (id(schema), rule, json.dumps(replacement, sort_keys=True))
                        if key in seen:
                            continue
                        seen.add(key)
                        if rule.startswith("lacks required "):
                            missing = rule.removeprefix("lacks required ")
                            kept = {name: item for name, item in value.items() if name != missing}
                            mutated = replace(kept)
                        elif rule == "has a property outside properties":
                            mutated = replace({**value, "zz-unknown": 1})
                        else:
                            mutated = replace(replacement)
                        verdict, detail = self._verdict(case, mutated)
                        if verdict == "clean":
                            problems.append(f"let through: {trail} {rule}")
                        elif verdict == "raised":
                            problems.append(f"raised {detail}: {trail} {rule}")
                self.assertEqual(
                    [], problems, "every schema rule must produce an issue, never an exception"
                )

    def test_an_array_or_object_in_place_of_any_value_never_raises(self) -> None:
        # The rule test tries each wrong type once per schema node. Whether a
        # value reaches a set or becomes a dictionary key depends on where in
        # the instance it sits, so the two types Python cannot hash are also
        # tried at every node.
        for case in CASES:
            with self.subTest(case=case):
                raised = []
                for _, trail, value, replace in self._nodes(case):
                    for name in ("array", "object"):
                        if name != _json_type(value):
                            verdict, detail = self._verdict(case, replace(JSON_SAMPLES[name]))
                            if verdict == "raised":
                                raised.append(f"{trail} as {name} raised {detail}")
                self.assertEqual([], raised, "an array or object must never raise")


if __name__ == "__main__":
    unittest.main()
