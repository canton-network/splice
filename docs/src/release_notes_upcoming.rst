..
   Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
..
   SPDX-License-Identifier: Apache-2.0

.. NOTE: add your upcoming release notes below this line. They are included in the `release_notes.rst`.

release-notes:: Upcoming

    - SV App

        - The deprecated (in 0.8.0) public ``/v0/dso`` endpoint has been removed.
          Use the public ``/v0/dso`` endpoint in the scan app if you need to fetch DSO info without SV operator credentials.

        - Joining SVs now fetch DSO info during onboarding from a scan instance
          (typically the sponsor's) instead of the sponsor SV app's deprecated public
          ``/v0/dso`` endpoint. The scan is configured via the new ``.joinWithKeyOnboarding.sponsorScanUrl`` Helm value.
          SVs who set the ``.joinWithKeyOnboarding`` key config must set it before upgrading.

    - Helm

        - The SV charts (``splice-sv-node``, ``splice-scan``) now honour ``persistence.user`` and
          ``persistence.bootstrapDatabaseName`` as well, and gain ``persistence.enablePgInitContainer``.

        - All three app charts (``splice-sv-node``, ``splice-scan``, ``splice-validator``) accept an optional
          administrative credential, ``persistence.adminUser`` and ``persistence.adminSecretName`` (secret key
          ``postgresPassword``). When set, the ``pg-init`` container connects as the admin and, idempotently,
          creates or updates ``persistence.user`` as a least-privilege role (``LOGIN``, ``NOCREATEDB``,
          ``NOCREATEROLE``, and ``NOSUPERUSER`` when the admin is a superuser; password taken from
          ``persistence.secretName``), creates the app's database owned by that role or transfers ownership of
          an existing one, and revokes the default public ``CONNECT`` privilege on it (roles with an explicit
          grant keep it). This lets each app run under its own role instead of the shared ``cnadmin``
          superuser, and migrates an existing deployment on the next ``helm upgrade``. Rolling back is
          reverting the values; ``cnadmin`` keeps working against an app-owned database. The pg-init container
          also now checks whether the database exists before trying to create it, so a pre-provisioned
          non-superuser role no longer loops on ``permission denied to create database``. Other roles that
          connect to an app's database (such as the Scan BigQuery replication user) need an explicit
          ``GRANT CONNECT``, because the default public ``CONNECT`` privilege is revoked and reverting the
          values does not restore it. The ``postgres-exporter`` sidecar also connects as the app role and
          therefore reports fewer metrics than as a superuser (e.g. no query text of other sessions).

        - The deprecated `splice-domain` Helm chart has been removed.

    - Scan App

        - Added a new public ``/v0/events/latest-record-time`` endpoint that returns the latest
          record time for which ``/v0/events`` will be able to return events.
