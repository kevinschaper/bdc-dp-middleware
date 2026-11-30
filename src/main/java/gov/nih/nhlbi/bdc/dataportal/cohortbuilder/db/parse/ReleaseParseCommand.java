package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.PostgresConnectionOptions;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.load.JsonObjectLoader;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.load.JsonObjectPathLoader;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyIn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;

/**
 * The shared part of the parse-x commands, which fill one release's rows of an hm table
 * from the objects that the {@code load} command stored in a json_object table.
 *
 * <p>Each takes one RELEASE argument and the same options: the target ({@code --db.*},
 * default {@value #DEFAULT_DATABASE} as {@value #DEFAULT_USER}) and the source
 * ({@code --source.db.*}, falling back to the target's, and {@code --source.schema},
 * {@code --source.table}). It reads the source in one read-only snapshot, and writes the
 * target in one transaction that first calls hm.create_release_partitions(RELEASE), so a
 * failure changes nothing.
 *
 * <p>Exit status: 0 when the rows were written, 1 when the source data can't be used or
 * a statement failed (nothing was changed), 2 on a usage error, when PostgreSQL is
 * unavailable, or when a database is missing.
 */
public abstract class ReleaseParseCommand extends CliCommand {

    public static final int EXIT_FAILED = 1;

    public static final String DEFAULT_DATABASE = "bdc_dp_hm_index";
    /** The role the hm grants are for: it writes hm tables and runs create_release_partitions. */
    public static final String DEFAULT_USER = "rebuild_job";
    public static final String SOURCE_PREFIX = "source.db";

    /** The release names hm.release_suffix accepts. */
    static final Pattern RELEASE = Pattern.compile("^[0-9A-Za-z][0-9A-Za-z._-]{0,30}$");

    /** How many example ids to show per kind of problem. */
    static final int EXAMPLES = 5;

    protected static final int FETCH_SIZE = 10_000;

    private static final String INVALID_CATALOG_NAME = "3D000";  // the database doesn't exist

    private static final Logger log = LoggerFactory.getLogger(ReleaseParseCommand.class);

    /** The usage lines for the options every parse-x command takes. */
    protected static String connectionUsage() {
        return """
                Target (the hm database):
                  --db.name=DATABASE            (default %s)
                  --db.user=USER                user to connect as (default %s)
                %sSource (where the load command put the objects):
                  --source.db.name=DATABASE     required
                  --source.db.user=USER         (default: --db.user)
                  --source.db.password=PASSWORD (default: the target's password)
                  --source.db.host=HOST         (default: --db.host)
                  --source.db.port=PORT         (default: --db.port)
                  --source.schema=NAME          schema of the table (default %s)
                  --source.table=NAME           table (default %s)
                """.formatted(DEFAULT_DATABASE, DEFAULT_USER, PostgresConnectionOptions.serverUsage(),
                JsonObjectLoader.DEFAULT_SCHEMA, JsonObjectLoader.DEFAULT_TABLE);
    }

    /** The source data can't be used; nothing was written. */
    static final class BadSourceData extends Exception {
        BadSourceData(String message) {
            super(message);
        }
    }

    /**
     * What a run works with: the source connection, in a read-only snapshot; the target
     * connection, in the transaction that's committed at the end; the target's options, to
     * open other connections to it; the source table, quoted; and the release.
     */
    protected record Run(Connection from, Connection to, PostgresConnectionOptions target, String table,
            String release) {}

    /** One run's work, set up from the command line. */
    protected interface Fill {
        /**
         * Writes the release's rows into {@code run.to()}, reading {@code run.table()} of
         * {@code run.from()}, after the release's partitions exist. Doesn't commit. Returns a
         * summary to log.
         */
        String run(Run run) throws SQLException, BadSourceData;
    }

    /** The command's name, for messages. */
    protected abstract String name();

    /** The command's usage text. */
    protected abstract String usage();

    /** What the command fills, for the log, e.g. "hm.participant_ordinal". */
    protected abstract String fills();

    /**
     * This run's work, from the command's own options.
     *
     * @throws IllegalArgumentException when an option is bad
     */
    protected abstract Fill fill(ApplicationArguments args);

