# Copyright © Splice contributors

"""Run the pg-init init container of splice-util-lib against a real Postgres.

helm unittest only checks what the chart renders; these tests render the init container with
`helm template` and run its script with bash and psql, as the container does.

Needs `helm`, `psql` and a Postgres superuser given as PG_INIT_TEST_DSN, e.g.
`docker run -d -p 5432:5432 -e POSTGRES_PASSWORD=postgres postgres:18` and
PG_INIT_TEST_DSN=postgresql://postgres:postgres@localhost:5432/postgres. Skipped without it,
except in CI, where it fails instead.
"""

import json
import os
import shutil
import subprocess
import tempfile
import unittest
import uuid
from pathlib import Path
from typing import Any, ClassVar, override
from urllib.parse import unquote, urlparse

import yaml

UTIL_LIB = Path(__file__).resolve().parent.parent
DSN = os.environ.get("PG_INIT_TEST_DSN")
APP_PASSWORD = "app-password"
ADMIN_PASSWORD = "admin-password"
REPLICATOR_PASSWORD = "replicator-password"
OTHER_PASSWORD = "other-password"

# Objects of every kind the ownership transfer handles, created by the admin before the switch,
# plus the grants bigquery-cloudsql.sh gives its replication user.
POPULATE_SQL = """
CREATE SCHEMA app;
SET search_path = app;
CREATE TABLE flyway_schema_history (installed_rank int PRIMARY KEY, version text);
CREATE TABLE t1 (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, x text);
CREATE TABLE t2 (id bigserial PRIMARY KEY, y text);
CREATE SEQUENCE s1;
CREATE VIEW v1 AS SELECT * FROM t1;
CREATE MATERIALIZED VIEW mv1 AS SELECT * FROM t2;
CREATE FUNCTION f1(int) RETURNS int LANGUAGE sql AS 'SELECT $1';
CREATE PROCEDURE p1() LANGUAGE sql AS 'SELECT 1';
CREATE TYPE e1 AS ENUM ('a', 'b');
CREATE DOMAIN d1 AS int;
CREATE TABLE pt (k int, v text) PARTITION BY RANGE (k);
CREATE TABLE pt_1 PARTITION OF pt FOR VALUES FROM (0) TO (100);
GRANT USAGE ON SCHEMA app TO {replicator};
GRANT SELECT ON ALL TABLES IN SCHEMA app TO {replicator};
ALTER DEFAULT PRIVILEGES IN SCHEMA app GRANT SELECT ON TABLES TO {replicator};
CREATE PUBLICATION {publication} FOR TABLE t1;
"""

# Objects in user schemas that the app role does not own.
NOT_OWNED_SQL = """
SELECT count(*) FROM (
  SELECT 1 FROM pg_namespace WHERE {user_schema}
    AND pg_get_userbyid(nspowner) NOT IN ('{app}', 'pg_database_owner')
  UNION ALL SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE {user_schema} AND pg_get_userbyid(c.relowner) <> '{app}'
  UNION ALL SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE {user_schema} AND pg_get_userbyid(p.proowner) <> '{app}'
  UNION ALL SELECT 1 FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
    WHERE {user_schema} AND pg_get_userbyid(t.typowner) <> '{app}'
) x
"""
USER_SCHEMA = "nspname NOT LIKE 'pg\\_%' AND nspname <> 'information_schema'"


class PgInitFailed(Exception):
    pass


