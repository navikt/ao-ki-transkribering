"""Checks that the NAIS manifests, alerts, dashboard and deploy workflow agree with each other."""

import json
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
API = "ao-ki-transkribering-api"


def spec(name):
    return yaml.safe_load((ROOT / f".nais/{name}.yaml").read_text().replace("{{image}}", "test-image"))["spec"]


def environment(manifest):
    return {item["name"]: item["value"] for item in manifest["env"]}


def alert_rules():
    return yaml.safe_load((ROOT / ".nais/alerts.yaml").read_text())["spec"]["groups"][0]["rules"]


def dashboard():
    return json.loads((ROOT / "observability/dashboard.json").read_text())


@pytest.mark.parametrize("env", ["dev", "prod"])
def test_api_scrapes_a_separate_port_without_disabling_auth(env):
    api = spec(f"api-{env}")
    assert api["prometheus"] == {"enabled": True, "path": "/metrics", "port": "9091"}
    assert api["port"] != 9091
    assert environment(api)["AUTH_REQUIRED"] == "true"
    assert api["azure"]["application"]["enabled"] is True
    assert "ingresses" not in api


@pytest.mark.parametrize("env", ["dev", "prod"])
def test_web_and_api_allow_each_other(env):
    web, api = spec(f"web-{env}"), spec(f"api-{env}")
    assert web["accessPolicy"]["outbound"]["rules"] == [{"application": API}]
    assert api["accessPolicy"]["inbound"]["rules"] == [{"application": "ao-ki-transkribering-web"}]
    assert environment(web)["BACKEND_URL"] == f"http://{API}"
    assert environment(web)["BACKEND_TOKEN_TARGET"] == f"api://{env}-gcp.ao-ki-taskforce.{API}/.default"


@pytest.mark.parametrize("env", ["dev", "prod"])
def test_feedback_allowlist_matches_the_web_ingresses(env):
    web, api = spec(f"web-{env}"), spec(f"api-{env}")
    configured = environment(api)
    assert set(configured["FEEDBACK_ALLOWED_ORIGINS"].split(",")) == set(web["ingresses"])
    assert configured["FEEDBACK_BUCKET"] == api["gcp"]["buckets"][0]["name"]


def test_only_production_enables_tracing():
    prod, dev = spec("api-prod"), spec("api-dev")
    env = environment(prod)
    assert env["LANGFUSE_ENABLED"] == "true"
    assert env["LANGFUSE_ENVIRONMENT"] == "prod"
    assert env["LANGFUSE_BASE_URL"] == "https://ao-ki-langfuse.intern.nav.no"
    assert {item["secret"] for item in prod["envFrom"]} >= {
        "ao-ki-langfuse-client", "ao-ki-model-api", "ao-ki-transkribering-secrets"}
    assert {"host": "ao-ki-langfuse.intern.nav.no"} in prod["accessPolicy"]["outbound"]["external"]
    assert not any(name.startswith("LANGFUSE_") for name in environment(dev))


def test_alerts_are_scoped_to_the_deployed_api():
    for rule in alert_rules():
        assert rule["labels"]["namespace"] == "ao-ki-taskforce"
        assert rule["labels"]["app"] == API
        assert rule["for"]
        assert 'namespace="ao-ki-taskforce"' in rule["expr"]


def test_scrape_availability_uses_app_label_not_the_shared_nais_job():
    # The job is shared by unrelated apps; filtering by job alone would hide our outage.
    selector = f'up{{namespace="ao-ki-taskforce",app="{API}"}}'
    panel = next(panel for panel in dashboard()["panels"] if panel["title"] == "Metrics Targets")
    assert panel["targets"][0]["expr"] == f"sum by (app) ({selector})"
    availability = next(rule for rule in alert_rules() if rule["alert"] == "TranskriberitMetricsUnavailable")
    assert availability["expr"].strip() == f"absent({selector})\nor max({selector}) == 0"


def test_dashboard_panels_are_scoped_to_the_team_namespace():
    assert dashboard()["uid"] == "transkriberit-operations"
    for panel in dashboard()["panels"]:
        assert panel["datasource"]["uid"] == "${DS_PROMETHEUS}"
        for target in panel["targets"]:
            assert 'namespace="ao-ki-taskforce"' in target["expr"]


def test_workflow_deploys_existing_resources_and_the_api_before_web():
    jobs = yaml.safe_load((ROOT / ".github/workflows/deploy.yml").read_text())["jobs"]
    deployed = {}
    for name, job in jobs.items():
        assert set(job.get("needs", [])) <= jobs.keys()
        for step in job["steps"]:
            if "RESOURCE" in step.get("env", {}):
                deployed.setdefault(name, []).extend(step["env"]["RESOURCE"].split(","))
    for env in ("dev", "prod"):
        assert deployed[f"deploy-api-{env}"] == [f".nais/api-{env}.yaml", ".nais/alerts.yaml"]
        assert deployed[f"deploy-{env}"] == [f".nais/web-{env}.yaml"]
        assert f"deploy-api-{env}" in jobs[f"deploy-{env}"]["needs"]
    assert all((ROOT / path).is_file() for paths in deployed.values() for path in paths)