    @Override
    protected final int execute(ApplicationArguments args) {
        List<String> positional = args.getNonOptionArgs();
        if (positional.size() != 1) {
            System.err.println(positional.isEmpty() ? name() + ": missing RELEASE"
                    : name() + ": expected one RELEASE, got " + String.join(" ", positional));
            System.err.print(usage());
            return EXIT_ERROR;
        }
        String release = positional.getFirst();
        if (!RELEASE.matcher(release).matches()) {
            System.err.println(name() + ": invalid release name: " + release
                    + " (letters, digits, '.', '_' and '-', up to 31, starting with a letter or digit)");
            return EXIT_ERROR;
        }
        PostgresConnectionOptions target;
        PostgresConnectionOptions source;
        Fill fill;
        try {
            target = PostgresConnectionOptions.from(args, DEFAULT_DATABASE, DEFAULT_USER);
            source = PostgresConnectionOptions.prefixed(args, SOURCE_PREFIX, target);
            fill = fill(args);
        } catch (IllegalArgumentException e) {
            System.err.println(name() + ": " + e.getMessage());
            return EXIT_ERROR;
        }
        String table = quote(orDefault(option(args, "source.schema"), JsonObjectLoader.DEFAULT_SCHEMA)) + "."
                + quote(orDefault(option(args, "source.table"), JsonObjectLoader.DEFAULT_TABLE));

        log.info("Filling release {} of {} in {}, from {} in {}", release, fills(), target, table, source);
        try (Connection from = open(source); Connection to = open(target)) {
            from.setReadOnly(true);
            from.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);  // one snapshot throughout
            from.setAutoCommit(false);
            to.setAutoCommit(false);
            try {
                createPartitions(to, release);
                String summary = fill.run(new Run(from, to, target, table, release));
                to.commit();
                log.info("Filled release {} of {}: {}", release, fills(), summary);
                return EXIT_OK;
            } finally {
                rollbackQuietly(to);
                rollbackQuietly(from);
            }
        } catch (Unavailable e) {
            return EXIT_ERROR;
        } catch (BadSourceData e) {
            log.error("Stopped, nothing was written: {}", e.getMessage());
            return EXIT_FAILED;
        } catch (SQLException e) {
            if (JsonObjectPathLoader.connectionFailure(e) != null) {
                log.error("Stopped: PostgreSQL is unavailable: {}", e.getMessage());
                return EXIT_ERROR;
            }
            log.error("Stopped, nothing was changed: {}", e.getMessage());
            return EXIT_FAILED;
        }
    }

    /** Creates the release's hm partitions that don't exist yet. */
    static void createPartitions(Connection to, String release) throws SQLException {
        try (PreparedStatement create = to.prepareStatement("SELECT hm.create_release_partitions(?)")) {
            create.setString(1, release);
            create.execute();
            for (SQLWarning w = create.getWarnings(); w != null; w = w.getNextWarning()) {
                log.info("PostgreSQL: {}", w.getMessage());
            }
        }
    }

    /** Thrown after logging why a connection couldn't be opened. */
    private static final class Unavailable extends Exception {}

    private static Connection open(PostgresConnectionOptions options) throws Unavailable {
        try {
            return options.dataSource().getConnection();
        } catch (SQLException e) {
            if (INVALID_CATALOG_NAME.equals(e.getSQLState())) {
                log.error("Stopped: {} doesn't exist", options);
            } else {
                log.error("Stopped: PostgreSQL is unavailable ({}): {}", options, e.getMessage());
            }
            throw new Unavailable();
        }
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            if (!connection.isClosed() && !connection.getAutoCommit()) {
                connection.rollback();
            }
        } catch (SQLException e) {
            log.debug("Rollback failed: {}", e.getMessage());
        }
    }

    /** {@code name} as a quoted SQL identifier. */
    static String quote(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    /** {@code value} escaped for COPY's text format; null is {@code \N}. */
    static String copyText(Object value) {
        if (value == null) {
            return "\\N";
        }
        String text = value.toString();
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    /** Streams rows into a table with COPY. Nothing else can run on the connection until it's finished. */
    static final class CopyWriter implements AutoCloseable {
        private static final int CHUNK = 1 << 16;

        private final CopyIn copy;
        private final StringBuilder chunk = new StringBuilder();
        private int rows;

        CopyWriter(Connection to, String table, String... columns) throws SQLException {
            copy = to.unwrap(PGConnection.class).getCopyAPI()
                    .copyIn("COPY " + table + " (" + String.join(", ", columns) + ") FROM STDIN");
        }

        /** Adds one row, the values in the order of the columns. */
        void row(Object... values) throws SQLException {
            appendRow(chunk, values);
            rows++;
            if (chunk.length() >= CHUNK) {
                flush();
            }
        }

        int rows() {
            return rows;
        }

        /** Sends the last rows and ends the COPY. */
        void finish() throws SQLException {
            flush();
            copy.endCopy();
        }

        private void flush() throws SQLException {
            byte[] bytes = chunk.toString().getBytes(StandardCharsets.UTF_8);
            copy.writeToCopy(bytes, 0, bytes.length);
            chunk.setLength(0);
        }

        @Override
        public void close() throws SQLException {
            if (copy.isActive()) {
                copy.cancelCopy();
            }
        }
    }

    /** Appends one row in COPY's text format. */
    static void appendRow(StringBuilder out, Object... values) {
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                out.append('\t');
            }
            out.append(copyText(values[i]));
        }
        out.append('\n');
    }

    /** Counts of problems by kind, with a few example ids of each, in the order first seen. */
    static final class Problems {
        private final Map<String, List<String>> examples = new LinkedHashMap<>();
        private final Map<String, Integer> counts = new LinkedHashMap<>();

        void add(String kind, String id) {
            counts.merge(kind, 1, Integer::sum);
            List<String> ids = examples.computeIfAbsent(kind, k -> new ArrayList<>());
            if (ids.size() < EXAMPLES) {
                ids.add(id);
            }
        }

        boolean isEmpty() {
            return counts.isEmpty();
        }

        int total() {
            return counts.values().stream().mapToInt(Integer::intValue).sum();
        }

        /** One line per kind: "N kind (e.g. a, b)". */
        List<String> lines() {
            return counts.entrySet().stream()
                    .map(e -> e.getValue() + " " + e.getKey() + " (e.g. " + String.join(", ", examples.get(e.getKey()))
                            + ")")
                    .toList();
        }
    }
}
