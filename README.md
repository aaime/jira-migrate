# jira-migrate

Migrates the GeoServer **GEOS** Jira project (`osgeo-org.atlassian.net`) to
GitHub Issues, preserving descriptions, comments, attachments, reporters, dates,
and cross-references. The tool exports to disk first and runs in restartable
stages, so a large migration can stop and resume without losing work or
re-doing it.

The original Jira id is kept in every issue **title** (`GEOS-1234: summary`).
GitHub issue numbers cannot match the GEOS ids (the number counter is shared
with pull requests and has long moved past them), so no attempt is made to align
them.

## How it works

The migration is a pipeline of stages, each writing to a work directory on disk.
Every stage is idempotent: it records what it finished in a ledger and skips that
work on a re-run, so a crash or a rate-limit pause is recovered by simply running
the stage again.

1. **export** - parse the Jira bulk XML export into one JSON file per ticket,
   plus an accountid -> display name directory. Streaming, so a multi-gigabyte
   export never loads fully into memory. Optionally restricted to a numeric id
   range with `--range`, and to excluding a Jira issue security level (e.g.
   `Vulnerability`) with `--exclude-security-level`, so restricted tickets are
   never even written to disk. If no `<bulk-xml>` file is given, the tool fetches
   the project directly from Jira instead (see below), in which case each
   ticket's Jira "Web Links" are also fetched and added to the migrated issue
   body under a **Links** heading (the bulk XML view does not carry them at all).
2. **map-users** - seed `users.yml` with every Jira account and, optionally,
   guess GitHub logins by matching display names against GitHub org members.
   Guesses are unconfirmed; you confirm them by hand before importing.
3. **upload-attachments** - download each attachment and re-host it as an asset
   of a single archive GitHub release, recording the download URL. Runs 6
   uploads concurrently (attachments have no ordering dependency on each
   other); two attachments that happen to sanitize to the same asset name are
   grouped up front and always uploaded on the same thread, so they can never
   race each other.
4. **import** - create labels (color-coded by category - see below), then
   import each ticket via the
   GitHub Issue Import API. This API suppresses watcher notifications and
   backdates issues to their original Jira date. Runs 6 imports concurrently;
   import order carries no correctness dependency, since a cross-reference to
   a ticket not yet imported (a genuine forward reference, a sibling still in
   flight, or a ticket belonging to another Jira project entirely - see
   "Cross-project references" below) always renders with a placeholder that a
   final pass relinks once it resolves. With `--post-jira-breadcrumb`, also
   posts a one-line "migrated to GitHub" comment back on each original Jira
   issue (once; a rerun does not repeat it), so anyone still browsing or
   searching the old Jira project during the transition finds the new issue.

A `preview GEOS-1234` command prints the Markdown a ticket would produce, for
eyeballing conversions without touching GitHub.

A `relink` command re-runs the relink pass on its own, without re-importing
anything - use it to pick up references that could not resolve during
`import` (typically a cross-project reference to a project that had not been
migrated yet). It checks every migrated issue whose Jira ticket links another
migrated ticket, and replaces both relink placeholders and Jira browse links
left by an earlier run. The issue's own "Migrated from" Jira link stays.

A `refresh GEOS-1234 GEOS-1235 ...` command converts the listed tickets again
and updates the body and comments of their issues, for example after a fix in
the conversion. Pass the same `--skip-mentions` and `--project-repo` options
as the import: without them, names turn into @mentions and cross-project links
go back to Jira. Refresh skips an issue whose title does not start with the
ticket key, or whose number of comments differs from the export, so comments
added on GitHub are never overwritten. Edits made on GitHub to the body or to
an imported comment are overwritten.

## Cross-project references

Jira tickets often cross-reference another project (e.g. a GeoServer ticket
linking to a GeoTools one). Pass `--project-repo <PREFIX>=<owner/repo>` to
`import` and `relink` (repeatable, one per external project) to resolve these
live against that project's GitHub repo, e.g.:

```
import --project-repo GEOT=osgeo/geotools-issues
```

There is no stored ticket-to-issue map and no import-order dependency between
the two projects: a reference to a project in this list is always rendered as
a placeholder first, then resolved by searching the target repo for an issue
titled `GEOT-1234: ...`. If that project has not been migrated yet, the ticket
stays pending (not marked done) so a later `relink` run - once the other
project exists - picks it up. Both projects need the other's mapping in their
own `--project-repo` for the relink to work in both directions.

For example, say GeoTools is migrated first, then GeoServer:

```
# GeoTools import happens first; GeoServer does not exist yet, so its own
# GEOS- references stay unresolved placeholders in GeoTools's issues.
JIRA_MIGRATE_WORK=work-geotools import

# GeoServer import happens later. GeoTools already exists, so this resolves
# GeoServer's GEOT- references immediately, in this same run.
JIRA_MIGRATE_WORK=work-geoserver import --project-repo GEOT=osgeo/geotools-issues

# Now that GeoServer exists, go back to GeoTools's work dir and resolve the
# GEOS- references its own tickets were left with - no re-import needed.
JIRA_MIGRATE_WORK=work-geotools relink --project-repo GEOS=osgeo/geoserver-issues
```

A ready-to-run version of this exact three-stage sequence (fetching both
exports directly from Jira) is in
[`examples/migrate-geotools-geoserver.sh`](examples/migrate-geotools-geoserver.sh).

## Requirements

- Java 17+ and Maven (the build uses `mvnd`, plain `mvn` works too).
- Either a Jira **bulk XML export** of the GEOS project (the "XML view" of an
  issue search, saved to a file, e.g. `JIRA.xml`) or, for projects too large for
  a single such export (Jira Cloud caps one at 1000 issues), a Jira account
  email and API token so the tool can fetch it directly (see below).
- A GitHub **personal access token** with `repo` scope for the target repo.
- The target repo must have **at least one commit**: `upload-attachments` hosts
  attachments as assets of a GitHub release, and the release API rejects an
  empty repository (`422 Repository is empty`) since there is no commit to tag.
  Creating the repo with "Add a README file" checked is enough.
- For private attachments, a Jira account email and API token.

## Build

```
mvn clean package
```

Produces a runnable `target/jira-migrate.jar`.

Code is formatted with Palantir Java Format via Spotless (applied automatically
on build) and the `pom.xml` is kept tidy by sortpom. Run the full quality gate -
PMD, Error Prone and Checkstyle (which enforces the GPLv3 copyright header) -
with:

```
mvn -Dqa clean install
```

## Configuration

All configuration is through environment variables; no credentials are written
to disk.

| Variable | Used by | Meaning |
|---|---|---|
| `JIRA_MIGRATE_WORK` | all | work directory (default `./work`) |
| `JIRA_BASE_URL` | export, import, preview | e.g. `https://osgeo-org.atlassian.net` |
| `GITHUB_TOKEN` | map-users, upload, import | PAT with `repo` scope |
| `GITHUB_OWNER` / `GITHUB_REPO` | upload, import | target repository |
| `GITHUB_ORG` | map-users | org whose members seed login guesses |
| `JIRA_EMAIL` / `JIRA_TOKEN` | export (no `<bulk-xml>`), upload-attachments, import (`--post-jira-breadcrumb`) | basic auth for private attachments, fetching the export directly, and posting the breadcrumb comment |
| `ATTACHMENT_RELEASE_TAG` | upload-attachments | archive release tag (default `jira-attachments`) |

## Fetching the export directly from Jira

Jira Cloud's XML export view caps a single request at 1000 issues, too small
for a GEOS-sized project (11k+ tickets), and that cap is the total addressable
window: paging by offset (`pager/start`) simply `500`s once you ask past the
1000th issue, so an offset never reaches a large project. Omit `<bulk-xml>` and
`--project` instead pages by **issue key** - each request asks for
`key > <PREFIX>-<lastSeen> ORDER BY key ASC` at offset zero, moving a cursor
over the keys - which has no such ceiling. Auth is `JIRA_EMAIL` / `JIRA_TOKEN`:

```bash
java -jar target/jira-migrate.jar export --project GEOS
# or a fully custom query; note --jql is paged by offset and so is limited to
# the first ~1000 issues of that query (the view's addressable window):
java -jar target/jira-migrate.jar export --jql "project = GEOS ORDER BY key ASC"
```

Every HTTP call (to Jira and to GitHub) has a request timeout and retries on a
rate limit (`429`/`Retry-After`), a transient `5xx`, or a timeout, so a Jira
throttle or a stalled response no longer hangs or kills the run. A direct fetch
also records its paging cursor in `ledger/export-progress.json`, so an
interrupted export resumes at the last committed page instead of re-downloading
everything (a crash mid-page re-fetches at most that one page).

Web links need one extra REST call per issue (Jira exposes them no other way),
so a full export makes thousands of them. Those calls are **paced** (a short
minimum interval between them) to stay under Jira Cloud's cost-based rate limit,
which the instance can otherwise enforce by silently stalling connections. If a
ticket's web links still fail, the tool waits out a cooldown and retries that
ticket rather than dropping the links, so an export of a large project is slower
but keeps every link. It is safe to interrupt at any time; the resume ledger
continues the current page next run.

This uses the same legacy `/sr/jira.issueviews:searchrequest-xml/...` view as a
manual "Export > XML" from the Issue Navigator, just paged. Atlassian has been
deprecating parts of that legacy view on some Cloud sites; verify it responds
against your instance with a narrow query first, e.g.
`--jql "project = GEOS AND key = GEOS-1"`, before running the full fetch.

## Usage

Always migrate into a **throwaway repository first**, inspect the result, then
run against the real target.

```bash
export JIRA_MIGRATE_WORK=work
export JIRA_BASE_URL=https://osgeo-org.atlassian.net
export GITHUB_TOKEN=ghp_...
export GITHUB_OWNER=you GITHUB_REPO=migration-test
export GITHUB_ORG=geoserver
export JIRA_EMAIL=you@example.org JIRA_TOKEN=...

java -jar target/jira-migrate.jar export JIRA.xml \
    --range 1000/1100 \
    --exclude-security-level Vulnerability,Internal
java -jar target/jira-migrate.jar map-users --users-csv export-users.csv
# review work/users.yml, set confirmed: true on the logins you trust
java -jar target/jira-migrate.jar upload-attachments
java -jar target/jira-migrate.jar import --skip-mentions \
    --project-repo GEOT=osgeo/geotools-issues \
    --post-jira-breadcrumb

# inspect a single ticket's conversion at any time
java -jar target/jira-migrate.jar preview GEOS-1050

# once GeoTools is later migrated too, resolve any GEOS- references its own
# tickets were left with, without re-importing anything
JIRA_MIGRATE_WORK=work-geotools java -jar target/jira-migrate.jar relink \
    --project-repo GEOS=you/migration-test
```

Interrupt any stage and re-run it: finished work is skipped via the ledgers under
`work/ledger/`.

## Label colors

