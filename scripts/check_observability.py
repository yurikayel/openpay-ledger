#!/usr/bin/env python3
"""Validate Prometheus alert rules and Grafana dashboard against LedgerMetrics.kt."""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path
from typing import Any

import yaml

ROOT = Path(__file__).resolve().parent.parent
METRICS_PATH = ROOT / "backend/src/main/kotlin/com/openpay/ledger/backend/observability/LedgerMetrics.kt"
ALERTS_PATH = ROOT / "observability/prometheus-alerts.yml"
DASHBOARD_PATH = ROOT / "observability/grafana-dashboard.json"

MIN_GRAFANA_SCHEMA_VERSION = 36
METRIC_BUILDER_RE = re.compile(r'\b(?:Counter|Gauge)\.builder\(\s*"(openpay_[a-z0-9_]+)"')
METRIC_REF_RE = re.compile(r"\bopenpay_[a-z0-9_]+\b")


def extract_exported_metrics(source: str) -> set[str]:
    return set(METRIC_BUILDER_RE.findall(source))


def is_non_empty_str(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip())


def validate_alert_rule(rule: Any, seen_alerts: set[str], errors: list[str]) -> set[str]:
    if not isinstance(rule, dict):
        errors.append("prometheus-alerts.yml rule entry must be a mapping")
        return set()
    alert_name = rule.get("alert")
    expr = rule.get("expr")
    if not is_non_empty_str(alert_name):
        errors.append("prometheus-alerts.yml rule missing non-empty 'alert'")
        return set()
    if alert_name in seen_alerts:
        errors.append(f"Duplicate Prometheus alert name: {alert_name}")
    seen_alerts.add(alert_name)
    if not is_non_empty_str(expr):
        errors.append(f"Prometheus alert '{alert_name}' missing non-empty 'expr'")
        return set()
    return set(METRIC_REF_RE.findall(expr))


def validate_prometheus_alerts(doc: Any, errors: list[str]) -> tuple[int, set[str]]:
    if not isinstance(doc, dict):
        errors.append("prometheus-alerts.yml root must be a YAML mapping")
        return 0, set()
    groups = doc.get("groups")
    if not isinstance(groups, list) or not groups:
        errors.append("prometheus-alerts.yml must define a non-empty 'groups' list")
        return 0, set()
    seen_alerts: set[str] = set()
    referenced: set[str] = set()
    rule_count = 0
    for group in groups:
        if not isinstance(group, dict) or not is_non_empty_str(group.get("name")):
            errors.append("Each Prometheus group must be a mapping with a non-empty 'name'")
            continue
        rules = group.get("rules")
        if not isinstance(rules, list) or not rules:
            errors.append(f"Prometheus group '{group['name']}' must define a non-empty 'rules' list")
            continue
        for rule in rules:
            rule_count += 1
            referenced.update(validate_alert_rule(rule, seen_alerts, errors))
    return rule_count, referenced


def collect_panel_metrics(panels: list[Any], errors: list[str]) -> tuple[int, set[str]]:
    panel_count = 0
    referenced: set[str] = set()
    for panel in panels:
        if not isinstance(panel, dict):
            errors.append("grafana-dashboard.json panel entry must be an object")
            continue
        panel_count += 1
        if not isinstance(panel.get("id"), int) or isinstance(panel.get("id"), bool):
            errors.append(f"Grafana panel missing integer 'id': {panel.get('title')}")
        if not is_non_empty_str(panel.get("title")) or not is_non_empty_str(panel.get("type")):
            errors.append(f"Grafana panel id={panel.get('id')} must define non-empty 'title' and 'type'")
        for target in panel.get("targets") or []:
            if isinstance(target, dict) and isinstance(target.get("expr"), str):
                referenced.update(METRIC_REF_RE.findall(target["expr"]))
        nested = panel.get("panels")
        if isinstance(nested, list):
            sub_count, sub_metrics = collect_panel_metrics(nested, errors)
            panel_count += sub_count
            referenced.update(sub_metrics)
    return panel_count, referenced


def validate_grafana_dashboard(doc: Any, errors: list[str]) -> tuple[int, set[str]]:
    if not isinstance(doc, dict):
        errors.append("grafana-dashboard.json root must be a JSON object")
        return 0, set()
    schema_version = doc.get("schemaVersion")
    if not isinstance(schema_version, int) or isinstance(schema_version, bool) or schema_version < MIN_GRAFANA_SCHEMA_VERSION:
        errors.append(f"grafana-dashboard.json schemaVersion must be an int >= {MIN_GRAFANA_SCHEMA_VERSION}, got {schema_version!r}")
    if not is_non_empty_str(doc.get("uid")) or not is_non_empty_str(doc.get("title")):
        errors.append("grafana-dashboard.json must define non-empty 'uid' and 'title'")
    panels = doc.get("panels")
    if not isinstance(panels, list) or not panels:
        errors.append("grafana-dashboard.json must define a non-empty 'panels' list")
        return 0, set()
    return collect_panel_metrics(panels, errors)


def check_metric_parity(
    source_name: str,
    referenced: set[str],
    exported: set[str],
    errors: list[str],
) -> None:
    if not referenced:
        errors.append(f"{source_name} references no openpay_* metrics")
        return
    unknown = sorted(referenced - exported)
    for metric in unknown:
        errors.append(f"{source_name} references unknown metric '{metric}' not exported by LedgerMetrics.kt")


def load_yaml_file(path: Path, errors: list[str]) -> Any:
    try:
        return yaml.safe_load(path.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError) as exc:
        errors.append(f"Failed to parse {path.name}: {exc}")
        return None


def load_json_file(path: Path, errors: list[str]) -> Any:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        errors.append(f"Failed to parse {path.name}: {exc}")
        return None


def main() -> int:
    errors: list[str] = []
    exported = extract_exported_metrics(METRICS_PATH.read_text(encoding="utf-8"))
    if not exported:
        errors.append("No openpay_* metrics extracted from LedgerMetrics.kt")
    alerts_doc = load_yaml_file(ALERTS_PATH, errors)
    dashboard_doc = load_json_file(DASHBOARD_PATH, errors)
    rule_count, alert_metrics = validate_prometheus_alerts(alerts_doc, errors) if alerts_doc is not None else (0, set())
    panel_count, dashboard_metrics = validate_grafana_dashboard(dashboard_doc, errors) if dashboard_doc is not None else (0, set())
    if exported:
        check_metric_parity("observability/prometheus-alerts.yml", alert_metrics, exported, errors)
        check_metric_parity("observability/grafana-dashboard.json", dashboard_metrics, exported, errors)

    if errors:
        for err in errors:
            print(f"ERROR: {err}", file=sys.stderr)
        return 1

    print(
        f"Observability checks passed: {len(exported)} exported metrics, "
        f"{rule_count} alert rules ({len(alert_metrics)} metrics), "
        f"{panel_count} dashboard panels ({len(dashboard_metrics)} metrics), "
        "0 unknown metrics."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
