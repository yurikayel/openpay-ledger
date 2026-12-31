#!/usr/bin/env python3
"""Verify OpenAPI 3.1 spec, docs tables, and k6 load test stay in sync with Ktor Routes.kt."""

from __future__ import annotations

import re
import sys
from pathlib import Path
from typing import Any

import yaml

ROOT = Path(__file__).resolve().parent.parent
OPENAPI_PATH = ROOT / "docs" / "openapi.yaml"
PUBLIC_CONTRACT_PATH = ROOT / "docs" / "public-api-contract.md"
ARCHITECTURE_PATH = ROOT / "docs" / "architecture.md"
ROUTES_PATH = ROOT / "backend/src/main/kotlin/com/openpay/ledger/backend/routes/Routes.kt"
K6_PATH = ROOT / "loadtest/k6_ledger.js"

ARCH_SUMMARY_HEADING = "## REST Endpoints Summary"

ROUTE_START_RE = re.compile(r'\b(get|post|patch|put|delete)\(\s*"([^"]+)"\s*\)\s*\{')
CONTRACT_ROW_RE = re.compile(
    r"^\|\s*`(GET|POST|PATCH|PUT|DELETE)`\s*\|\s*`(/[^`]+)`\s*\|\s*([^|]*)\|",
    re.MULTILINE,
)
K6_CALL_RE = re.compile(r"http\.(get|post|patch|put|del)\(\s*`\$\{BASE_URL\}(/[^`?$]+)")
K6_PAYLOAD_KEY_RE = re.compile(r"^\s*([A-Za-z_][A-Za-z0-9_]*)\s*[,:]", re.MULTILINE)
REF_KEY = "$ref"
ADMIN_AUTH_TOKEN = "authorizeAdmin("
API_KEY_SCHEME = "ApiKeyAuth"
BEARER_AUTH_SCHEME = "bearerAuth"
RATE_LIMITED_PREFIX = "/api/v1/"


def find_block_end(source: str, open_brace_index: int) -> int:
    depth = 0
    for idx in range(open_brace_index, len(source)):
        ch = source[idx]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return idx
    raise ValueError(f"Unclosed brace starting at offset {open_brace_index}")


def extract_ktor_routes(source: str) -> dict[tuple[str, str], bool]:
    routes: dict[tuple[str, str], bool] = {}
    for match in ROUTE_START_RE.finditer(source):
        method = match.group(1).upper()
        path = match.group(2)
        brace_idx = match.end() - 1
        end_idx = find_block_end(source, brace_idx)
        body = source[brace_idx:end_idx]
        requires_admin = ADMIN_AUTH_TOKEN in body
        routes[(method, path)] = requires_admin
    return routes


def resolve_ref(doc: dict[str, Any], ref: str) -> bool:
    if not ref.startswith("#/"):
        return False
    current: Any = doc
    for part in ref[2:].split("/"):
        unescaped = part.replace("~1", "/").replace("~0", "~")
        if not isinstance(current, dict) or unescaped not in current:
            return False
        current = current[unescaped]
    return True


def collect_refs(node: Any) -> list[str]:
    found: list[str] = []
    if isinstance(node, dict):
        ref = node.get(REF_KEY)
        if isinstance(ref, str):
            found.append(ref)
        for value in node.values():
            found.extend(collect_refs(value))
    elif isinstance(node, list):
        for item in node:
            found.extend(collect_refs(item))
    return found


def extract_openapi_routes(doc: dict[str, Any]) -> dict[tuple[str, str], bool]:
    operations: dict[tuple[str, str], bool] = {}
    valid_methods = {"get", "post", "patch", "put", "delete"}
    paths = doc.get("paths") or {}
    for path, path_item in paths.items():
        if not isinstance(path_item, dict):
            continue
        for method, spec in path_item.items():
            if method.lower() not in valid_methods or not isinstance(spec, dict):
                continue
            security = spec.get("security") or []
            requires_admin = any(isinstance(entry, dict) and API_KEY_SCHEME in entry for entry in security)
            operations[(method.upper(), path)] = requires_admin
    return operations