def render(persistence: dict[str, Any]) -> dict[str, Any]:
    """Render splice-util-lib.pg-init with the given persistence values and return the init container."""
    with tempfile.TemporaryDirectory() as tmp:
        chart = Path(tmp) / "chart"
        lib = chart / "charts" / "splice-util-lib"
        shutil.copytree(UTIL_LIB / "templates", lib / "templates")
        (lib / "Chart.yaml").write_text(
            "apiVersion: v2\nname: splice-util-lib\ntype: library\nversion: 0.0.0\n"
        )
        (chart / "Chart.yaml").write_text("apiVersion: v2\nname: pg-init-test\nversion: 0.0.0\n")
        (chart / "templates").mkdir()
        (chart / "templates" / "pod.yaml").write_text(
            "apiVersion: v1\nkind: Pod\nmetadata:\n  name: pg-init-test\nspec:\n"
            "  containers: []\n"
            "  initContainers:\n"
            '    {{- include "splice-util-lib.pg-init" (dict "persistence" .Values.persistence'
            ' "name" "pg-init" "securityContexts" nil) | nindent 4 }}\n'
        )
        result = subprocess.run(
            ["helm", "template", "pg-init-test", str(chart),
             "--set-json", f"persistence={json.dumps(persistence)}"],
            capture_output=True, text=True,
        )
    if result.returncode != 0:
        raise PgInitFailed(result.stderr)
    pod = yaml.safe_load(result.stdout)
    container: dict[str, Any] = pod["spec"]["initContainers"][0]
    return container


