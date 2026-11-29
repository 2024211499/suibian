"""Account-owned plan snapshots with optimistic revision checks."""

import json
import sqlite3
import time
from contextlib import closing, contextmanager
from pathlib import Path
from typing import Annotated, Never

from fastapi import APIRouter, Depends, HTTPException, Query, Request
from pydantic import BaseModel, ConfigDict, Field

from app.auth.routes import require_user

router = APIRouter(prefix="/plans", tags=["计划备份"])
Owner = Annotated[dict, Depends(require_user)]
PlanId = Annotated[str, Query(min_length=1)]
PLAN_BYTES_LIMIT = 2 * 1024 * 1024
METADATA_COLUMNS = "plan_id, version, revision, title, updated_at"


class BackupWrite(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    expected_revision: int = Field(ge=0, le=2**63 - 1)
    plan_json: str = Field(min_length=2, max_length=PLAN_BYTES_LIMIT)


class PlanBackupConflict(Exception):
    def __init__(self, code: str, revision: int, version: int | None):
        super().__init__(code)
        self.detail = {"code": code, "revision": revision, "version": version}


def _reject_constant(_: str) -> Never:
    raise ValueError("Non-finite JSON value")


def _plan_metadata(plan_id: str, plan_json: str) -> tuple[int, str | None]:
    if len(plan_json.encode("utf-8")) > PLAN_BYTES_LIMIT:
        raise ValueError("Plan too large")
    plan = json.loads(plan_json, parse_constant=_reject_constant)
    if not isinstance(plan, dict) or not plan_id.strip() or plan.get("plan_id") != plan_id:
        raise ValueError("Plan identifier mismatch")
    version = plan.get("version", 1)
    if type(version) is not int or not 1 <= version <= 2**31 - 1:
        raise ValueError("Invalid business version")
    if not isinstance(plan.get("nodes"), list) or not isinstance(plan.get("edges"), list):
        raise ValueError("Invalid plan graph")
    title = plan.get("title")
    if isinstance(title, str) and title.strip():
        return version, title.encode("utf-8", errors="replace").decode("utf-8")
    return version, None


class PlanBackupStore:
    def __init__(self, path: Path):
        self.path = path
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        with self.connection() as db:
            db.execute("""
                CREATE TABLE IF NOT EXISTS plan_backups (
                    user_id TEXT NOT NULL,
                    plan_id TEXT NOT NULL,
                    version INTEGER NOT NULL CHECK (version > 0),
                    revision INTEGER NOT NULL CHECK (revision > 0),
                    title TEXT,
                    plan_json TEXT NOT NULL,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (user_id, plan_id)
                )
            """)

    @contextmanager
    def connection(self):
        with closing(sqlite3.connect(self.path, timeout=5)) as db, db:
            db.row_factory = sqlite3.Row
            yield db

    def list(self, user_id: str) -> list[dict]:
        with self.connection() as db:
            rows = db.execute(
                f"SELECT {METADATA_COLUMNS} FROM plan_backups WHERE user_id = ? ORDER BY updated_at DESC, plan_id",
                (user_id,),
            )
            return [dict(row) for row in rows]

    @staticmethod
    def _read(db: sqlite3.Connection, user_id: str, plan_id: str) -> sqlite3.Row | None:
        return db.execute(
            f"SELECT {METADATA_COLUMNS}, plan_json FROM plan_backups WHERE user_id = ? AND plan_id = ?",
            (user_id, plan_id),
        ).fetchone()

    def read(self, user_id: str, plan_id: str) -> dict | None:
        with self.connection() as db:
            row = self._read(db, user_id, plan_id)
        if row is None:
            return None
        data = dict(row)
        plan_json = data.pop("plan_json")
        return {"backup": data, "plan_json": plan_json}

    def write(self, user_id: str, plan_id: str, plan_json: str, expected_revision: int) -> dict:
        version, title = _plan_metadata(plan_id, plan_json)
        with self.connection() as db:
            db.execute("BEGIN IMMEDIATE")
            current = self._read(db, user_id, plan_id)
            revision = current["revision"] if current else 0
            if current is not None and current["plan_json"] == plan_json:
                return {column: current[column] for column in current.keys() if column != "plan_json"}
            current_version = current["version"] if current else None
            if revision != expected_revision:
                raise PlanBackupConflict("revision_conflict", revision, current_version)
            if current_version is not None and version < current_version:
                raise PlanBackupConflict("plan_version_conflict", revision, current_version)
            stored = db.execute(
                f"""
                INSERT INTO plan_backups (user_id, plan_id, version, revision, title, plan_json, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (user_id, plan_id) DO UPDATE SET
                    version = excluded.version, revision = excluded.revision, title = excluded.title,
                    plan_json = excluded.plan_json, updated_at = excluded.updated_at
                RETURNING {METADATA_COLUMNS}
                """,
                (user_id, plan_id, version, revision + 1, title, plan_json, time.time_ns() // 1_000_000),
            ).fetchone()
            return dict(stored)


@router.get("/backups")
def list_backups(request: Request, user: Owner):
    return request.app.state.plan_backups.list(user["id"])


@router.get("/backup")
def read_backup(request: Request, user: Owner, plan_id: PlanId):
    snapshot = request.app.state.plan_backups.read(user["id"], plan_id)
    if snapshot is None:
        raise HTTPException(404, detail={"code": "backup_not_found"})
    return snapshot


@router.put("/backup")
def write_backup(request: Request, user: Owner, plan_id: PlanId, payload: BackupWrite):
    try:
        return request.app.state.plan_backups.write(user["id"], plan_id, payload.plan_json, payload.expected_revision)
    except PlanBackupConflict as error:
        raise HTTPException(409, detail=error.detail) from error
    except (ValueError, RecursionError):
        raise HTTPException(422, detail={"code": "invalid_plan_json"}) from None
