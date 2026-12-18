{{- define "splice-util-lib.secret" -}}
{{- $overrideValue := "" -}}
{{- if .overrides -}}
  {{- if hasKey .overrides .overrideKey -}}
    {{- $overrideValue = index .overrides .overrideKey -}}
  {{- end -}}
{{- end -}}
{{- if $overrideValue -}}
value: {{ $overrideValue | quote }}
{{- else -}}
valueFrom:
  secretKeyRef:
    key: {{ .secretKey }}
    name: {{ .secretName }}
    optional: {{ if hasKey . "optional" }}{{ .optional }}{{ else }}false{{ end }}
{{- end -}}
{{- end -}}
{{- define "splice-util-lib.auth0-env-vars" -}}
{{- $app := .appName }}
{{- $keyName := .keyName }}
{{- $fixedTokens := .fixedTokens }}
{{- $secretName := .secretName | default (printf "splice-app-%s-ledger-api-auth" $keyName) }}
- name: "SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_USER_NAME"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "ledgerApiUser" "secretName" $secretName "secretKey" "ledger-api-user" "optional" false) | indent 2 }}
- name: "SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_AUDIENCE"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "audience" "secretName" $secretName "secretKey" "audience" "optional" false) | indent 2 }}
{{- if .fixedTokens }}
- name: ADDITIONAL_CONFIG_AUTH
  value: |
    _client_credentials_auth_config = null
    _client_credentials_auth_config = {
      type = "static"
      token = ${SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_TOKEN}
    }
- name: "SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_TOKEN"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "token" "secretName" $secretName "secretKey" "token" "optional" false) | indent 2 }}
{{ else }}
- name: "SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_URL"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "url" "secretName" $secretName "secretKey" "url" "optional" false) | indent 2 }}
- name: "SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_CLIENT_ID"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "clientId" "secretName" $secretName "secretKey" "client-id" "optional" false) | indent 2 }}
- name: "SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_CLIENT_SECRET"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "clientSecret" "secretName" $secretName "secretKey" "client-secret" "optional" false) | indent 2 }}
- name: "SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_SCOPE"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "scope" "secretName" $secretName "secretKey" "scope" "optional" true) | indent 2 }}
{{- end }}
{{- end -}}
{{- define "splice-util-lib.auth0-participant-admin-api-env-vars" -}}
{{- $app := .appName }}
{{- $keyName := .keyName }}
{{- $fixedTokens := .fixedTokens }}
{{- $secretName := .secretName | default (printf "splice-app-%s-participant-admin-api-auth" $keyName) }}
{{- if .fixedTokens }}
- name: ADDITIONAL_CONFIG_FIXED_TOKENS_PARTICIPANT_ADMIN_API_AUTH
  value: |
    _participant_client_admin_api_auth_config = null
    _participant_client_admin_api_auth_config = {
      type = "static"
      token = ${SPLICE_APP_{{ $app | upper }}_PARTICIPANT_ADMIN_API_AUTH_TOKEN}
    }
