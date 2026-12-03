package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.setup;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.PostgresConnectionOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;

/**
 * The {@code bootstrap} command: prepares a PostgreSQL 16+ server for the schema scripts by
 * running bootstrap.sql ({@value #BOOTSTRAP}, kept only in src/main/resources/db), which creates
 * the roles, the databases bdc_dp_metadata and bdc_dp_hm_index, and their grants. With
 * {@code --bootstrap.clean} it first runs bootstrap-clean.sql ({@value #CLEAN}), which drops
 * them all. See {@link #USAGE}.
 *
 * <p>Takes the same connection options as {@code load} and {@code setup-db}
 * ({@link PostgresConnectionOptions}); {@code --db.name} is the database to connect to
 * first, usually {@code postgres}. The user is the server administrator: a superuser, or
 * a role with CREATEROLE and CREATEDB. The scripts are psql scripts; there's no psql in
 * the service's image, so {@link PsqlScript} runs them over JDBC, as psql would. Both
 * scripts run in one session, like pasting one after the other into psql, and each
 * statement is committed on its own: a failed statement stops the run and leaves what
 * came before it. Both scripts are safe to re-run, so the fix is to run the command again.
 *
 * <p>Exit status: 0 when the scripts ran, 1 when a statement failed, 2 on a usage error or
 * when PostgreSQL is unavailable.
 */
public class BootstrapCommand extends CliCommand {

    public static final int EXIT_SCRIPT_FAILED = 1;

    public static final String BOOTSTRAP = "db/bootstrap.sql";
    public static final String CLEAN = "db/bootstrap-clean.sql";

    public static final String USAGE = """
            Usage: java -jar app.jar bootstrap --db.name=DATABASE --db.user=USER [OPTIONS]
              Prepares a PostgreSQL 16+ server for the schema scripts: runs the bundled
              %s, which creates the roles, the databases bdc_dp_metadata and
              bdc_dp_hm_index, and their grants. Safe to re-run. USER is a superuser, or a
              role with CREATEROLE and CREATEDB.
            %sOptions:
              --bootstrap.clean             first run %s: DROPS both
                                            databases with all their data, and the roles.
                                            Development and test servers only.
              --bootstrap.drop-login-roles=false
                                            with --bootstrap.clean, keep the login roles (and
                                            their passwords); drop only bdc_dp_owner and the
                                            databases (default true: drop them too)
            Exit status: 0 done, 1 a statement failed (the ones before it stay; fix and re-run),
              2 usage error or PostgreSQL unavailable.
            """.formatted(BOOTSTRAP, PostgresConnectionOptions.usage("database to connect to first, usually postgres"),
            CLEAN);

    private static final Logger log = LoggerFactory.getLogger(BootstrapCommand.class);

