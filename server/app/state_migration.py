"""Snapshot SQLite state and restore it into a fresh service directory."""

import argparse
import hashlib
import json
import sqlite3
from contextlib import closing, contextmanager
from pathlib import Path
from shutil import copyfile
from tempfile import TemporaryDirectory

DATABASES = ("auth.sqlite3", "plans.sqlite3", "budgets.sqlite3", "providers.sqlite3")
MANIFEST = "manifest.json"
FORMAT_VERSION = 1


class StateMigrationError(Exception):
    """A snapshot cannot be safely backed up or restored."""


def _read_only(path: Path) -> sqlite3.Connection:
    return sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True, timeout=5)


def _fingerprint(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def _verify_database(path: Path) -> None:
    with closing(_read_only(path)) as db:
        if db.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise StateMigrationError(f"SQLite check failed for {path.name}")


def _strip_sessions(path: Path) -> None:
    with closing(sqlite3.connect(path)) as db:
        with db:
            db.execute("PRAGMA secure_delete = ON")
            db.execute("DELETE FROM sessions")
        db.execute("VACUUM")


def _verify_plan_owners(state: Path) -> None:
    plans = state / "plans.sqlite3"
    if not plans.is_file():
        return
    auth_uri = (state / "auth.sqlite3").resolve().as_uri() + "?mode=ro"
    with closing(_read_only(plans)) as db:
        db.execute("ATTACH DATABASE ? AS accounts", (auth_uri,))
        orphan = db.execute("""
            SELECT 1 FROM plan_backups AS plan
            LEFT JOIN accounts.users AS owner ON owner.id = plan.user_id
            WHERE owner.id IS NULL LIMIT 1
        """).fetchone()
    if orphan is not None:
        raise StateMigrationError("Plan backup has no matching account")


@contextmanager
def _new_directory(destination: Path):
    if destination.exists() or destination.is_symlink():
        raise StateMigrationError(f"Destination already exists: {destination}")
    destination.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with TemporaryDirectory(prefix=".suibian-transfer-", dir=destination.parent) as temporary:
        staged = Path(temporary) / "state"
        staged.mkdir(mode=0o700)
        yield staged
        if destination.exists() or destination.is_symlink():
            raise StateMigrationError(f"Destination already exists: {destination}")
        staged.rename(destination)


def backup_state(source: Path, bundle: Path) -> list[str]:
    """Use SQLite's backup API so committed data in a WAL is included."""
    if not (source / "auth.sqlite3").is_file():
        raise StateMigrationError("Source is missing auth.sqlite3")
    files = {}
    with _new_directory(bundle) as staged:
        for name in DATABASES:
            original = source / name
            if not original.is_file():
                continue
            snapshot = staged / name
            with closing(_read_only(original)) as live, closing(sqlite3.connect(snapshot)) as copy:
                live.backup(copy)
                copy.execute("PRAGMA journal_mode = DELETE").fetchone()
            if name == "auth.sqlite3":
                _strip_sessions(snapshot)
            _verify_database(snapshot)
            files[name] = _fingerprint(snapshot)
        _verify_plan_owners(staged)
        manifest = {"format_version": FORMAT_VERSION, "sha256": files}
        (staged / MANIFEST).write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return list(files)


def _manifest(bundle: Path) -> dict[str, str]:
    try:
        manifest = json.loads((bundle / MANIFEST).read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        raise StateMigrationError("Could not read the state manifest") from error
    if not isinstance(manifest, dict) or manifest.get("format_version") != FORMAT_VERSION:
        raise StateMigrationError("Unsupported state manifest format")
    files = manifest.get("sha256")
    if not isinstance(files, dict) or "auth.sqlite3" not in files or files.keys() - set(DATABASES):
        raise StateMigrationError("Unexpected database set in the state manifest")
    return files


def restore_state(bundle: Path, target: Path) -> list[str]:
    """Verify the bundle and publish a fresh state directory atomically."""
    files = _manifest(bundle)
    with _new_directory(target) as staged:
        for name, expected in files.items():
            snapshot = staged / name
            copyfile(bundle / name, snapshot)
            if _fingerprint(snapshot) != expected:
                raise StateMigrationError(f"Invalid checksum for {name}")
            _verify_database(snapshot)
        _strip_sessions(staged / "auth.sqlite3")
        _verify_plan_owners(staged)
    return list(files)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("backup", "restore"))
    parser.add_argument("--state-dir", type=Path, required=True, help="Source for backup, fresh target for restore")
    parser.add_argument("--bundle", type=Path, required=True, help="Snapshot directory")
    args = parser.parse_args()
    try:
        if args.action == "backup":
            files = backup_state(args.state_dir, args.bundle)
        else:
            files = restore_state(args.bundle, args.state_dir)
    except (StateMigrationError, OSError, sqlite3.Error) as error:
        parser.exit(1, f"{error}\n")
    print(f"{args.action} verified: {', '.join(files)}")


if __name__ == "__main__":
    main()