- name: "SPLICE_APP_{{ $app | upper }}_PARTICIPANT_ADMIN_API_AUTH_TOKEN"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "token" "secretName" $secretName "secretKey" "token" "optional" false) | indent 2 }}
{{ else }}
- name: "SPLICE_APP_{{ $app | upper }}_PARTICIPANT_ADMIN_API_AUTH_AUDIENCE"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "audience" "secretName" $secretName "secretKey" "audience" "optional" false) | indent 2 }}
- name: "SPLICE_APP_{{ $app | upper }}_PARTICIPANT_ADMIN_API_AUTH_URL"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "url" "secretName" $secretName "secretKey" "url" "optional" false) | indent 2 }}
- name: "SPLICE_APP_{{ $app | upper }}_PARTICIPANT_ADMIN_API_AUTH_CLIENT_ID"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "clientId" "secretName" $secretName "secretKey" "client-id" "optional" false) | indent 2 }}
- name: "SPLICE_APP_{{ $app | upper }}_PARTICIPANT_ADMIN_API_AUTH_CLIENT_SECRET"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "clientSecret" "secretName" $secretName "secretKey" "client-secret" "optional" false) | indent 2 }}
{{- end }}
{{- end -}}
{{- define "splice-util-lib.auth0-user-env-var" -}}
{{- $app := .appName }}
{{- $keyName := .keyName }}
- name: "SPLICE_APP_{{ $app | upper }}_LEDGER_API_AUTH_USER_NAME"
{{ include "splice-util-lib.secret" (dict "overrides" .secretOverrides "overrideKey" "ledgerApiUser" "secretName" (printf "splice-app-%s-ledger-api-auth" $keyName) "secretKey" "ledger-api-user" "optional" false) | indent 2 }}
{{- end -}}
{{- define "splice-util-lib.additional-env-vars" -}}
{{- range $var := . }}
- name: {{ $var.name }}
  {{- if $var.valueFrom }}
  valueFrom: {{ toYaml $var.valueFrom | nindent 4 }}
  {{- else if $var.value }}
  value: {{ $var.value | quote }}
  {{- end }}
{{- end }}
{{- end }}
{{- define "splice-util-lib.postgres-metrics" -}}
{{- $name := print "pge-" .persistence.postgresName "-" (.persistence.databaseName | replace "_" "-" ) }}
{{- $namespace := .namespace }}
{{- $persistence := .persistence }}
{{- $nodeSelector := .nodeSelector }}
{{- $affinity := .affinity }}
{{- $tolerations := .tolerations }}
{{- $priorityClassName := .priorityClassName }}
apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{ $name }}
  namespace: {{ $namespace }}
  labels:
    app: {{ $name }}
spec:
  replicas: 1
  selector:
    matchLabels:
      app: {{ $name }}
  template:
    metadata:
      labels:
        app: {{ $name }}
    spec:
      {{- include "splice-util-lib.service-account" . | nindent 6 }}
      volumes:
        - name: postgres-password
          secret:
            secretName: {{ $persistence.secretName }}
            items:
              - key: postgresPassword
                path: postgresPassword
      containers:
      - name: postgres-exporter
        image: quay.io/prometheuscommunity/postgres-exporter:v0.19.1
        env:
          - name: DATA_SOURCE_PASS_FILE
            value: /tmp/pwd
          - name: DATA_SOURCE_USER
            value: {{ $persistence.user | default "cnadmin" }}
          - name: DATA_SOURCE_URI
            value: {{ $persistence.host  }}:{{ $persistence.port | default 5432 }}/{{ $.persistence.databaseName }}?sslmode=disable
        command:
          - '/bin/postgres_exporter'
          - '--log.format=json'
        volumeMounts:
          - name: postgres-password
            mountPath: "/tmp/pwd"
            subPath: postgresPassword
            readOnly: true
      initContainers:
      # If postgres is not yet ready, postgres-exporter fails when initializing the collector
      # but never retries nor indicates non-readiness, so we unfortunately need to wait for it
      # to be ready before spinning up postgres-exporter.
      - name: postgres-exporter-init
        image: postgres:18.7-trixie@sha256:2ea8630df176ad090ec92136dee850397c5af8781e4bcf2e4162593691c61bbc
        env:
          - name: PGPASSWORD
{{ include "splice-util-lib.secret" (dict "overrides" $persistence.secretOverrides "overrideKey" "postgresPassword" "secretName" $persistence.secretName "secretKey" "postgresPassword") | indent 12 }}
        command:
          - 'bash'
          - '-c'
          - |
            until errmsg=$(psql -h {{ $persistence.host }} -p {{ $persistence.port }} --username={{ $persistence.user | default "cnadmin" }} --dbname={{ $persistence.databaseName }} -p {{ $persistence.port | default 5432 }} -c 'select 1' 2>&1); do
                echo "Waiting for database {{ $persistence.databaseName }}, at hostname {{ $persistence.host }}, port {{ $persistence.port | default 5432 }} to be accessible. Last error: $errmsg"
                sleep 2;
            done
      {{- with $priorityClassName }}
      priorityClassName: {{ . | quote }}
      {{- end }}
      {{- with $nodeSelector }}
      nodeSelector:
        {{- toYaml . | nindent 8 }}
      {{- end }}
      {{- with $affinity }}
      affinity:
        {{- toYaml . | nindent 8 }}
      {{- end }}
      {{- with $tolerations }}
      tolerations:
        {{- toYaml . | nindent 8 }}
      {{- end }}
