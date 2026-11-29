"""Cloud backup contract. Every fixture uses an isolated account and plan database."""

import json
import threading
from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi.testclient import TestClient

from app.config import get_settings
from app.main import create_app

LIST = "/v1/plans/backups"
BACKUP = "/v1/plans/backup"
PLAN_ID = "shared/行程 #1"
PASSWORD = "only-m2-test-fixture"


@pytest.fixture
def client(monkeypatch, tmp_path):
    monkeypatch.setenv("MOCK", "1")
    monkeypatch.setenv("AUTH_REQUIRED", "0")
    monkeypatch.setenv("STATE_DIR", str(tmp_path))
    monkeypatch.setenv("AUTH_ADMIN_USERNAME", "")
    monkeypatch.setenv("AUTH_ADMIN_PASSWORD", "")
    get_settings.cache_clear()
    try:
        with TestClient(create_app()) as test_client:
            yield test_client
    finally:
        get_settings.cache_clear()


def register(client, username):
    response = client.post("/v1/auth/register", json={"username": username, "password": PASSWORD})
    assert response.status_code == 201
    return session_header(response)


def session_header(response):
    return {"Authorization": "Bearer " + response.json()["access_token"]}


def plan_json(title, version=1):
    return json.dumps(
        {"plan_id": PLAN_ID, "version": version, "title": title, "nodes": [], "edges": [],
         "future_field": {"flags": [None, True], "label": "行程"}},
        ensure_ascii=False,
        indent=2,
    )


def put(client, headers, plan, revision=0):
    return client.put(
        BACKUP, headers=headers, params={"plan_id": PLAN_ID},
        json={"expected_revision": revision, "plan_json": plan},
    )


def read(client, headers):
    return client.get(BACKUP, headers=headers, params={"plan_id": PLAN_ID})


def test_backup_endpoints_always_require_a_valid_session(client):
    assert client.get(LIST).status_code == 401
    assert read(client, {}).status_code == 401
    assert put(client, {}, plan_json("signed out")).status_code == 401
    headers = register(client, "session-user")
    assert client.post("/v1/auth/logout", headers=headers).status_code == 204
    assert client.get(LIST, headers=headers).status_code == 401


def test_two_accounts_can_backup_the_same_plan_id_with_independent_revisions(client):
    a, b = register(client, "plan-owner-a"), register(client, "plan-owner-b")
    a_plan, b_plan = plan_json("A only"), plan_json("B only")
    assert put(client, a, a_plan).json()["revision"] == 1
    assert client.get(LIST, headers=b).json() == []
    assert read(client, b).status_code == 404
    assert put(client, b, b_plan, revision=1).status_code == 409
    assert put(client, b, b_plan).json()["revision"] == 1
    assert put(client, b, plan_json("B updated"), revision=1).json()["revision"] == 2
    assert read(client, a).json()["plan_json"] == a_plan
    assert client.get(LIST, headers=a).json()[0]["title"] == "A only"
    assert client.get(LIST, headers=b).json()[0]["title"] == "B updated"


def test_identical_retry_and_same_business_version_refresh(client):
    headers = register(client, "retry-owner")
    initial = plan_json("initial")
    refresh = plan_json("route refreshed")
    assert put(client, headers, initial).json()["revision"] == 1
    assert put(client, headers, initial).json()["revision"] == 1
    changed = put(client, headers, refresh, revision=1)
    assert (changed.json()["version"], changed.json()["revision"]) == (1, 2)
    assert put(client, headers, refresh, revision=1).json() == changed.json()
    conflict = put(client, headers, initial, revision=1)
    assert conflict.status_code == 409
    assert conflict.json()["detail"] == {"code": "revision_conflict", "revision": 2, "version": 1}
    assert read(client, headers).json()["plan_json"] == refresh


def test_two_devices_using_the_same_revision_cannot_overwrite_one_another(client):
    first_device = register(client, "multi-device-owner")
    second_session = client.post("/v1/auth/login", json={"username": "multi-device-owner", "password": PASSWORD})
    assert second_session.status_code == 200
    second_device = session_header(second_session)
    assert put(client, first_device, plan_json("initial")).status_code == 200
    start = threading.Barrier(2)

    def backup(headers, title):
        start.wait(timeout=5)
        return put(client, headers, plan_json(title), revision=1)

    with ThreadPoolExecutor(max_workers=2) as workers:
        first = workers.submit(backup, first_device, "first update")
        second = workers.submit(backup, second_device, "second update")
        responses = [first.result(timeout=10), second.result(timeout=10)]
    assert sorted(response.status_code for response in responses) == [200, 409]
    winner = next(response.json() for response in responses if response.status_code == 200)
    assert winner["revision"] == 2
    assert read(client, first_device).json()["backup"] == winner


def test_plan_json_round_trips_exactly_to_a_new_session(client):
    first_device = register(client, "restore-owner")
    plan = plan_json("保留未知字段").replace('"flags": [', '"decimal": 0.123456789012345678901,\n    "flags": [')
    assert put(client, first_device, plan).status_code == 200
    login = client.post("/v1/auth/login", json={"username": "restore-owner", "password": PASSWORD})
    assert login.status_code == 200
    other_device = session_header(login)
    result = read(client, other_device).json()
    assert result["plan_json"] == plan
    assert client.get(LIST, headers=other_device).json() == [result["backup"]]


def test_old_business_version_and_malformed_payload_are_rejected(client):
    headers = register(client, "validation-owner")
    assert put(client, headers, plan_json("newer plan", version=2)).status_code == 200
    conflict = put(client, headers, plan_json("older plan", version=1), revision=1)
    assert conflict.status_code == 409
    assert conflict.json()["detail"] == {"code": "plan_version_conflict", "revision": 1, "version": 2}
    for invalid in ("{", "[]", plan_json("wrong id").replace(PLAN_ID, "mismatched"),
                    plan_json("bool version").replace('"version": 1', '"version": true')):
        assert put(client, headers, invalid, revision=1).status_code == 422
    assert read(client, headers).json()["backup"]["version"] == 2
