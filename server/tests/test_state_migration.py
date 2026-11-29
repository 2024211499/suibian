"""Exercise a fresh target with real account, plan, budget and provider stores."""

import shutil
import sqlite3
from contextlib import closing
from datetime import date

import pytest
from fastapi.testclient import TestClient

import app.main as entrypoint
from app.auth.store import AuthStore
from app.config import Settings
from app.gateway.cache import consume_daily_budget
from app.plan_backups import PlanBackupStore
from app.providers.store import ProviderConfigurationError, ProviderStore
from app.state_migration import StateMigrationError, backup_state, restore_state

PASSWORD = "migration-fixture-password"
PLAN = '{"plan_id":"migration-plan","version":2,"nodes":[],"edges":[],"future":{"kept":true}}'


def settings_for(path):
    return Settings(_env_file=None, state_dir=path, mock=True, auth_required=True)


def headers(response):
    return {"Authorization": "Bearer " + response.json()["access_token"]}


def register(client, username):
    response = client.post("/v1/auth/register", json={"username": username, "password": PASSWORD})
    assert response.status_code == 201
    return response


def user_rows(state):
    with closing(sqlite3.connect(state / "auth.sqlite3")) as db:
        return db.execute("SELECT id, username, password_hash, role FROM users ORDER BY id").fetchall()


def test_state_rehearsal_keeps_identity_plan_and_budget(monkeypatch, tmp_path):
    source, bundle, target = (tmp_path / name for name in ("source", "bundle", "target"))
    source_settings = settings_for(source)
    monkeypatch.setattr(entrypoint, "get_settings", lambda: source_settings)
    source_app = entrypoint.create_app()
    with TestClient(source_app) as client:
        a, b = register(client, "existing-a"), register(client, "existing-b")
        original_id = a.json()["user"]["id"]
        response = client.put(
            "/v1/plans/backup", params={"plan_id": "migration-plan"}, headers=headers(a),
            json={"expected_revision": 0, "plan_json": PLAN},
        )
        assert response.status_code == 200
        assert response.json()["revision"] == 1
        assert client.get("/v1/plans/backups", headers=headers(b)).json() == []
    source_app.state.provider_store.set("amap", {"key": "migration-only-provider-key"})
    budget_day = date(2026, 11, 29)
    assert consume_daily_budget(source / "budgets.sqlite3", "parse", 1, day=budget_day)
    before = user_rows(source)

    assert set(backup_state(source, bundle)) == {
        "auth.sqlite3", "plans.sqlite3", "budgets.sqlite3", "providers.sqlite3",
    }
    assert not (bundle / "provider.key").exists()
    assert set(restore_state(bundle, target)) == {
        "auth.sqlite3", "plans.sqlite3", "budgets.sqlite3", "providers.sqlite3",
    }
    assert user_rows(target) == before
    assert not consume_daily_budget(target / "budgets.sqlite3", "parse", 1, day=budget_day)

    target_settings = settings_for(target)
    key_store = ProviderStore(target_settings)
    with pytest.raises(ProviderConfigurationError, match="provider.key"):
        key_store.effective_settings()
    shutil.copyfile(source / "provider.key", target / "provider.key")
    assert key_store.effective_settings().amap_web_key == "migration-only-provider-key"
    monkeypatch.setattr(entrypoint, "get_settings", lambda: target_settings)

    with TestClient(entrypoint.create_app()) as client:
        assert client.get("/v1/auth/me", headers=headers(a)).status_code == 401
        login = client.post("/v1/auth/login", json={"username": "existing-a", "password": PASSWORD})
        assert login.status_code == 200 and login.json()["user"]["id"] == original_id
        params = {"plan_id": "migration-plan"}
        result = client.get("/v1/plans/backup", params=params, headers=headers(login))
        assert result.json()["plan_json"] == PLAN
        assert result.json()["backup"]["revision"] == 1
        other = client.post("/v1/auth/login", json={"username": "existing-b", "password": PASSWORD})
        assert other.status_code == 200
        assert client.get("/v1/plans/backups", headers=headers(other)).json() == []
        assert client.get("/v1/plans/backup", params=params, headers=headers(other)).status_code == 404
    assert source_app.state.auth_store.authenticate(a.json()["access_token"])["id"] == original_id


def test_backup_includes_uncheckpointed_wal_from_an_old_auth_only_install(tmp_path):
    source, bundle, target = (tmp_path / name for name in ("source", "bundle", "target"))
    store = AuthStore(source / "auth.sqlite3")
    with closing(sqlite3.connect(source / "auth.sqlite3")) as anchor:
        assert anchor.execute("PRAGMA journal_mode=WAL").fetchone() == ("wal",)
        anchor.execute("BEGIN")
        assert anchor.execute("SELECT COUNT(*) FROM users").fetchone() == (0,)
        created = store.register("older-user", PASSWORD)
        assert (source / "auth.sqlite3-wal").stat().st_size > 0
        assert backup_state(source, bundle) == ["auth.sqlite3"]
    assert {path.name for path in bundle.iterdir()} == {"auth.sqlite3", "manifest.json"}
    assert restore_state(bundle, target) == ["auth.sqlite3"]
    restored = AuthStore(target / "auth.sqlite3").login("older-user", PASSWORD)
    assert restored["user"]["id"] == created["user"]["id"]


def test_corrupt_backup_leaves_existing_and_new_targets_intact(tmp_path):
    source, bundle, target = (tmp_path / name for name in ("source", "bundle", "target"))
    AuthStore(source / "auth.sqlite3").register("older-user", PASSWORD)
    backup_state(source, bundle)
    target.mkdir()
    marker = target / "keep.txt"
    marker.write_text("existing target", encoding="utf-8")
    with pytest.raises(StateMigrationError, match="already exists"):
        restore_state(bundle, target)
    assert marker.read_text(encoding="utf-8") == "existing target"
    (bundle / "auth.sqlite3").write_bytes(b"damaged backup")
    new_target = tmp_path / "new-target"
    with pytest.raises(StateMigrationError, match="checksum"):
        restore_state(bundle, new_target)
    assert not new_target.exists()


def test_inconsistent_account_and_plan_snapshots_are_not_published(tmp_path):
    source, bundle = (tmp_path / name for name in ("source", "bundle"))
    AuthStore(source / "auth.sqlite3").register("existing-user", PASSWORD)
    PlanBackupStore(source / "plans.sqlite3").write("absent-user", "migration-plan", PLAN, 0)
    with pytest.raises(StateMigrationError, match="no matching account"):
        backup_state(source, bundle)
    assert not bundle.exists()