---
apiVersion: v1
kind: Service
metadata:
  name: {{ $name }}
  namespace: {{ $namespace }}
  labels:
    app: {{ $name }}
    server: {{ $persistence.host }}
spec:
  ports:
  - name: postgres-metrics
    port: 9187
    protocol: TCP
  selector:
    app: {{ $name }}
---
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  labels:
    release: prometheus-grafana-monitoring
  name: {{ $name }}
  namespace: {{ $namespace }}
spec:
  endpoints:

  - port: postgres-metrics
    interval: 30s

  selector:
    matchLabels:
      app: {{ $name }}

  namespaceSelector:
    matchNames:
    - {{ $namespace }}

  targetLabels:
      - server
{{- end }}
{{- define "splice-util-lib.log-level" }}
- name: LOG_LEVEL_CANTON
  value: {{ .logLevel | default "INFO" }}
- name: LOG_LEVEL_API_REQUEST
  value: {{ .apiRequestLogLevel | default "DEBUG" }}
- name: LOG_LEVEL_STDOUT
  value: {{ .logLevelStdout | default "DEBUG" }}
- name: LOG_IMMEDIATE_FLUSH
  value: {{ .logAsyncFlush | default true | not | quote }}
{{- end }}
{{- define "splice-util-lib.service-account" -}}
automountServiceAccountToken: {{ .automountServiceAccountToken | default false }}
{{- if .serviceAccountName }}
serviceAccountName: {{ .serviceAccountName }}
{{- end }}
{{- end -}}
# See https://helm.sh/docs/chart_best_practices/labels/#standard-labels
{{- define "splice-util-lib.standard-labels" -}}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/name: {{ .app }}
app.kubernetes.io/version: {{ .Chart.AppVersion }}
helm.sh/chart: {{ trunc 63 (printf "%s-%s" .Chart.Name ( .Chart.Version | replace "+" "_" )) }}
{{- end -}}
{{- define "splice-util-lib.default-labels" -}}
app: {{ .app }}
{{ include "splice-util-lib.standard-labels" . }}
{{- with .Values.pod }}
{{- with .labels }}
{{ toYaml . }}
{{- end }}
{{- end }}
{{- end -}}
{{- define "splice-util-lib.render-nested-config" }}
{{- range $key, $value := . }}
{{ $key | kebabcase }} = {{- if kindIs "map" $value }} {
{{- include "splice-util-lib.render-nested-config" $value | trim | nindent 2 }}
}
{{- else }} {{ $value }}
{{- end }}
{{- end -}}
{{- end -}}
{{- define "splice-util-lib.default-annotations" -}}
{{- if (.enableReloader | default false) -}}
reloader.stakater.com/auto: "true"
{{- end -}}
{{- end -}}
{{- define "splice-util-lib.affinity" -}}
{{- if or .enableAntiAffinity .affinity }}
affinity:
  {{- with .affinity }}
    {{- toYaml . | nindent 2 }}
  {{- end }}
  {{- if .enableAntiAffinity }}
  podAntiAffinity:
    requiredDuringSchedulingIgnoredDuringExecution:
      - labelSelector:
          matchExpressions:
            - key: splice-component
              operator: In
              values:
                - {{ .app }}
        topologyKey: kubernetes.io/hostname
        namespaceSelector: { } # search in all namespaces
  {{- end }}
{{- end }}
{{- end -}}

