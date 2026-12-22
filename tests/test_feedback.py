import json
from uuid import uuid4

import pytest
from fastapi import FastAPI, HTTPException
from fastapi.testclient import TestClient
from google.api_core.exceptions import PreconditionFailed

from frontend import feedback
from frontend.summary_jobs import SummaryJobs
from shared.services.jobs import JobStore


@pytest.fixture
def setup(monkeypatch, tmp_path):
    monkeypatch.setenv('FEEDBACK_BUCKET', 'test-feedback')
    monkeypatch.setattr(feedback, '_job_owner', lambda request: request.headers.get('test-owner', 'alice'))
    jobs = SummaryJobs(JobStore(tmp_path))
    monkeypatch.setattr(feedback, 'summary_jobs', jobs)
    packages = {}

    def save(key, package, fingerprint):
        if key in packages and packages[key][1] != fingerprint:
            raise HTTPException(409, 'conflict')
        packages.setdefault(key, (package, fingerprint))

    monkeypatch.setattr(feedback, 'save', save)
    app = FastAPI()
    app.include_router(feedback.router)
    return TestClient(app), jobs, packages


def test_rating_and_retry_do_not_capture_meeting_content(setup):
    client, jobs, packages = setup
    key = str(uuid4())
    jobs.store.write_path(jobs.store.result_path(key), {
        'kind': 'llm', 'owner': 'alice', 'status': 'ferdig',
        'tekst': 'PRIVATE OUTPUT', 'modell': 'borealis-4b', 'trace_id': 'trace',
    })
    url = '/api/feedback/' + str(uuid4())
    payload = {'rating': 4, 'category': 'speed', 'job_id': key}
    first = client.put(url, json=payload)
    assert first.status_code == 200
    assert client.put(url, json=payload).json() == first.json()
    assert len(packages) == 1
    package = next(iter(packages.values()))[0]
    assert 'attachments' not in package
    assert 'PRIVATE' not in json.dumps(package)
    assert 'alice' not in json.dumps(package)
    assert client.put(url, json={**payload, 'rating': 1}).status_code == 409


def test_gates_validation_and_limits(setup, monkeypatch):
    client, jobs, packages = setup
    url = '/api/feedback/' + str(uuid4())
    base = {'rating': 3, 'category': 'general'}
    assert client.put(url, json={**base, 'audio': 'not allowed'}).status_code == 422
    assert client.put(url, json={**base, 'transcript': 'unexpected'}).status_code == 422
    assert client.put(url, json={**base, 'rating': True}).status_code == 422
    assert client.put(url, json={**base, 'attach': True, 'transcript': 'private'}).status_code == 422
    assert client.put(url, content=b'x' * (feedback.MAX_BYTES + 1)).status_code == 413
    assert client.put(url, json=base, headers={'origin': 'https://evil.example'}).status_code == 403
    assert client.get('/api/feedback/config').json() == {'enabled': True}
    monkeypatch.delenv('FEEDBACK_BUCKET')
    assert client.put(url, json=base).status_code == 503
    assert not packages


def test_failures_are_generic_and_do_not_report_success(setup, monkeypatch, caplog):
    client, _, _ = setup
    def broken(*args):
        raise RuntimeError('PRIVATE CONTENT AND CREDENTIALS')
    monkeypatch.setattr(feedback, 'save', broken)
    response = client.put('/api/feedback/' + str(uuid4()), json={'rating': 1, 'category': 'general'})
    assert response.status_code == 503
    assert 'PRIVATE' not in response.text + caplog.text


def test_conditional_object_creation_checks_existing_fingerprint(monkeypatch):
    class Blob:
        metadata = None
        conflict = False
        existing = 'same'
        def upload_from_string(self, text, **kwargs):
            assert kwargs['if_generation_match'] == 0
            assert json.loads(text) == {'rating': 4}
            if self.conflict:
                raise PreconditionFailed('exists')
        def reload(self, **kwargs):
            self.metadata = {'fingerprint': self.existing}
    blob = Blob()
    class Bucket:
        def blob(self, name):
            assert name == 'cases/case.json'
            return blob
    monkeypatch.setenv('FEEDBACK_BUCKET', 'test-feedback')
    monkeypatch.setattr(feedback, 'bucket', lambda name: Bucket())
    feedback.save('case', {'rating': 4}, 'same')
    blob.conflict = True
    feedback.save('case', {'rating': 4}, 'same')
    blob.existing = 'different'
    with pytest.raises(HTTPException) as exc:
        feedback.save('case', {'rating': 4}, 'same')
    assert exc.value.status_code == 409


