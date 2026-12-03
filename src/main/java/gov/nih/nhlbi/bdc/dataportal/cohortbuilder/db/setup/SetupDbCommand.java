package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.setup;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.PostgresConnectionOptions;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.load.JsonObjectPathLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;

/**
 * The {@code setup-db} command: creates the schemas by running the bundled copies of
 * schema/db/metadata.sql in bdc_dp_metadata and schema/db/hm_index.sql in
 * bdc_dp_hm_index ({@link #SCRIPTS}), both by default, or the ones named. See {@link #USAGE}.
 *
 * <p>It does nothing else: the roles and both databases come from the {@code bootstrap}
 * command (src/main/resources/db/bootstrap.sql), and a missing database is an error. It connects as
 * {@value #DEFAULT_USER} by default, which bootstrap.sql turns into bdc_dp_owner in both
 * databases, so bdc_dp_owner owns what the scripts create. The password, host and port
 * are the shared connection options ({@link PostgresConnectionOptions}).
 *
 * <p>Each script is sent as one statement, so the server, not this class, splits it, and
 * runs it as one implicit transaction: a script that fails changes nothing. The scripts
 * run in the order of {@link #SCRIPTS}, and a failed script stops the ones after it;
 * those before it stay committed. The scripts aren't safe to re-run: on a database that
 * has their schemas, they fail at the first CREATE SCHEMA and change nothing.
 *
 * <p>Exit status: 0 when every script ran, 1 when a script failed (that one changed
 * nothing), 2 on a usage error, when PostgreSQL is unavailable, or when a database is
 * missing.
 */
public class SetupDbCommand extends CliCommand {

    public static final int EXIT_SCRIPT_FAILED = 1;

    /** The user to connect as; bootstrap.sql makes it act as bdc_dp_owner in both databases. */
    public static final String DEFAULT_USER = "deploy_migrations";

    /** A bundled script: its classpath resource, and the database it runs in by default. */
    public record Script(String resource, String database) {}

    /** The scripts by the name given on the command line, in the order they run. */
    public static final Map<String, Script> SCRIPTS;

    static {
        Map<String, Script> scripts = new LinkedHashMap<>();
        scripts.put("metadata", new Script("db/metadata.sql", "bdc_dp_metadata"));  // schemas catalog and access
        scripts.put("hm", new Script("db/hm_index.sql", "bdc_dp_hm_index"));        // schema hm
        SCRIPTS = Collections.unmodifiableMap(scripts);
    }

    private static final String INVALID_CATALOG_NAME = "3D000";  // the database doesn't exist

    public static final String USAGE = """
            Usage: java -jar app.jar setup-db [OPTIONS] [SCRIPT...]
              Creates the schemas by running the bundled schema scripts, each in its database:
              both by default, or the ones named. The roles and databases must exist already:
              run the bootstrap command first. A script that fails (e.g. its schemas already
              exist) changes nothing.
            Scripts (in the order they run):
              metadata                      %s in database %s (schemas catalog, access)
              hm                            %s in database %s (schema hm)
            %sOptions:
              --setup.metadata-db=NAME      database for metadata (default %s)
              --setup.hm-db=NAME            database for hm (default %s; hm_index.sql grants
                                            TEMPORARY on bdc_dp_hm_index by name, so it must exist)
            Exit status: 0 all ran, 1 a script failed (it changed nothing), 2 usage error,
              PostgreSQL unavailable, or a database is missing.
            """.formatted(
            SCRIPTS.get("metadata").resource(), SCRIPTS.get("metadata").database(),
            SCRIPTS.get("hm").resource(), SCRIPTS.get("hm").database(),
            PostgresConnectionOptions.usageWithDefaultUser(DEFAULT_USER),
            SCRIPTS.get("metadata").database(), SCRIPTS.get("hm").database());

    private static final Logger log = LoggerFactory.getLogger(SetupDbCommand.class);