{{/*
pg-init init container shared by the Splice app charts (sv-node, scan, validator).
Params (dict):
  persistence      the chart's .Values.persistence
  name             container name
  securityContexts the chart's .Values.securityContexts (may be nil)
Without persistence.adminUser it only creates the database if it does not exist (connecting as persistence.user).
With persistence.adminUser + adminSecretName it provisions persistence.user as a least-privilege owner of the
database (see pg-init-admin-script).
*/}}
{{- define "splice-util-lib.pg-init" -}}
{{- $p := .persistence -}}
{{- if and $p.adminUser (not $p.adminSecretName) -}}
{{- fail "persistence.adminSecretName must be set when persistence.adminUser is set" -}}
{{- end -}}
{{- if and $p.adminSecretName (not $p.adminUser) -}}
{{- fail "persistence.adminUser must be set when persistence.adminSecretName is set" -}}
{{- end -}}
{{- if and $p.adminUser (eq $p.adminUser $p.user) -}}
{{- fail "persistence.adminUser must differ from persistence.user: the admin role provisions the app role and must not be the app role itself" -}}
{{- end -}}
- name: {{ .name }}
  {{- if .securityContexts }}
  {{- with .securityContexts.containers.persistence }}
  securityContext:
    {{- toYaml . | nindent 4 }}
  {{- end }}
  {{- end }}
  image: {{ $p.initImageName }}
  env:
    - name: PGPASSWORD
      {{- if ($p.secretOverrides).postgresPassword }}
      value: {{ $p.secretOverrides.postgresPassword | quote }}
      {{- else }}
      valueFrom:
        secretKeyRef:
          key: postgresPassword
          name: {{ $p.secretName }}
      {{- end }}
    {{- if $p.adminUser }}
    - name: ADMIN_PGPASSWORD
      valueFrom:
        secretKeyRef:
          key: postgresPassword
          name: {{ $p.adminSecretName }}
    {{- end }}
  command:
    - 'bash'
    - '-c'
    - |
{{- if $p.adminUser }}
{{ include "splice-util-lib.pg-init-admin-script" $p | indent 6 }}
{{- else }}
{{ include "splice-util-lib.pg-init-default-script" $p | indent 6 }}
{{- end }}
{{- end -}}

{{/* Default pg-init: create the database if missing, connecting as persistence.user. */}}
{{- define "splice-util-lib.pg-init-default-script" -}}
DB_TO_CREATE='{{ .databaseName }}'
until db_exists=$(psql -h {{ .host }} -p {{ .port }} --username={{ .user | default "cnadmin" }} --dbname={{ .bootstrapDatabaseName | default "cantonnet" }} -tAc "SELECT 1 FROM pg_database WHERE datname='${DB_TO_CREATE}'" 2>&1); do
  echo "trying to connect to postgres, last error: ${db_exists}";
  sleep 2;
done
if [ "${db_exists}" = "1" ]; then
  echo "Database ${DB_TO_CREATE} already exists. Done."
else
  until errmsg=$(psql -h {{ .host }} -p {{ .port }} --username={{ .user | default "cnadmin" }} --dbname={{ .bootstrapDatabaseName | default "cantonnet" }} -c "create database ${DB_TO_CREATE}" 2>&1); do
    if [[ ${errmsg} == *"already exists"* ]]; then
      echo "Database ${DB_TO_CREATE} already exists. Done."
      break
    fi
    echo "trying to create postgres database ${DB_TO_CREATE}, last error: ${errmsg}";
    sleep 2;
  done
fi
{{- end -}}

