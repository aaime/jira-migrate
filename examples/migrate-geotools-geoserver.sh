#!/usr/bin/env bash
#
# Multi-repository migration: GeoTools and GeoServer Jira projects to GitHub Issues.
#
# The two projects cross-reference each other (a GEOS ticket links a GEOT one and
# vice versa), so neither can fully relink on its own first pass. The order is:
#
#   1. import GeoTools  - GEOS- references stay as placeholders (GeoServer not migrated yet)
#   2. import GeoServer - GEOT- references resolve live, since GeoTools already exists
#   3. relink GeoTools  - now that GeoServer exists, resolve the placeholders left in step 1
#
# No JIRA.xml files: both exports are fetched directly from Jira (JIRA_EMAIL/JIRA_TOKEN),
# paging the legacy XML view 1000 issues at a time. Every stage is idempotent, so a stage
# that dies mid-run is recovered by re-running this script.

set -euo pipefail

JAR=target/jira-migrate.jar

# --- credentials, shared by both projects (edit or export before running) ---
export JIRA_BASE_URL=${JIRA_BASE_URL:-https://osgeo-org.atlassian.net}
export GITHUB_TOKEN=${GITHUB_TOKEN:?set GITHUB_TOKEN (PAT with repo scope)}
export JIRA_EMAIL=${JIRA_EMAIL:?set JIRA_EMAIL (needed to fetch the export directly)}
export JIRA_TOKEN=${JIRA_TOKEN:?set JIRA_TOKEN}
export GITHUB_ORG=${GITHUB_ORG:-geoserver} # org whose members seed login guesses

# --- per-project targets (point at throwaway repos first, then the real ones); owner/repo form required ---
GEOTOOLS_REPO=aaime/gt-migration-test
GEOSERVER_REPO=aaime/gs-migration-test

geotools() {
    export JIRA_MIGRATE_WORK=work-geotools
    export GITHUB_OWNER=${GEOTOOLS_REPO%/*}
    export GITHUB_REPO=${GEOTOOLS_REPO#*/}
}

geoserver() {
    export JIRA_MIGRATE_WORK=work-geoserver
    export GITHUB_OWNER=${GEOSERVER_REPO%/*}
    export GITHUB_REPO=${GEOSERVER_REPO#*/}
}

run() { echo "+ java -jar $JAR $*" >&2; java -jar "$JAR" "$@"; }

echo "=== 1/3 GeoTools: export, users, attachments, import ==="
geotools
run export --project GEOT
run map-users
# Review work-geotools/users.yml and set confirmed: true before importing if you
# want @mentions; --skip-mentions below migrates with plain display names instead.
run upload-attachments
run import --skip-mentions --project-repo GEOS="$GEOSERVER_REPO"

echo "=== 2/3 GeoServer: export, users, attachments, import ==="
geoserver
run export --project GEOS
run map-users
run upload-attachments
# GeoTools already exists, so GEOT- references resolve in this same run.
run import --skip-mentions --project-repo GEOT="$GEOTOOLS_REPO"

echo "=== 3/3 GeoTools: relink now that GeoServer exists ==="
geotools
# No re-import: patches only the GEOS- placeholders left in step 1.
run relink --project-repo GEOS="$GEOSERVER_REPO"

echo "=== done ==="