def has_nullable_keyword(node: Any) -> bool:
    if isinstance(node, dict):
        if "nullable" in node:
            return True
        return any(has_nullable_keyword(value) for value in node.values())
    if isinstance(node, list):
        return any(has_nullable_keyword(item) for item in node)
    return False


def validate_security_and_rate_limits(doc: dict[str, Any], errors: list[str]) -> None:
    schemes = ((doc.get("components") or {}).get("securitySchemes")) or {}
    for required_scheme in (API_KEY_SCHEME, BEARER_AUTH_SCHEME):
        if required_scheme not in schemes:
            errors.append(f"openapi.yaml missing securityScheme: {required_scheme}")

    valid_methods = {"get", "post", "patch", "put", "delete"}
    for path, path_item in (doc.get("paths") or {}).items():
        if not isinstance(path_item, dict):
            continue
        for method, spec in path_item.items():
            if method.lower() not in valid_methods or not isinstance(spec, dict):
                continue
            security = spec.get("security") or []
            has_api_key = any(isinstance(entry, dict) and API_KEY_SCHEME in entry for entry in security)
            has_bearer = any(isinstance(entry, dict) and BEARER_AUTH_SCHEME in entry for entry in security)
            if has_api_key != has_bearer:
                errors.append(
                    f"openapi.yaml {method.upper()} {path} must declare both {API_KEY_SCHEME} and {BEARER_AUTH_SCHEME}"
                )
            if path.startswith(RATE_LIMITED_PREFIX) and "429" not in (spec.get("responses") or {}):
                errors.append(f"openapi.yaml rate-limited route missing 429 response: {method.upper()} {path}")


def validate_openapi_structure(doc: Any, errors: list[str]) -> dict[str, Any]:
    if not isinstance(doc, dict):
        errors.append("openapi.yaml root must be a YAML mapping")
        return {}
    version = str(doc.get("openapi", ""))
    if not version.startswith("3.1"):
        errors.append(f"Expected OpenAPI 3.1.x version, got '{version}'")
    info = doc.get("info")
    if not isinstance(info, dict) or not info.get("title") or not info.get("version"):
        errors.append("openapi.yaml must define info.title and info.version")
    paths = doc.get("paths")
    if not isinstance(paths, dict) or not paths:
        errors.append("openapi.yaml must define a non-empty paths mapping")
    if has_nullable_keyword(doc):
        errors.append("openapi.yaml uses OpenAPI 3.0 'nullable'; use JSON Schema 2020-12 type unions or anyOf")
    for ref in collect_refs(doc):
        if not resolve_ref(doc, ref):
            errors.append(f"Unresolved $ref in openapi.yaml: {ref}")
    validate_security_and_rate_limits(doc, errors)
    return doc


def validate_route_parity(
    ktor_routes: dict[tuple[str, str], bool],
    openapi_routes: dict[tuple[str, str], bool],
    errors: list[str],
) -> None:
    missing_in_spec = sorted(set(ktor_routes) - set(openapi_routes))
    extra_in_spec = sorted(set(openapi_routes) - set(ktor_routes))
    for method, path in missing_in_spec:
        errors.append(f"Route in Routes.kt missing from openapi.yaml: {method} {path}")
    for method, path in extra_in_spec:
        errors.append(f"Route in openapi.yaml missing from Routes.kt: {method} {path}")
    for key in sorted(set(ktor_routes) & set(openapi_routes)):
        if ktor_routes[key] != openapi_routes[key]:
            method, path = key
            errors.append(
                f"Admin auth mismatch on {method} {path}: "
                f"Routes.kt={ktor_routes[key]}, openapi.yaml={openapi_routes[key]}"
            )