Every migrated label is `category: value` (`type: Bug`, `priority: High`,
`component: WMS`, `fixVersion: 2.28.0`, plus each ticket's own Jira labels
verbatim). Rather than GitHub's flat default gray, each category gets its own
color family, and common `type`/`priority` values get a hand-picked color
close to their usual severity connotation (red for `Bug` or `priority:
Blocker`, green for `priority: Low`); any other value is shaded
deterministically within its category's hue, so the same label always gets
the same color across runs. See
[Sane GitHub labels](https://medium.com/@dave_lunny/sane-github-labels-c5d2e6004b63)
for the category-based idea this follows.

## Work directory layout

```
work/
  tickets/GEOS-1234.json     one file per exported ticket
  attachments/               downloaded attachment blobs
  accounts.json              accountid -> display name
  users.yml                  Jira -> GitHub identity map + emails (you edit this)
  sync-state.json            newest ticket timestamp seen
  ledger/
    export-progress.json     JQL query -> paging cursor (last key id), so a direct Jira fetch resumes mid-export
    attachments-map.json     attachment id -> hosted download URL
    pending-import.json      GEOS id -> submitted import status URL, until it settles
    migration-ledger.json    GEOS id -> created GitHub issue number
    relink-done.json         GEOS id -> tickets fully resolved and patched (a remaining cross-project
                             reference to a not-yet-migrated project keeps a ticket out of this file)
    breadcrumb-done.json     GEOS id -> tickets whose original Jira issue got the migrated-to-GitHub comment
```

## User mapping

User mapping is **optional**. Run `import --skip-mentions` to migrate with plain
Jira display names everywhere and never touch GitHub identities - useful to
migrate first and add mentions later, once contributors have agreed to be linked.

When you do want mentions: login guessing matches display names only and is never
trusted automatically. A display name shared by two org members is left unguessed
and flagged, since an arbitrary pick could mention the wrong person. Edit
`work/users.yml` and set `confirmed: true` on the rows you have verified; only
confirmed accounts become real `@mentions`. Everything else renders as the plain
display name, so an unmapped account never pings an unrelated GitHub user.

The bulk XML export carries no email, but a Jira **admin** can export one. From
admin.atlassian.com (Directory -> Managed accounts -> Export users) you get a
CSV (named `export-users.csv` by default) with `User id`, name and `email`. Pass
it to `map-users --users-csv <file>` and the contributor emails are folded into
`work/users.yml`, turning it into a
verification worklist: contact each person once at that address to confirm the
match and that they want to be linked, then set `confirmed: true`. The tool never
sends mail itself.

## Field mapping

- Status -> open/closed (resolved tickets and Resolved/Closed/Done statuses close
  the issue, backdated to the resolution date).
- Type, priority and components -> labels (`type: Bug`, `priority: High`,
  `component: WMS`), plus any raw Jira labels.
- fixVersion -> a `fixVersion: 2.28.0` label per version, not a GitHub
  milestone: GitHub allows only one milestone per issue, but a GEOS fix
  routinely backports to several maintained branches (dev/stable/maintenance)
  at once, so a single "primary" milestone would misrepresent which releases
  actually carry the fix.
- Reporter, assignee, dates, resolution and the GEOS id -> a metadata footer in
  the issue body, with a link back to the original Jira ticket.

## Limitations

- `sync` (incremental REST delta re-export) is not implemented yet; the tool
  currently migrates from a bulk XML export only.
- Watchers, votes, worklogs and native GitHub "linked issues" are not migrated.
- `export --range` and `--exclude-security-level` are meant for the initial
  XML-to-JSON conversion only. Later stages tolerate references to tickets that
  were never exported exactly like a reference to another Jira project (e.g.
  GEOT-): the cross-reference simply keeps its Jira browse URL instead of
  relinking to a GitHub issue.
- Nothing excludes a restricted ticket by default: pass
  `--exclude-security-level` explicitly with the level name(s) used by your
  Jira project (Jira's Security Level field is free-form per project).
- Direct-from-Jira export relies on a legacy XML view Atlassian may remove from
  a given Cloud site; if it 404s, fall back to a manual per-page "Export > XML"
  download and run `export <bulk-xml>` once per file.
- Web links are only migrated when exporting via direct Jira fetch (they
  require a per-issue REST call not available from a bulk XML file); a ticket
  exported from a manually downloaded `<bulk-xml>` file keeps no record of its
  web links.
```

## License

This project is licensed under the GNU General Public License, version 3
(GPLv3). See the [LICENSE](LICENSE) file for the full text. Copyright is
held by the individual contributors (Andrea Aime).