    @Override
    protected int execute(ApplicationArguments args) throws IOException {
        if (!args.getNonOptionArgs().isEmpty()) {
            System.err.println("bootstrap: unexpected arguments: " + String.join(" ", args.getNonOptionArgs()));
            System.err.print(USAGE);
            return EXIT_ERROR;
        }
        List<String> missing = PostgresConnectionOptions.missing(args);
        if (!missing.isEmpty()) {
            System.err.println("bootstrap: missing " + String.join(", ", missing));
            System.err.print(USAGE);
            return EXIT_ERROR;
        }
        PostgresConnectionOptions connection;
        boolean clean;
        boolean dropLoginRoles;
        try {
            connection = PostgresConnectionOptions.from(args);
            clean = booleanOption(args, "bootstrap.clean", false);
            dropLoginRoles = booleanOption(args, "bootstrap.drop-login-roles", true);
        } catch (IllegalArgumentException e) {
            System.err.println("bootstrap: " + e.getMessage());
            return EXIT_ERROR;
        }
        if (!clean && args.containsOption("bootstrap.drop-login-roles")) {
            System.err.println("bootstrap: --bootstrap.drop-login-roles needs --bootstrap.clean");
            return EXIT_ERROR;
        }

        Map<String, String> scripts = new LinkedHashMap<>();  // name to text, in the order they run
        if (clean) {
            scripts.put(CLEAN, SetupDbCommand.read(CLEAN));
        }
        scripts.put(BOOTSTRAP, SetupDbCommand.read(BOOTSTRAP));

        log.info("Bootstrapping the server of {}{}", connection,
                clean ? ", dropping everything first" + (dropLoginRoles ? "" : " but the login roles") : "");
        try (JdbcSession session = new JdbcSession(connection)) {
            PsqlScript psql = new PsqlScript(session).set("drop_login_roles", String.valueOf(dropLoginRoles));
            for (Map.Entry<String, String> script : scripts.entrySet()) {
                log.info("Running {}", script.getKey());
                psql.run(script.getKey(), script.getValue());
                log.info("Ran {}", script.getKey());
            }
            log.info("Bootstrapped the server of {}", connection);
            return EXIT_OK;
        } catch (PsqlScript.StatementFailed e) {
            log.error("Stopped: {}. The statements before it were committed; both scripts are safe to re-run.",
                    e.getMessage());
            return EXIT_SCRIPT_FAILED;
        } catch (PsqlScript.ScriptException e) {
            log.error("Stopped: {}", e.getMessage());
            return EXIT_SCRIPT_FAILED;
        } catch (SQLException e) {
            log.error("Stopped: PostgreSQL is unavailable: {}", e.getMessage());
            return EXIT_ERROR;
        }
    }

    /** A JDBC session for {@link PsqlScript}: autocommit, notices logged, \connect reconnects. */
    static final class JdbcSession implements PsqlScript.Session, AutoCloseable {
        private final PostgresConnectionOptions options;
        private Connection connection;

        JdbcSession(PostgresConnectionOptions options) throws SQLException {
            this.options = options;
            this.connection = open(options);
        }

        private static Connection open(PostgresConnectionOptions options) throws SQLException {
            Connection opened = options.dataSource().getConnection();
            opened.setAutoCommit(true);  // like psql; CREATE and DROP DATABASE can't run in a transaction
            return opened;
        }

        @Override
        public void execute(String sql) throws SQLException {
            log.debug("SQL: {}", sql);
            try (Statement statement = connection.createStatement()) {
                try {
                    statement.execute(sql);
                } finally {
                    logNotices(statement.getWarnings());
                }
            }
        }

        @Override
        public List<Map<String, String>> query(String sql) throws SQLException {
            log.debug("Query: {}", sql);
            List<Map<String, String>> rows = new ArrayList<>();
            try (Statement statement = connection.createStatement()) {
                try (ResultSet result = statement.executeQuery(sql)) {
                    ResultSetMetaData columns = result.getMetaData();
                    while (result.next()) {
                        Map<String, String> row = new LinkedHashMap<>();
                        for (int c = 1; c <= columns.getColumnCount(); c++) {
                            row.put(columns.getColumnLabel(c), result.getString(c));
                        }
                        rows.add(row);
                    }
                } finally {
                    logNotices(statement.getWarnings());
                }
            }
            return rows;
        }

        @Override
        public void connect(String database) throws SQLException {
            Connection next = open(options.withDatabase(database));
            connection.close();
            connection = next;
            log.info("Connected to database {}", database);
        }

        @Override
        public void echo(String text) {
            log.info("{}", text);
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }

        /** Logs NOTICEs as INFO and WARNINGs (SQLSTATE class 01) as WARN. */
        private static void logNotices(SQLWarning warning) {
            for (SQLWarning w = warning; w != null; w = w.getNextWarning()) {
                if (w.getSQLState() != null && w.getSQLState().startsWith("01")) {
                    log.warn("PostgreSQL: {}", w.getMessage());
                } else {
                    log.info("PostgreSQL: {}", w.getMessage());
                }
            }
        }
    }
}