def validate_k6_contract(
    k6_source: str,
    ktor_routes: dict[tuple[str, str], bool],
    doc: dict[str, Any],
    errors: list[str],
) -> None:
    route_set = set(ktor_routes)
    method_map = {"GET": "GET", "POST": "POST", "PATCH": "PATCH", "PUT": "PUT", "DEL": "DELETE"}
    for match in K6_CALL_RE.finditer(k6_source):
        method = method_map[match.group(1).upper()]
        path = match.group(2)
        if (method, path) not in route_set:
            errors.append(f"k6_ledger.js calls unknown route: {method} {path}")

    payload_match = re.search(r"JSON\.stringify\(\{(.*?)\}\)", k6_source, re.DOTALL)
    if not payload_match:
        errors.append("k6_ledger.js missing payment JSON.stringify payload")
        return
    k6_keys = set(K6_PAYLOAD_KEY_RE.findall(payload_match.group(1)))
    schema = (((doc.get("components") or {}).get("schemas") or {}).get("PaymentRequestDto") or {})
    required = set(schema.get("required") or [])
    missing_fields = sorted(required - k6_keys)
    if missing_fields:
        errors.append(f"k6_ledger.js payment payload missing required fields: {missing_fields}")


def extract_public_contract_routes(markdown: str) -> dict[tuple[str, str], bool]:
    routes: dict[tuple[str, str], bool] = {}
    for match in CONTRACT_ROW_RE.finditer(markdown):
        method = match.group(1).upper()
        path = match.group(2)
        headers_cell = match.group(3)
        routes[(method, path)] = "X-Admin-Api-Key" in headers_cell
    return routes


def validate_markdown_routes(
    source_name: str,
    ktor_routes: dict[tuple[str, str], bool],
    doc_routes: dict[tuple[str, str], bool],
    errors: list[str],
) -> None:
    missing = sorted(set(ktor_routes) - set(doc_routes))
    extra = sorted(set(doc_routes) - set(ktor_routes))
    for method, path in missing:
        errors.append(f"Route in Routes.kt missing from {source_name}: {method} {path}")
    for method, path in extra:
        errors.append(f"Route in {source_name} missing from Routes.kt: {method} {path}")
    for key in sorted(set(ktor_routes) & set(doc_routes)):
        if ktor_routes[key] != doc_routes[key]:
            method, path = key
            errors.append(
                f"Admin auth mismatch on {method} {path}: "
                f"Routes.kt={ktor_routes[key]}, {source_name}={doc_routes[key]}"
            )


def extract_architecture_routes(markdown: str) -> dict[tuple[str, str], bool]:
    heading_idx = markdown.find(ARCH_SUMMARY_HEADING)
    if heading_idx == -1:
        return {}
    section = markdown[heading_idx:]
    next_heading = re.search(r"^##\s+", section[len(ARCH_SUMMARY_HEADING):], re.MULTILINE)
    if next_heading:
        section = section[: len(ARCH_SUMMARY_HEADING) + next_heading.start()]
    return extract_public_contract_routes(section)


def main() -> int:
    errors: list[str] = []
    raw_doc = yaml.safe_load(OPENAPI_PATH.read_text(encoding="utf-8"))
    doc = validate_openapi_structure(raw_doc, errors)
    ktor_routes = extract_ktor_routes(ROUTES_PATH.read_text(encoding="utf-8"))
    openapi_routes = extract_openapi_routes(doc)
    contract_routes = extract_public_contract_routes(PUBLIC_CONTRACT_PATH.read_text(encoding="utf-8"))
    arch_routes = extract_architecture_routes(ARCHITECTURE_PATH.read_text(encoding="utf-8"))
    if not ktor_routes:
        errors.append("No Ktor routes extracted from Routes.kt")
    if not arch_routes:
        errors.append(f"No routes extracted from {ARCH_SUMMARY_HEADING} in docs/architecture.md")
    validate_route_parity(ktor_routes, openapi_routes, errors)
    validate_markdown_routes("docs/public-api-contract.md", ktor_routes, contract_routes, errors)
    validate_markdown_routes("docs/architecture.md", ktor_routes, arch_routes, errors)
    validate_k6_contract(K6_PATH.read_text(encoding="utf-8"), ktor_routes, doc, errors)

    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1

    print(
        f"Contract checks passed: {len(ktor_routes)} routes in sync "
        f"(OpenAPI 3.1 openapi.yaml, public-api-contract.md & architecture.md <-> Routes.kt, admin auth parity, k6_ledger.js routes & payload)."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
