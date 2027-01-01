from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import sqlite3
import subprocess
import tempfile
import zipfile
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

UPSTREAM = "ReceitaFederal/calculadora-rtc-regime-regular"
UPSTREAM_URL = f"https://github.com/{UPSTREAM}.git"
FIRST_RELEASE = "1.7.3"
LEGACY_BASELINE = "v0074"
OFFICIAL_TAG = re.compile(r"v?(\d+)\.(\d+)\.(\d+)")
DATABASE_TAG = re.compile(r"v[0-9]{4}(?:-[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}-[0-9]{2}-[0-9]{2})?")
DATABASE_NAME = "calculadora-pro.db"
DATABASE_ASSET = f"{DATABASE_NAME}.zip"
SOURCE_METADATA = "upstream-release.json"
DATABASE_STATE = Path("state/database.json")
BUILD_INPUTS = ("flyway", "pom.xml", ".mvn", "mvnw", "mvnw.cmd")
MAVEN_ARGS = (
    "--batch-mode",
    "--errors",
    "flyway:migrate",
    "-Dflyway.configFiles=./flyway/flyway-pro.conf",
)


def run(*args: str, cwd: Path | None = None, capture: bool = False) -> str:
    result = subprocess.run(
        args, cwd=cwd, check=True, text=True, encoding="utf-8",
        stdout=subprocess.PIPE if capture else None,
    )
    return result.stdout.strip() if capture else ""


def git(*args: str) -> str:
    return run("git", *args, capture=True)


def gh_json(*args: str) -> Any:
    return json.loads(run("gh", *args, capture=True))


def version_key(tag: str) -> tuple[int, ...]:
    match = OFFICIAL_TAG.fullmatch(tag)
    if match is None:
        raise ValueError(f"Tag oficial fora do formato esperado: {tag}")
    return tuple(int(part) for part in match.groups())


def upstream_releases() -> list[dict]:
    pages = gh_json("api", "--paginate", "--slurp", f"repos/{UPSTREAM}/releases?per_page=100")
    releases = [
        release for page in pages for release in page
        if not release["draft"] and not release["prerelease"]
        and version_key(release["tag_name"]) >= version_key(FIRST_RELEASE)
    ]
    return sorted(releases, key=lambda release: version_key(release["tag_name"]))


def tag_commit(tag: str) -> str | None:
    if not git("tag", "--list", tag):
        return None
    return git("rev-parse", f"refs/tags/{tag}^{{commit}}")


