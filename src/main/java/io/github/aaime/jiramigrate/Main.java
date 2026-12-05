/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import io.github.aaime.jiramigrate.export.BulkXmlParser;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.export.JiraCommentClient;
import io.github.aaime.jiramigrate.export.JiraDownloader;
import io.github.aaime.jiramigrate.export.JiraExporter;
import io.github.aaime.jiramigrate.export.JiraRemoteLinkClient;
import io.github.aaime.jiramigrate.github.AttachmentUploader;
import io.github.aaime.jiramigrate.github.GitHubClient;
import io.github.aaime.jiramigrate.github.Importer;
import io.github.aaime.jiramigrate.github.ProjectRegistry;
import io.github.aaime.jiramigrate.github.Relinker;
import io.github.aaime.jiramigrate.model.Ticket;
import io.github.aaime.jiramigrate.transform.ImportPayload;
import io.github.aaime.jiramigrate.transform.MarkupConverter;
import io.github.aaime.jiramigrate.transform.Transformer;
import io.github.aaime.jiramigrate.usermap.UserMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/** CLI entry point. Subcommands run the migration in restartable stages. */
@Command(
        name = "jira-migrate",
        mixinStandardHelpOptions = true,
        version = "jira-migrate 1.0",
        description = "Migrate the GEOS Jira project to GitHub Issues in restartable stages.",
        subcommands = {
            Main.Export.class,
            Main.Sync.class,
            Main.MapUsers.class,
            Main.UploadAttachments.class,
            Main.Import.class,
            Main.Relink.class,
            Main.Refresh.class,
            Main.Preview.class
        })
public class Main {

    public static void main(String[] args) {
        System.exit(new CommandLine(new Main()).execute(args));
    }

    static WorkDir workDir() {
        return new WorkDir(Path.of(System.getenv().getOrDefault("JIRA_MIGRATE_WORK", "work")));
    }