@unittest.skipUnless(DSN or os.environ.get("CI"), "PG_INIT_TEST_DSN is not set")
class PgFixture(unittest.TestCase):
    """Per-test roles and database names (roles are cluster-wide), and helpers. No tests of its own."""

    admin_is_superuser: ClassVar[bool] = False
    host: ClassVar[str]
    port: ClassVar[int]
    superuser: ClassVar[str]
    superuser_password: ClassVar[str]

    @classmethod
    @override
    def setUpClass(cls) -> None:
        if not DSN:
            raise AssertionError("PG_INIT_TEST_DSN must be set in CI")
        url = urlparse(DSN)
        cls.host = url.hostname or "localhost"
        cls.port = url.port or 5432
        cls.superuser = unquote(url.username or "postgres")
        cls.superuser_password = unquote(url.password or "")
        # The password tests need a server that checks passwords. initdb, and so the postgres image,
        # trusts connections from 127.0.0.1 unless it is run with --auth-host.
        wrong_password = subprocess.run(
            ["psql", "-qAt", "-h", cls.host, "-p", str(cls.port), "-U", cls.superuser, "-d", "postgres",
             "-c", "select 1"],
            capture_output=True, text=True, timeout=60,
            env={**os.environ, "PGPASSWORD": f"not-{cls.superuser_password}", "PGPASSFILE": os.devnull},
        )
        if wrong_password.returncode == 0:
            raise AssertionError(
                f"Postgres at {cls.host}:{cls.port} accepts a wrong password; initialize it with"
                " POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256"
            )

    @override
    def setUp(self) -> None:
        suffix = uuid.uuid4().hex[:8]
        self.admin = f"admin_{suffix}"
        self.app = f"app_{suffix}"
        self.replicator = f"replicator_{suffix}"
        self.other = f"other_{suffix}"
        self.db = f"app_db_{suffix}"
        self.publication = f"pub_{suffix}"
        if self.admin_is_superuser:
            admin_attributes = "SUPERUSER"
        else:
            # Cloud SQL's default user: CREATEROLE and CREATEDB through cloudsqlsuperuser, not a superuser.
            self.sql(
                "SELECT 'CREATE ROLE cloudsqlsuperuser NOLOGIN CREATEDB CREATEROLE'"
                " WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'cloudsqlsuperuser')\\gexec"
            )
            admin_attributes = "CREATEDB CREATEROLE IN ROLE cloudsqlsuperuser"
        self.sql(
            f"CREATE ROLE {self.admin} LOGIN PASSWORD '{ADMIN_PASSWORD}' {admin_attributes};"
            f"CREATE ROLE {self.replicator} LOGIN PASSWORD '{REPLICATOR_PASSWORD}';"
            f"CREATE ROLE {self.other} LOGIN PASSWORD '{OTHER_PASSWORD}';"
        )
        self.addCleanup(self.drop_all)

    def drop_all(self) -> None:
        self.sql(f"DROP DATABASE IF EXISTS {self.db} WITH (FORCE)")
        self.sql(f"DROP ROLE IF EXISTS {self.app}, {self.replicator}, {self.other}, {self.admin}")

    def psql(self, sql: str, user: str, password: str, db: str = "postgres") -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ["psql", "-v", "ON_ERROR_STOP=1", "-qAt", "-h", self.host, "-p", str(self.port),
             "-U", user, "-d", db],
            input=sql, capture_output=True, text=True, timeout=60,
            env={**os.environ, "PGPASSWORD": password, "PGOPTIONS": "-c client_min_messages=warning"},
        )

    def sql(self, sql: str, db: str = "postgres") -> str:
        """Run sql as the superuser and return its output."""
        result = self.psql(sql, self.superuser, self.superuser_password, db)
        if result.returncode != 0:
            raise AssertionError(f"psql failed: {result.stderr}")
        return result.stdout.strip()

    def as_role(self, user: str, password: str, sql: str) -> subprocess.CompletedProcess[str]:
        return self.psql(sql, user, password, self.db)

    def persistence(self, **overrides: str) -> dict[str, Any]:
        return {
            "host": self.host,
            "port": self.port,
            "databaseName": self.db,
            "bootstrapDatabaseName": "postgres",
            "user": self.app,
            "secretName": "app-secret",
            "adminUser": self.admin,
            "adminSecretName": "admin-secret",
            "initImageName": "postgres:18",
            **overrides,
        }

    def run_init(self, app_password: str = APP_PASSWORD, **overrides: str) -> str:
        """Run the rendered pg-init script as the container would; return its output."""
        container = render(self.persistence(**overrides))
        self.assertEqual(container["command"][:2], ["bash", "-c"])
        env = {"PATH": os.environ["PATH"], "PGPASSWORD": app_password, "ADMIN_PGPASSWORD": ADMIN_PASSWORD}
        result = subprocess.run(
            ["bash", "-c", container["command"][2]], env=env, capture_output=True, text=True, timeout=120
        )
        if result.returncode != 0:
            raise PgInitFailed(result.stdout + result.stderr)
        return result.stdout

    def populate(self) -> None:
        """Create the app database with objects owned by the admin, as before the switch to per-app roles."""
        self.assert_succeeds(self.psql(f"CREATE DATABASE {self.db}", self.admin, ADMIN_PASSWORD))
        sql = POPULATE_SQL.format(replicator=self.replicator, publication=self.publication)
        result = self.psql(sql, self.admin, ADMIN_PASSWORD, self.db)
        self.assertEqual(result.returncode, 0, result.stderr)

    def rolpassword(self) -> str:
        return self.sql(f"SELECT rolpassword FROM pg_authid WHERE rolname = '{self.app}'")

    def assert_succeeds(self, result: subprocess.CompletedProcess[str], output: str = "") -> None:
        self.assertEqual(result.returncode, 0, result.stderr)
        if output:
            self.assertEqual(result.stdout.strip(), output)

    def assert_least_privilege_owner(self) -> None:
        self.assertEqual(
            self.sql(
                f"SELECT rolsuper, rolcreatedb, rolcreaterole, rolcanlogin FROM pg_roles WHERE rolname = '{self.app}'"
            ),
            "f|f|f|t",
        )
        self.assertEqual(
            self.sql(f"SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = '{self.db}'"), self.app
        )
        self.assertEqual(self.sql(NOT_OWNED_SQL.format(user_schema=USER_SCHEMA, app=self.app), self.db), "0")
        self.assertEqual(
            self.sql("SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = 'public'", self.db),
            "pg_database_owner",
        )
        self.assertIn("permission denied", self.as_role(self.app, APP_PASSWORD, "CREATE DATABASE nope").stderr)
        self.assertIn("CONNECT", self.as_role(self.other, OTHER_PASSWORD, "SELECT 1").stderr)