def save_json(path: Path, value: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def write_commit(message: str, *paths: str) -> None:
    git("add", "--", *paths)
    git("commit", "-m", message)


def sync_source() -> None:
    remote_refs = {}
    for line in git("ls-remote", "--tags", UPSTREAM_URL).splitlines():
        sha, ref = line.split()
        remote_refs[ref] = sha
    for release in upstream_releases():
        tag = release["tag_name"]
        ref = f"refs/tags/{tag}"
        upstream_sha = remote_refs.get(f"{ref}^{{}}", remote_refs.get(ref))
        if upstream_sha is None:
            raise RuntimeError(f"A tag oficial {tag} não foi encontrada no Git da Receita.")
        metadata = {
            "repository": UPSTREAM,
            "tag": tag,
            "sha": upstream_sha,
            "published_at": release["published_at"],
            "url": release["html_url"],
        }
        if tag_commit(tag):
            existing = json.loads(git("show", f"{ref}:{SOURCE_METADATA}"))
            if existing["repository"] != UPSTREAM or existing["sha"] != upstream_sha:
                raise RuntimeError(f"A origem registrada da tag {tag} diverge do release da Receita.")
            print(f"Código {tag} já importado.", flush=True)
            continue

        git("fetch", "--no-tags", UPSTREAM_URL, ref)
        if git("rev-parse", "FETCH_HEAD^{commit}") != upstream_sha:
            raise RuntimeError(f"A tag oficial {tag} mudou durante a importação.")

        # Insere a árvore oficial sob source/ com os modos e caminhos originais.
        git("rm", "-r", "-f", "--ignore-unmatch", "--", "source")
        git("read-tree", f"--prefix=source/", f"{upstream_sha}^{{tree}}")
        git("restore", "--worktree", "--", "source")
        save_json(Path(SOURCE_METADATA), metadata)
        write_commit(f"Importa Calculadora RTC {tag} da Receita Federal", SOURCE_METADATA)
        if git("rev-parse", "HEAD:source") != git("rev-parse", f"{upstream_sha}^{{tree}}"):
            raise RuntimeError(f"A árvore importada não corresponde à árvore oficial de {tag}.")
        git("tag", tag)
        git("push", "--atomic", "origin", "HEAD:refs/heads/main", ref)
        print(f"Código {tag} publicado.", flush=True)


def name_sql(identifier: str) -> str:
    return '"' + identifier.replace('"', '""') + '"'


def database_info(path: Path) -> tuple[str, str]:
    """Return the RTC version and a fingerprint of the schema and stored values."""
    fingerprint = hashlib.sha256()
    with closing(sqlite3.connect(f"{path.resolve().as_uri()}?mode=ro", uri=True)) as connection:
        if connection.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
            raise RuntimeError(f"SQLite inválido: {path}")
        row = connection.execute(
            "SELECT VRBD_VERSAO_BASE_DADO FROM VERSAO_BASE_DADO ORDER BY VRBD_ID DESC LIMIT 1"
        ).fetchone()
        if not row or not isinstance(row[0], str) or not re.fullmatch(r"V[0-9]{4}", row[0]):
            raise RuntimeError(f"Versão inválida em VERSAO_BASE_DADO: {row}")
        schema = connection.execute(
            """SELECT type, name, sql FROM sqlite_schema
               WHERE sql IS NOT NULL
                 AND substr(name, 1, 7) != 'sqlite_'
                 AND lower(tbl_name) != 'flyway_schema_history'
               ORDER BY type, name COLLATE BINARY"""
        ).fetchall()
        for kind, name, ddl in schema:
            ddl = ddl.replace("\r\n", "\n")
            fingerprint.update(repr(("schema", kind, name, ddl)).encode("utf-8") + b"\n")
            if kind != "table":
                continue
            table = name_sql(name)
            columns = [
                name_sql(column[1])
                for column in connection.execute(f"PRAGMA table_xinfo({table})")
                if column[6] != 1
                # As migrações antigas preenchem a data do registro com datetime('now').
                and (name.upper(), column[1].upper()) != ("VERSAO_BASE_DADO", "VRBD_DATA")
            ]
            order = ", ".join(f"typeof({column}), {column} COLLATE BINARY" for column in columns)
            records = connection.execute(f"SELECT {', '.join(columns)} FROM {table} ORDER BY {order}")
            for record in records:
                fingerprint.update(repr(record).encode("utf-8") + b"\n")
    return row[0].lower(), fingerprint.hexdigest()


def database_inputs(tag: str) -> str:
    tree = git("ls-tree", f"refs/tags/{tag}:source", "--", *BUILD_INPUTS)
    return hashlib.sha256(tree.encode()).hexdigest()


def build_database(project: Path) -> Path:
    path = project / "calculadora" / "db" / DATABASE_NAME
    if path.exists():
        raise RuntimeError(f"A geração exige um banco novo: {path}")
    path.parent.mkdir(parents=True, exist_ok=True)
    launcher = ("cmd.exe", "/d", "/c", "mvnw.cmd") if os.name == "nt" else ("bash", "./mvnw")
    run(*launcher, *MAVEN_ARGS, cwd=project)
    if not path.is_file():
        raise RuntimeError(f"Flyway não gerou o banco esperado em {path}.")
    return path


def download_database(repository: str, tag: str, directory: Path) -> Path:
    run("gh", "release", "download", tag, "--repo", repository, "--pattern", DATABASE_ASSET,
        "--dir", str(directory))
    with zipfile.ZipFile(directory / DATABASE_ASSET) as archive:
        matches = [member for member in archive.namelist() if Path(member).name == DATABASE_NAME]
        if len(matches) != 1:
            raise RuntimeError(f"A release {tag} deve conter exatamente um {DATABASE_NAME}.")
        path = directory / DATABASE_NAME
        with archive.open(matches[0]) as source, path.open("wb") as target:
            shutil.copyfileobj(source, target)
    return path


def database_release_name(version: str, source_commit: str, published_at: str) -> str:
    existing = tag_commit(version)
    if existing is None or existing == source_commit:
        return version
    timestamp = datetime.fromisoformat(published_at).astimezone(timezone.utc).strftime("%Y-%m-%dT%H-%M-%S")
    tag = f"{version}-{timestamp}"
    if tag_commit(tag) not in (None, source_commit):
        raise RuntimeError(f"A tag de banco {tag} já aponta para outro release oficial.")
    return tag


def mirror_releases(repository: str) -> dict[str, dict]:
    pages = gh_json("api", "--paginate", "--slurp", f"repos/{repository}/releases?per_page=100")
    return {release["tag_name"]: release for page in pages for release in page}


def publish_database(
    repository: str, version: str, database: Path, fingerprint: str,
    source_commit: str, metadata: dict, directory: Path,
) -> str:
    tag = database_release_name(version, source_commit, metadata["published_at"])
    release = mirror_releases(repository).get(tag)
    if release and not release["draft"]:
        # A execução anterior pode ter publicado o release sem salvar o estado.
        published_dir = directory / "published"
        published_dir.mkdir()
        published = download_database(repository, tag, published_dir)
        if database_info(published) != (version, fingerprint):
            raise RuntimeError(f"O banco já publicado em {tag} diverge do banco gerado.")
        return tag

    if tag_commit(tag) is None:
        git("tag", tag, source_commit)
        git("push", "origin", f"refs/tags/{tag}")
    archive = directory / DATABASE_ASSET
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED) as output:
        output.write(database, arcname=DATABASE_NAME)

    if not release:
        notes = (
            f"Banco SQLite gerado pelas migrações de {metadata['url']}.\n\n"
            f"Commit oficial: {metadata['sha']}\n"
            f"Versão interna: {version}\n"
        )
        run("gh", "release", "create", tag, "--repo", repository, "--verify-tag",
            "--draft", "--title", f"Banco da Calculadora RTC {tag}", "--notes", notes)
    run("gh", "release", "upload", tag, str(archive), "--repo", repository, "--clobber")
    run("gh", "release", "edit", tag, "--repo", repository, "--draft=false", "--latest=false")
    print(f"Banco {tag} publicado a partir de {metadata['tag']}.", flush=True)
    return tag