def test_score_only_contains_numeric_rating(monkeypatch):
    import httpx
    calls = []
    def post(url, **kwargs):
        calls.append(kwargs)
        return httpx.Response(200, request=httpx.Request("POST", url))
    monkeypatch.setattr(httpx, "post", post)
    monkeypatch.setenv('LANGFUSE_BASE_URL', 'https://langfuse.example')
    monkeypatch.setenv('LANGFUSE_PUBLIC_KEY', 'public')
    monkeypatch.setenv('LANGFUSE_SECRET_KEY', 'secret')
    monkeypatch.setattr(feedback.llm_observability, '_client', object())
    assert feedback.llm_observability.feedback_score('case', 'trace', 4)
    assert calls[0]['json'] == {
        'id': 'case', 'traceId': 'trace', 'name': 'session_usefulness', 'value': 4, 'dataType': 'NUMERIC',
    }
    assert calls[0]['follow_redirects'] is False


def test_feedback_routes_require_authentication(monkeypatch):
    from frontend.auth import EntraAuthMiddleware
    monkeypatch.setenv('AUTH_REQUIRED', 'true')
    monkeypatch.setenv('NAIS_TOKEN_INTROSPECTION_ENDPOINT', 'http://introspection.invalid')
    app = FastAPI()
    app.include_router(feedback.router)
    app.add_middleware(EntraAuthMiddleware)
    client = TestClient(app)
    assert client.get('/api/feedback/config').status_code == 401
    assert client.put('/api/feedback/' + str(uuid4()), json={'rating': 4, 'category': 'general'}).status_code == 401


def test_public_https_origin_survives_internal_proxy_url(setup, monkeypatch):
    client, _, _ = setup
    public = 'https://ao-ki-transkribering.intern.nav.no'
    monkeypatch.setenv('FEEDBACK_ALLOWED_ORIGINS', public)
    # The app sees HTTP behind the TLS-terminating proxy while the browser sends HTTPS.
    url = '/api/feedback/' + str(uuid4())
    headers = {'origin': public, 'host': 'ao-ki-transkribering.intern.nav.no'}
    response = client.put(url, json={'rating': 4, 'category': 'general'}, headers=headers)
    assert response.status_code == 200, response.text


@pytest.mark.parametrize('origin', [
    'https://ao-ki-transkribering.intern.nav.no',
    'https://ao-ki-transkribering.ansatt.nav.no',
])
def test_origin_uses_public_allowlist_not_proxy_host(setup, monkeypatch, origin):
    client, _, _ = setup
    monkeypatch.setenv('FEEDBACK_ALLOWED_ORIGINS',
                       'https://ao-ki-transkribering.intern.nav.no,https://ao-ki-transkribering.ansatt.nav.no')
    response = client.put('/api/feedback/' + str(uuid4()), json={'rating': 4, 'category': 'general'},
                          headers={'origin': origin, 'host': 'internal-api:8765'})
    assert response.status_code == 200


def test_untrusted_origin_cannot_spoof_proxy_headers(setup, monkeypatch):
    client, _, packages = setup
    monkeypatch.setenv('FEEDBACK_ALLOWED_ORIGINS', 'https://ao-ki-transkribering.intern.nav.no')
    for origin in ['https://evil.example', 'null', 'https://ao-ki-transkribering.intern.nav.no.evil.example']:
        response = client.put('/api/feedback/' + str(uuid4()), json={'rating': 4, 'category': 'general'}, headers={
            'origin': origin, 'host': origin.replace('https://', ''),
            'x-forwarded-host': origin.replace('https://', ''), 'x-forwarded-proto': 'https',
        })
        assert response.status_code == 403
    assert not packages


def test_deployment_without_origin_configuration_fails_closed(setup, monkeypatch):
    client, _, packages = setup
    monkeypatch.delenv('FEEDBACK_ALLOWED_ORIGINS', raising=False)
    monkeypatch.setenv('NAIS_CLUSTER_NAME', 'prod-gcp')
    response = client.put('/api/feedback/' + str(uuid4()), json={'rating': 4, 'category': 'general'},
                          headers={'origin': 'http://testserver'})
    assert response.status_code == 403
    assert not packages


def test_feedback_allowlists_match_manifest_ingresses():
    from pathlib import Path
    import yaml
    for environment in ('dev', 'prod'):
        web = yaml.safe_load(Path(f'.nais/web-{environment}.yaml').read_text().replace('{{image}}', 'test-image'))['spec']
        for manifest in (environment, f'api-{environment}'):
            api = yaml.safe_load(Path(f'.nais/{manifest}.yaml').read_text().replace('{{image}}', 'test-image'))['spec']
            configured = {item['name']: item['value'] for item in api['env']}
            assert set(configured['FEEDBACK_ALLOWED_ORIGINS'].split(',')) == set(web['ingresses'])
            assert configured['FEEDBACK_BUCKET'] == api['gcp']['buckets'][0]['name']