{{/*
Admin pg-init: connect as persistence.adminUser and, idempotently,
  1. create role persistence.user if it does not exist yet,
  2. refuse to continue if persistence.user is an existing superuser -- before any ALTER ROLE, so that a
     superuser named by mistake never has its password rotated or its privileges stripped,
  3. update the role with LOGIN NOCREATEDB NOCREATEROLE (and NOSUPERUSER NOREPLICATION NOBYPASSRLS
     when the admin is a superuser; a non-superuser admin cannot set those and creates roles without them anyway),
     drop Cloud SQL's implicit cloudsqlsuperuser membership,
  4. create the database owned by the role, or transfer ownership of an existing one,
  5. set the role's password from PGPASSWORD, but only if the role cannot already log in with it: ALTER ROLE
     ... PASSWORD sends the password in plain text, which ends up in pg_stat_statements (and so in Cloud SQL
     Query Insights) and in the server log if DDL is logged,
  6. transfer ownership of every object in the database the admin may transfer (REASSIGN OWNED is not usable
     when the previous owner is the bootstrap superuser). The function/procedure branch maps prokind 'f'/'p'
     only; aggregates (prokind 'a') are not created by Splice migrations and would need ALTER AGGREGATE,
  7. copy the GRANTs in the default privileges of the previous owners to the role, so that roles such as a
     replication user keep getting access to new tables (REVOKEs in default privileges are not copied),
  8. restrict CONNECT to the role, the admin and the roles that hold a privilege in the database.
Tested against Postgres in tests/test_pg_init.py, with a superuser and a Cloud-SQL-like CREATEROLE/CREATEDB admin.
*/}}
{{- define "splice-util-lib.pg-init-admin-script" -}}
set -euo pipefail
export PGHOST='{{ .host }}' PGPORT='{{ .port }}'
ADMIN_USER='{{ .adminUser }}'
APP_USER='{{ .user }}'
APP_DB='{{ .databaseName }}'
BOOTSTRAP_DB='{{ .bootstrapDatabaseName | default "cantonnet" }}'
APP_PGPASSWORD="${PGPASSWORD}"
if [ "${APP_USER}" = "${ADMIN_USER}" ]; then echo "refusing to provision: persistence.user (${APP_USER}) must differ from persistence.adminUser" >&2; exit 1; fi
if [ -z "${APP_PGPASSWORD}" ]; then echo "refusing to provision: the app password from persistence.secretName is empty" >&2; exit 1; fi
psql_admin() { PGPASSWORD="${ADMIN_PGPASSWORD}" psql -v ON_ERROR_STOP=1 -qAt --username="${ADMIN_USER}" -v app_user="${APP_USER}" -v admin_user="${ADMIN_USER}" -v app_db="${APP_DB}" "$@"; }
until psql_admin --dbname="${BOOTSTRAP_DB}" -c 'select 1' >/dev/null 2>&1; do
  echo "Waiting for postgres at ${PGHOST}:${PGPORT} as ${ADMIN_USER}"; sleep 2
done
echo "Provisioning role ${APP_USER}"
psql_admin --dbname="${BOOTSTRAP_DB}" <<'SQL'
SELECT format('CREATE ROLE %I', :'app_user') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_user')\gexec
SELECT format('DO $x$ BEGIN RAISE EXCEPTION %L; END $x$', 'refusing to continue: role ' || :'app_user' || ' is a superuser')
  WHERE EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_user' AND rolsuper)\gexec
ALTER ROLE :"app_user" WITH LOGIN NOCREATEDB NOCREATEROLE;
SELECT format('ALTER ROLE %I WITH NOSUPERUSER NOREPLICATION NOBYPASSRLS', :'app_user')
  WHERE EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'admin_user' AND rolsuper)\gexec
SELECT format('REVOKE cloudsqlsuperuser FROM %I', :'app_user')
  WHERE EXISTS (SELECT 1 FROM pg_auth_members m JOIN pg_roles g ON g.oid = m.roleid JOIN pg_roles u ON u.oid = m.member
                WHERE g.rolname = 'cloudsqlsuperuser' AND u.rolname = :'app_user')\gexec
SELECT format('GRANT %I TO %I', :'app_user', :'admin_user')
  WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'admin_user' AND rolsuper)\gexec
SQL
echo "Provisioning database ${APP_DB} owned by ${APP_USER}"
psql_admin --dbname="${BOOTSTRAP_DB}" <<'SQL'
SELECT format('CREATE DATABASE %I OWNER %I', :'app_db', :'app_user') WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'app_db')\gexec
ALTER DATABASE :"app_db" OWNER TO :"app_user";
GRANT CONNECT ON DATABASE :"app_db" TO :"app_user", :"admin_user";
SQL
if PGPASSWORD="${APP_PGPASSWORD}" psql -qAt --username="${APP_USER}" --dbname="${APP_DB}" -c 'select 1' >/dev/null 2>&1; then
  echo "${APP_USER} can log in with the password from persistence.secretName, leaving it unchanged"
else
  echo "Setting the password of ${APP_USER}"
  psql_admin --dbname="${BOOTSTRAP_DB}" -v app_password="${APP_PGPASSWORD}" <<'SQL'