    static String requireEnv(CommandSpec spec, String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new ParameterException(spec.commandLine(), "Missing required environment variable " + name);
        }
        return v;
    }

    /** Runs an input check, turning an {@link IllegalArgumentException} into a user-facing CLI error. */
    static void validate(CommandSpec spec, Runnable check) {
        try {
            check.run();
        } catch (IllegalArgumentException e) {
            throw new ParameterException(spec.commandLine(), e.getMessage());
        }
    }

    static void checkReadableFile(Path path, String argLabel) {
        if (!Files.exists(path)) {
            throw new IllegalArgumentException(argLabel + " not found: " + path);
        }
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException(argLabel + " is not a regular file: " + path);
        }
        if (!Files.isReadable(path)) {
            throw new IllegalArgumentException(argLabel + " is not readable: " + path);
        }
    }

    /**
     * Fails with a clear message if {@code export} has never run, instead of every later stage silently doing nothing.
     */
    static void checkExported(WorkDir work) {
        if (!Files.isDirectory(work.ticketsDir())) {
            throw new IllegalArgumentException(
                    "No exported tickets found in " + work.ticketsDir() + "; run 'export' first");
        }
    }

    static void checkTicketExists(WorkDir work, String key) {
        if (!Files.exists(work.ticketFile(key))) {
            throw new IllegalArgumentException("No exported ticket " + key + " found under " + work.ticketsDir()
                    + "; check the key, or that it was not excluded by --range/--exclude-security-level");
        }
    }

    @Command(name = "export", description = "parse Jira bulk XML into the work dir")
    static class Export implements Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Parameters(
                index = "0",
                arity = "0..1",
                paramLabel = "<bulk-xml>",
                description = "Jira bulk XML export file; omit to fetch every page directly from Jira via --jql")
        Path xml;

        @Option(
                names = "--range",
                paramLabel = "<from>/<to>",
                description =
                        "only export tickets with numeric id in [from,to], e.g. 1000/1100 for GEOS-1000..GEOS-1100")
        String range;

        @Option(
                names = "--exclude-security-level",
                split = ",",
                paramLabel = "<level>",
                description = "skip tickets whose Jira issue security level matches (e.g. Vulnerability); "
                        + "none excluded by default, so a restricted ticket is never dropped silently")
        List<String> excludeSecurityLevels = List.of();

        @Option(
                names = "--project",
                defaultValue = "GEOS",
                description = "Jira project key to fetch when no <bulk-xml> is given (default: ${DEFAULT-VALUE})")
        String project;

        @Option(
                names = "--jql",
                description = "full query to fetch when no <bulk-xml> is given, overriding --project entirely; "
                        + "paged 1000 issues at a time, since a single Jira XML view request is capped at that")
        String jql;

        @Override
        public Integer call() throws Exception {
            String base = requireEnv(spec, "JIRA_BASE_URL");
            ExportStore store = new ExportStore(workDir());
            Map<String, String> accounts = new HashMap<>();
            BulkXmlParser parser = new BulkXmlParser(base, accounts);
            int[] fromTo;
            try {
                fromTo = parseRange(range);
            } catch (IllegalArgumentException e) {
                throw new ParameterException(spec.commandLine(), e.getMessage());
            }
            int[] count = {0};
            int[] skippedRange = {0};
            int[] skippedSecurity = {0};
            Consumer<Ticket> sink = t -> {
                if (!inRange(t.key, fromTo)) {
                    skippedRange[0]++;
                    return;
                }
                if (isExcludedSecurityLevel(t.securityLevel, excludeSecurityLevels)) {
                    skippedSecurity[0]++;
                    return;
                }
                store.save(t);
                if (++count[0] % 100 == 0) System.out.println("... " + count[0] + " tickets saved so far");
            };
            if (xml != null) {
                validate(spec, () -> checkReadableFile(xml, "<bulk-xml>"));
                parser.parse(xml, sink);
            } else {
                String email = requireEnv(spec, "JIRA_EMAIL");
                String token = requireEnv(spec, "JIRA_TOKEN");
                JiraDownloader downloader = new JiraDownloader(email, token);
                JiraRemoteLinkClient remoteLinks = new JiraRemoteLinkClient(base, email, token);
                JiraExporter exporter = new JiraExporter(base, downloader, parser, remoteLinks);
                exporter.progress = new Ledger(workDir().exportProgress());
                // --project pages by issue key (keyset), the only way past Jira's ~1000-issue offset window; a
                // caller-supplied --jql keeps its own ordering and is paged by offset within that window.
                String effectiveJql = jql != null ? jql : "project = " + project;
                if (jql == null) exporter.keyPrefix = project;
                exporter.fetchAll(effectiveJql, sink);
            }
            store.saveAccounts(accounts);
            System.out.println("export complete: " + count[0] + " tickets, " + skippedRange[0] + " out of range, "
                    + skippedSecurity[0] + " excluded by security level, " + accounts.size() + " accounts");
            return 0;
        }

        /** Parses {@code <from>/<to>}, or null for no filter. */
        static int[] parseRange(String range) {
            if (range == null) return null;
            String[] parts = range.split("/", 2);
            if (parts.length != 2) {
                throw new IllegalArgumentException("--range must be <from>/<to>, e.g. 1000/1100");
            }
            try {
                return new int[] {Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--range must be <from>/<to>, e.g. 1000/1100");
            }
        }

        static boolean inRange(String key, int[] fromTo) {
            if (fromTo == null) return true;
            int dash = key.lastIndexOf('-');
            int id = Integer.parseInt(key.substring(dash + 1));
            return id >= fromTo[0] && id <= fromTo[1];
        }

        static boolean isExcludedSecurityLevel(String securityLevel, List<String> excludeSecurityLevels) {
            return securityLevel != null && excludeSecurityLevels.contains(securityLevel);
        }
    }

    @Command(name = "sync", description = "pull REST deltas since last sync (not yet implemented)")
    static class Sync implements Callable<Integer> {
        @Override
        public Integer call() {
            System.out.println("not yet implemented: sync");
            return 0;
        }
    }

    @Command(name = "map-users", description = "seed/refresh the user mapping")
    static class MapUsers implements Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Option(
                names = "--users-csv",
                paramLabel = "<file>",
                description =
                        "Atlassian admin user export CSV; backfills contributor names (for comment-only authors) and emails")
        Path usersCsv;

        @Override
        public Integer call() throws Exception {
            if (usersCsv != null) {
                validate(spec, () -> checkReadableFile(usersCsv, "--users-csv"));
            }
            WorkDir work = workDir();
            ExportStore store = new ExportStore(work);
            UserMap users = new UserMap(work.usersFile());
            users.seed(store.loadAccounts());
            String org = System.getenv("GITHUB_ORG");
            String token = System.getenv("GITHUB_TOKEN");
            if (org != null && token != null) {
                GitHubClient gh = new GitHubClient(token, null, null);
                users.applyGuesses(gh.orgMemberNames(org));
                System.out.println("guessed against org members of " + org);
            } else {
                System.out.println("set GITHUB_ORG and GITHUB_TOKEN to auto-guess; seeded only");
            }
            if (usersCsv != null) {
                System.out.println(
                        "backfilled names/emails from " + usersCsv + " (" + users.seedFromCsv(usersCsv) + " emails)");
            }
            users.save();
            System.out.println("users.yml: " + users.size() + " accounts, " + users.confirmedCount() + " confirmed");
            return 0;
        }
    }

    @Command(name = "upload-attachments", description = "upload blobs as release assets")
    static class UploadAttachments implements Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Override
        public Integer call() throws Exception {
            WorkDir work = workDir();
            validate(spec, () -> checkExported(work));
            GitHubClient github = new GitHubClient(
                    requireEnv(spec, "GITHUB_TOKEN"),
                    requireEnv(spec, "GITHUB_OWNER"),
                    requireEnv(spec, "GITHUB_REPO"));
            String minKbps = System.getenv("ATTACHMENT_MIN_UPLOAD_KBPS");
            if (minKbps != null && !minKbps.isBlank()) {
                github.minUploadBytesPerSec = Long.parseLong(minKbps.trim()) * 1024;
            }
            JiraDownloader downloader = new JiraDownloader(System.getenv("JIRA_EMAIL"), System.getenv("JIRA_TOKEN"));
            Ledger ledger = new Ledger(work.attachmentsLedger());
            String tag = System.getenv().getOrDefault("ATTACHMENT_RELEASE_TAG", "jira-attachments");
            new AttachmentUploader(github, downloader, new ExportStore(work), work, ledger, tag).uploadAll();
            return 0;
        }
    }

    @Command(name = "import", description = "import tickets via the GitHub Issue Import API")
    static class Import implements Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Option(
                names = "--skip-mentions",
                description = "use plain display names, never @mentions, so mapping is optional (e.g. before consent)")
        boolean skipMentions;

        @Option(
                names = "--project-repo",
                paramLabel = "<PREFIX>=<owner/repo>",
                description = "another Jira project's GitHub repo, for cross-project references (e.g. "
                        + "GEOT=owner/geotools); repeatable")
        List<String> projectRepos = List.of();

        @Option(
                names = "--post-jira-breadcrumb",
                description = "post a \"migrated to GitHub\" comment back on each original Jira issue (requires "
                        + "JIRA_EMAIL and JIRA_TOKEN)")
        boolean postJiraBreadcrumb;

        @Override
        public Integer call() throws Exception {
            WorkDir work = workDir();
            validate(spec, () -> checkExported(work));
            String token = requireEnv(spec, "GITHUB_TOKEN");
            GitHubClient github =
                    new GitHubClient(token, requireEnv(spec, "GITHUB_OWNER"), requireEnv(spec, "GITHUB_REPO"));
            ProjectRegistry registry = buildProjectRegistry(spec, token, projectRepos);
            JiraCommentClient breadcrumbClient = postJiraBreadcrumb
                    ? new JiraCommentClient(
                            requireEnv(spec, "JIRA_BASE_URL"),
                            requireEnv(spec, "JIRA_EMAIL"),
                            requireEnv(spec, "JIRA_TOKEN"))
                    : null;
            new Importer(
                            github,
                            new ExportStore(work),
                            work,
                            requireEnv(spec, "JIRA_BASE_URL"),
                            skipMentions,
                            registry,
                            breadcrumbClient)
                    .importAll();
            return 0;
        }
    }

    @Command(
            name = "relink",
            description = "re-run the cross-reference relink pass without re-importing (e.g. once another "
                    + "project's tickets have since been migrated)")
    static class Relink implements Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Option(
                names = "--project-repo",
                paramLabel = "<PREFIX>=<owner/repo>",
                description = "another Jira project's GitHub repo, for cross-project references (e.g. "
                        + "GEOT=owner/geotools); repeatable")
        List<String> projectRepos = List.of();

        @Override
        public Integer call() throws Exception {
            WorkDir work = workDir();
            validate(spec, () -> checkExported(work));
            String token = requireEnv(spec, "GITHUB_TOKEN");
            GitHubClient github =
                    new GitHubClient(token, requireEnv(spec, "GITHUB_OWNER"), requireEnv(spec, "GITHUB_REPO"));
            ProjectRegistry registry = buildProjectRegistry(spec, token, projectRepos);
            ExportStore store = new ExportStore(work);
            new Relinker(
                            github,
                            store,
                            new Ledger(work.migrationLedger()),
                            new Ledger(work.relinkDoneLedger()),
                            registry,
                            requireEnv(spec, "JIRA_BASE_URL"))
                    .relinkAll();
            return 0;
        }
    }

    @Command(
            name = "refresh",
            description = "convert migrated tickets again and update their GitHub issue and comments (e.g. after a "
                    + "conversion fix)")
    static class Refresh implements Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Parameters(paramLabel = "<ticket-key>", arity = "1..*", description = "ticket keys, e.g. GEOS-1234")
        List<String> keys;

        @Option(names = "--skip-mentions", description = "use plain display names, as the import did")
        boolean skipMentions;

        @Option(
                names = "--project-repo",
                paramLabel = "<PREFIX>=<owner/repo>",
                description = "another Jira project's GitHub repo, for cross-project references (e.g. "
                        + "GEOT=owner/geotools); repeatable")
        List<String> projectRepos = List.of();

        @Override
        public Integer call() throws Exception {
            WorkDir work = workDir();
            validate(spec, () -> checkExported(work));
            validate(spec, () -> keys.forEach(k -> checkTicketExists(work, k)));
            String token = requireEnv(spec, "GITHUB_TOKEN");
            GitHubClient github =
                    new GitHubClient(token, requireEnv(spec, "GITHUB_OWNER"), requireEnv(spec, "GITHUB_REPO"));
            ProjectRegistry registry = buildProjectRegistry(spec, token, projectRepos);
            new Importer(github, new ExportStore(work), work, requireEnv(spec, "JIRA_BASE_URL"), skipMentions, registry)
                    .refresh(keys);
            return 0;
        }
    }

    // Parses repeated "<PREFIX>=<owner/repo>" entries, deduplicating GitHubClient instances by repo so two prefixes
    // hosted in the same repo (unusual, but possible) do not open a redundant HttpClient.
    private static ProjectRegistry buildProjectRegistry(CommandSpec spec, String token, List<String> entries) {
        Map<String, GitHubClient> clientsByRepo = new HashMap<>();
        Map<String, GitHubClient> byPrefix = new HashMap<>();
        for (String entry : entries) {
            int eq = entry.indexOf('=');
            int slash = eq < 0 ? -1 : entry.indexOf('/', eq + 1);
            if (eq < 0 || slash < 0) {
                throw new ParameterException(
                        spec.commandLine(), "--project-repo must be <PREFIX>=<owner/repo>, got: " + entry);
            }
            String prefix = entry.substring(0, eq);
            String owner = entry.substring(eq + 1, slash);
            String repo = entry.substring(slash + 1);
            GitHubClient client =
                    clientsByRepo.computeIfAbsent(owner + "/" + repo, k -> new GitHubClient(token, owner, repo));
            byPrefix.put(prefix, client);
        }
        return new ProjectRegistry(byPrefix);
    }

    @Command(name = "preview", description = "print the Markdown a ticket would produce, without touching GitHub")
    static class Preview implements Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<ticket-key>", description = "ticket key, e.g. GEOS-1234")
        String key;

        @Override
        public Integer call() {
            String base = requireEnv(spec, "JIRA_BASE_URL");
            WorkDir work = workDir();
            validate(spec, () -> checkExported(work));
            validate(spec, () -> checkTicketExists(work, key));
            ExportStore store = new ExportStore(work);
            UserMap users = new UserMap(work.usersFile());
            users.seed(store.loadAccounts()); // in-memory, so names resolve even before map-users
            UnaryOperator<String> display = users::displayName;
            MarkupConverter converter = new MarkupConverter(display, id -> null, k -> null);
            Transformer transformer = new Transformer(base, display, converter);
            ImportPayload p = transformer.transform(store.load(key));
            System.out.println("TITLE: " + p.issue.title);
            System.out.println("LABELS: " + p.issue.labels);
            System.out.println("CLOSED: " + p.issue.closed);
            System.out.println("BODY:\n" + p.issue.body);
            System.out.println("\n--- " + p.comments.size() + " COMMENTS ---");
            p.comments.forEach(c -> System.out.println("[" + c.createdAt + "]\n" + c.body + "\n"));
            return 0;
        }
    }
}