    @Override
    protected int execute(ApplicationArguments args) throws IOException {
        Set<String> named = new LinkedHashSet<>(args.getNonOptionArgs());
        List<String> unknown = named.stream().filter(n -> !SCRIPTS.containsKey(n)).toList();
        if (!unknown.isEmpty()) {
            System.err.println("setup-db: unknown scripts: " + String.join(", ", unknown)
                    + " (choose from " + String.join(", ", SCRIPTS.keySet()) + ")");
            System.err.print(USAGE);
            return EXIT_ERROR;
        }
        if (args.containsOption("db.name")) {
            System.err.println("setup-db: --db.name isn't used: each script runs in its own database "
                    + "(--setup.metadata-db, --setup.hm-db)");
            return EXIT_ERROR;
        }
        PostgresConnectionOptions server;
        try {
            server = PostgresConnectionOptions.from(args, null, DEFAULT_USER);
        } catch (IllegalArgumentException e) {
            System.err.println("setup-db: " + e.getMessage());
            return EXIT_ERROR;
        }

        // The scripts to run, in SCRIPTS order, each with its database.
        Map<String, Script> scripts = new LinkedHashMap<>();
        for (Map.Entry<String, Script> script : SCRIPTS.entrySet()) {
            String name = script.getKey();
            if (named.isEmpty() || named.contains(name)) {
                String database = orDefault(option(args, "setup." + name + "-db"), script.getValue().database());
                scripts.put(name, new Script(script.getValue().resource(), database));
            }
        }

        log.info("Setting up {} as {} on {}:{}", String.join(", ", scripts.keySet()),
                server.user(), server.host(), server.port());
        for (Map.Entry<String, Script> entry : scripts.entrySet()) {
            String name = entry.getKey();
            Script script = entry.getValue();
            PostgresConnectionOptions connection = server.withDatabase(script.database());
            log.info("Running {} ({}) in {}", name, script.resource(), connection);
            Connection opened;
            try {
                opened = connection.dataSource().getConnection();
            } catch (SQLException e) {
                if (INVALID_CATALOG_NAME.equals(e.getSQLState())) {
                    log.error("Stopped: database {} does not exist; run the bootstrap command first",
                            script.database());
                } else {
                    log.error("Stopped: PostgreSQL is unavailable: {}", e.getMessage());
                }
                return EXIT_ERROR;
            }
            try (Connection db = opened) {
                db.setAutoCommit(true);  // the server runs the script as one implicit transaction
                run(db, read(script.resource()));
            } catch (SQLException e) {
                if (JsonObjectPathLoader.connectionFailure(e) != null) {
                    log.error("Stopped: PostgreSQL is unavailable: {}", e.getMessage());
                    return EXIT_ERROR;
                }
                log.error("Script {} failed; its transaction was rolled back, it changed nothing: {}",
                        name, e.getMessage());
                return EXIT_SCRIPT_FAILED;
            }
            log.info("Ran {} in {}", name, script.database());
        }
        log.info("Set up {}", String.join(", ", scripts.keySet()));
        return EXIT_OK;
    }

    /** Runs one script on {@code db} and logs the server's notices. */
    private static void run(Connection db, String sql) throws SQLException {
        try (Statement statement = db.createStatement()) {
            boolean committed = false;
            try {
                // Step through every statement's result, so an error in any of them is thrown here.
                int results = 0;
                for (boolean resultSet = statement.execute(sql);
                        resultSet || statement.getUpdateCount() != -1;
                        resultSet = statement.getMoreResults()) {
                    results++;
                }
                log.debug("The script's statements returned {} results", results);
                committed = true;
            } finally {
                logNotices(statement.getWarnings(), committed);
            }
        }
    }

    /** The text of the script registered as {@code name}. */
    static String script(String name) throws IOException {
        return read(SCRIPTS.get(name).resource());
    }

    /** The text of a classpath resource. */
    static String read(String resource) throws IOException {
        try (InputStream in = SetupDbCommand.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException(resource + " is missing from the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Logs the server's NOTICE messages. When the script failed, they're marked as
     * rolled back, since none of it was kept.
     */
    private static void logNotices(SQLWarning warning, boolean committed) {
        String prefix = committed ? "PostgreSQL: " : "PostgreSQL (rolled back): ";
        for (SQLWarning w = warning; w != null; w = w.getNextWarning()) {
            log.info("{}{}", prefix, w.getMessage());
        }
    }
}