class AdminPgInitTests(PgFixture):
    """pg-init with adminUser: provision persistence.user as the least-privilege owner of the database."""

    def test_fresh_database(self) -> None:
        self.assertIn("Setting the password", self.run_init())
        self.assert_least_privilege_owner()
        self.assert_succeeds(
            self.as_role(self.app, APP_PASSWORD, "CREATE TABLE t (id int); INSERT INTO t VALUES (1); SELECT count(*) FROM t"),
            "1",
        )

    def test_existing_database(self) -> None:
        self.populate()
        self.run_init()
        self.assert_least_privilege_owner()
        self.assert_succeeds(
            self.as_role(
                self.app, APP_PASSWORD,
                "SET search_path = app; INSERT INTO t1 (x) VALUES ('a'); INSERT INTO t2 (y) VALUES ('b');"
                " SELECT nextval('s1'); REFRESH MATERIALIZED VIEW mv1; ALTER TABLE t1 ADD COLUMN z int;"
                " CALL p1(); CREATE TABLE t3 (id int); INSERT INTO t3 VALUES (1);",
            )
        )
        # The replicator keeps CONNECT and gets SELECT on a table the app created after the switch.
        self.assert_succeeds(self.as_role(self.replicator, REPLICATOR_PASSWORD, "SELECT count(*) FROM app.t3"), "1")
        # The admin can still change the publication on tables the app now owns.
        self.assert_succeeds(
            self.as_role(self.admin, ADMIN_PASSWORD, f"ALTER PUBLICATION {self.publication} SET TABLE app.t1, app.t3")
        )

    def test_rerun_does_not_resend_the_password(self) -> None:
        self.populate()
        self.run_init()
        password = self.rolpassword()
        # Setting a password again stores a new SCRAM salt, so an unchanged rolpassword shows it was not sent.
        self.assertIn("leaving it unchanged", self.run_init())
        self.assertEqual(self.rolpassword(), password)
        self.assert_least_privilege_owner()

    def test_password_rotation(self) -> None:
        self.run_init()
        self.assertIn("Setting the password", self.run_init(app_password="rotated"))
        self.assert_succeeds(self.as_role(self.app, "rotated", "SELECT 1"), "1")

    def test_refuses_a_superuser_app_role(self) -> None:
        self.sql(f"CREATE ROLE {self.app} LOGIN SUPERUSER PASSWORD 'unchanged'")
        with self.assertRaisesRegex(PgInitFailed, "is a superuser"):
            self.run_init()
        self.assertEqual(self.sql(f"SELECT rolsuper FROM pg_roles WHERE rolname = '{self.app}'"), "t")
        self.assert_succeeds(self.psql("SELECT 1", self.app, "unchanged"), "1")

    def test_refuses_the_admin_as_app_role(self) -> None:
        with self.assertRaisesRegex(PgInitFailed, "adminUser must differ"):
            render(self.persistence(user=self.admin))


class SuperuserAdminTest(AdminPgInitTests):
    admin_is_superuser = True


class CloudSqlLikeAdminTest(AdminPgInitTests):
    admin_is_superuser = False


class DefaultPgInitTest(PgFixture):
    """pg-init without adminUser: create the database if missing, connecting as persistence.user."""

    def run_default_init(self) -> None:
        self.run_init(app_password=ADMIN_PASSWORD, adminUser="", adminSecretName="", user=self.admin)

    def test_creates_a_missing_database(self) -> None:
        self.run_default_init()
        self.assertEqual(self.sql(f"SELECT count(*) FROM pg_database WHERE datname = '{self.db}'"), "1")
        self.run_default_init()

    def test_existing_database_with_a_role_that_cannot_create_databases(self) -> None:
        self.populate()
        self.sql(f"ALTER ROLE {self.admin} NOCREATEDB")
        self.run_default_init()


del AdminPgInitTests  # only run it through the subclasses that set admin_is_superuser

if __name__ == "__main__":
    unittest.main()