ALTER ROLE :"app_user" WITH PASSWORD :'app_password';
SQL
fi
echo "Transferring ownership of existing objects in ${APP_DB} to ${APP_USER} (only those ${ADMIN_USER} may transfer)"
psql_admin --dbname="${APP_DB}" <<'SQL'
-- ALTER ... OWNER TO takes an AccessExclusiveLock; time out rather than block forever, the init container restart is the retry.
SET lock_timeout = '30s';
SELECT format('ALTER SCHEMA %I OWNER TO %I', nspname, :'app_user') FROM pg_namespace
  WHERE nspname NOT IN ('pg_catalog', 'information_schema') AND nspname NOT LIKE 'pg_%'
    AND pg_get_userbyid(nspowner) NOT IN (:'app_user', 'pg_database_owner') AND pg_has_role(:'admin_user', nspowner, 'USAGE')\gexec
SELECT format('ALTER %s %I.%I OWNER TO %I',
              CASE c.relkind WHEN 'S' THEN 'SEQUENCE' WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED VIEW' ELSE 'TABLE' END,
              n.nspname, c.relname, :'app_user')
  FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
  WHERE c.relkind IN ('r', 'p', 'S', 'v', 'm')
    AND n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg_%'
    AND pg_get_userbyid(c.relowner) <> :'app_user' AND pg_has_role(:'admin_user', c.relowner, 'USAGE')
    AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid AND d.deptype = 'e')
    AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid AND d.deptype IN ('a', 'i') AND d.refobjsubid > 0)\gexec
SELECT format('ALTER %s %s OWNER TO %I', CASE p.prokind WHEN 'p' THEN 'PROCEDURE' ELSE 'FUNCTION' END, p.oid::regprocedure, :'app_user')
  FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
  WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg_%'
    AND pg_get_userbyid(p.proowner) <> :'app_user' AND pg_has_role(:'admin_user', p.proowner, 'USAGE')
    AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_proc'::regclass AND d.objid = p.oid AND d.deptype = 'e')\gexec
SELECT format('ALTER TYPE %I.%I OWNER TO %I', n.nspname, t.typname, :'app_user')
  FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
  WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg_%'
    AND t.typtype IN ('e', 'd', 'r') AND pg_get_userbyid(t.typowner) <> :'app_user' AND pg_has_role(:'admin_user', t.typowner, 'USAGE')
    AND NOT EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_type'::regclass AND d.objid = t.oid AND d.deptype = 'e')\gexec
SELECT format('ALTER DEFAULT PRIVILEGES FOR ROLE %I%s GRANT %s ON %s TO %s%s',
              :'app_user',
              CASE WHEN d.defaclnamespace = 0 THEN '' ELSE format(' IN SCHEMA %I', n.nspname) END,
              a.privilege_type,
              CASE d.defaclobjtype WHEN 'r' THEN 'TABLES' WHEN 'S' THEN 'SEQUENCES' WHEN 'f' THEN 'FUNCTIONS'
                                   WHEN 'T' THEN 'TYPES' WHEN 'n' THEN 'SCHEMAS' END,
              CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE quote_ident(pg_get_userbyid(a.grantee)) END,
              CASE WHEN a.is_grantable THEN ' WITH GRANT OPTION' ELSE '' END)
  FROM pg_default_acl d LEFT JOIN pg_namespace n ON n.oid = d.defaclnamespace
  CROSS JOIN LATERAL aclexplode(d.defaclacl) a
  WHERE pg_get_userbyid(d.defaclrole) <> :'app_user' AND pg_has_role(:'admin_user', d.defaclrole, 'USAGE')
    AND a.grantee NOT IN (d.defaclrole, :'app_user'::regrole)\gexec
-- Roles holding a privilege in the database (e.g. a replication user) keep CONNECT when PUBLIC loses it.
SELECT DISTINCT format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), pg_get_userbyid(a.grantee))
  FROM (SELECT nspacl AS acl FROM pg_namespace
          WHERE nspname NOT IN ('pg_catalog', 'information_schema') AND nspname NOT LIKE 'pg_%'
        UNION ALL SELECT c.relacl FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND n.nspname NOT LIKE 'pg_%'
        UNION ALL SELECT defaclacl FROM pg_default_acl) x
  CROSS JOIN LATERAL aclexplode(x.acl) a
  WHERE a.grantee <> 0 AND pg_get_userbyid(a.grantee) NOT IN (:'app_user', :'admin_user')\gexec
SELECT format('REVOKE CONNECT ON DATABASE %I FROM PUBLIC', current_database())\gexec
SQL
echo "Done."
{{- end -}}