def export_source(tag: str, directory: Path) -> None:
    archive = directory / "source.zip"
    git("-c", "core.autocrlf=false", "archive", "--format=zip", f"--output={archive}", f"refs/tags/{tag}:source")
    with zipfile.ZipFile(archive) as source:
        source.extractall(directory / "project")


def sync_database(repository: str) -> None:
    state = json.loads(DATABASE_STATE.read_text(encoding="utf-8")) if DATABASE_STATE.is_file() else {}
    last_fingerprint = state.get("database_fingerprint")
    last_database_tag = state.get("database_tag", LEGACY_BASELINE)
    if not DATABASE_TAG.fullmatch(last_database_tag):
        raise ValueError(f"Tag de banco ilegível no estado: {last_database_tag}")
    previous_input = state.get("inputs_sha256")
    previous_source = state.get("source_tag")
    tags = sorted(
        (tag for tag in git("tag", "--list").splitlines() if OFFICIAL_TAG.fullmatch(tag)),
        key=version_key,
    )
    for tag in tags:
        if previous_source and version_key(tag) <= version_key(previous_source):
            continue
        inputs = database_inputs(tag)
        if inputs != previous_input:
            with tempfile.TemporaryDirectory(prefix="rtc-database-") as temporary:
                directory = Path(temporary)
                if last_fingerprint is None:
                    baseline = download_database(repository, last_database_tag, directory)
                    _, last_fingerprint = database_info(baseline)

                export_source(tag, directory)
                database = build_database(directory / "project")
                version, fingerprint = database_info(database)
                if previous_source is None and tag == FIRST_RELEASE:
                    if version != LEGACY_BASELINE:
                        raise RuntimeError(f"A base histórica {tag} gerou {version}; esperado {LEGACY_BASELINE}.")
                    if fingerprint != last_fingerprint:
                        # A migração usa 1.7.3 como base de código e conserva o banco
                        # histórico do ERP até a primeira versão oficial seguinte.
                        inputs = None
                        print(f"{tag}: base de código registrada; banco publicado {last_database_tag} preservado.", flush=True)
                elif fingerprint != last_fingerprint:
                    metadata = json.loads(git("show", f"refs/tags/{tag}:{SOURCE_METADATA}"))
                    source_commit = git("rev-parse", f"refs/tags/{tag}^{{commit}}")
                    last_database_tag = publish_database(
                        repository, version, database, fingerprint, source_commit, metadata, directory,
                    )
                    last_fingerprint = fingerprint
                else:
                    print(f"{tag}: banco equivalente a {last_database_tag}.", flush=True)
        else:
            print(f"{tag}: insumos do Flyway sem alterações.", flush=True)

        save_json(DATABASE_STATE, {
            "source_tag": tag,
            "inputs_sha256": inputs,
            "database_tag": last_database_tag,
            "database_fingerprint": last_fingerprint,
        })
        write_commit(f"Registra avaliação do banco RTC em {tag}", DATABASE_STATE.as_posix())
        git("push", "origin", "HEAD:refs/heads/main")
        previous_input = inputs
        previous_source = tag


def main() -> None:
    parser = argparse.ArgumentParser()
    subparsers = parser.add_subparsers(dest="mode", required=True)
    subparsers.add_parser("source")
    database = subparsers.add_parser("database")
    database.add_argument("--repository", required=True)
    build = subparsers.add_parser("build-database")
    build.add_argument("project", type=Path)
    inspect = subparsers.add_parser("inspect-database")
    inspect.add_argument("path", type=Path)
    args = parser.parse_args()
    if args.mode == "source":
        sync_source()
    elif args.mode == "database":
        sync_database(args.repository)
    else:
        path = build_database(args.project.resolve()) if args.mode == "build-database" else args.path
        version, fingerprint = database_info(path)
        print(json.dumps({"path": str(path), "version": version, "fingerprint": fingerprint}))


if __name__ == "__main__":
    main()
