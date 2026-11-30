package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.NonNull;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.ApplicationArguments;

/**
 * The PostgreSQL connection options shared by the commands that connect to a database:
 * {@code --db.name} and {@code --db.user} (required, no defaults), {@code --db.password}
 * (else the {@code PGPASSWORD} environment variable, else none), {@code --db.host} and
 * {@code --db.port} (else the {@code PGPORT} environment variable, else 5432). Only the
 * command line counts for the required options, so environment variables like DB_NAME
 * can't stand in for one.
 */
public record PostgresConnectionOptions(String host, int port, String database, String user, String password) {

    public static final String DEFAULT_HOST = "localhost";
    public static final int DEFAULT_PORT = 5432;

    /**
     * The usage lines for these options, {@code databasePurpose} describing
     * {@code --db.name} (e.g. "database to load into").
     */
    public static String usage(String databasePurpose) {
        return """
                Connection (name and user are required):
                  --db.name=DATABASE            %s
                  --db.user=USER                user to connect as
                %s""".formatted(databasePurpose, serverUsage());
    }

    /**
     * The usage lines for a command that picks the databases itself and has a default
     * user: no {@code --db.name}, and {@code --db.user} defaults to {@code defaultUser}.
     */
    public static String usageWithDefaultUser(String defaultUser) {
        return """
                Connection:
                  --db.user=USER                user to connect as (default %s)
                %s""".formatted(defaultUser, serverUsage());
    }

    /** The usage lines for the password, host and port. */
    public static String serverUsage() {
        return """
                  --db.password=PASSWORD        its password (default: PGPASSWORD, else none)
                  --db.host=HOST                (default %s)
                  --db.port=PORT                (default: PGPORT, else %d)
                """.formatted(DEFAULT_HOST, DEFAULT_PORT);
    }

    /** The required options missing from {@code args}, as {@code --db.name}, {@code --db.user}. */
    public static List<String> missing(ApplicationArguments args) {
        List<String> missing = new ArrayList<>();
        if (CliCommand.option(args, "db.name") == null) {
            missing.add("--db.name");
        }
        if (CliCommand.option(args, "db.user") == null) {
            missing.add("--db.user");
        }
        return missing;
    }

    /**
     * The options in {@code args}, after {@link #missing} found none missing.
     *
     * @throws IllegalArgumentException if {@code --db.port} isn't a number
     */
    public static PostgresConnectionOptions from(ApplicationArguments args) {
        return from(args, null, null);
    }

    /**
     * The options in {@code args}, with {@code defaultDatabase} and {@code defaultUser}
     * for {@code --db.name} and {@code --db.user} when they're missing.
     *
     * @throws IllegalArgumentException if {@code --db.port}, or {@code PGPORT} when it's
     *         used, isn't a number
     */
    public static PostgresConnectionOptions from(ApplicationArguments args, String defaultDatabase,
            String defaultUser) {
        String password = CliCommand.option(args, "db.password");
        if (password == null) {
            password = System.getenv("PGPASSWORD");
        }
        return new PostgresConnectionOptions(
                CliCommand.orDefault(CliCommand.option(args, "db.host"), DEFAULT_HOST),
                CliCommand.option(args, "db.port") != null ? CliCommand.intOption(args, "db.port", DEFAULT_PORT)
                        : defaultPort(System.getenv("PGPORT")),
                CliCommand.orDefault(CliCommand.option(args, "db.name"), defaultDatabase),
                CliCommand.orDefault(CliCommand.option(args, "db.user"), defaultUser),
                password);
    }

    /**
     * The port when {@code --db.port} isn't given: {@code pgport} (the {@code PGPORT}
     * environment variable) when it's set and not blank, else {@link #DEFAULT_PORT}.
     *
     * @throws IllegalArgumentException if {@code pgport} isn't a number
     */
    static int defaultPort(String pgport) {
        if (pgport == null || pgport.isBlank()) {
            return DEFAULT_PORT;
        }
        try {
            return Integer.parseInt(pgport.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("PGPORT must be a number: " + pgport);
        }
    }

    /**
     * A second connection's options, given as {@code --PREFIX.name}, {@code --PREFIX.user},
     * {@code --PREFIX.password}, {@code --PREFIX.host} and {@code --PREFIX.port}; each one
     * missing is taken from {@code fallback}, except the name, which is required.
     *
     * @throws IllegalArgumentException if {@code --PREFIX.name} is missing or
     *         {@code --PREFIX.port} isn't a number
     */
    public static PostgresConnectionOptions prefixed(ApplicationArguments args, String prefix,
            PostgresConnectionOptions fallback) {
        String database = CliCommand.option(args, prefix + ".name");
        if (database == null) {
            throw new IllegalArgumentException("missing --" + prefix + ".name");
        }
        return new PostgresConnectionOptions(
                CliCommand.orDefault(CliCommand.option(args, prefix + ".host"), fallback.host()),
                CliCommand.intOption(args, prefix + ".port", fallback.port()),
                database,
                CliCommand.orDefault(CliCommand.option(args, prefix + ".user"), fallback.user()),
                CliCommand.orDefault(CliCommand.option(args, prefix + ".password"), fallback.password()));
    }

    /** The same server, user and password, connecting to {@code otherDatabase}. */
    public PostgresConnectionOptions withDatabase(String otherDatabase) {
        return new PostgresConnectionOptions(host, port, otherDatabase, user, password);
    }

    /** A data source for this database and user; nothing is connected yet. */
    public PGSimpleDataSource dataSource() {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setServerNames(new String[] {host});
        dataSource.setPortNumbers(new int[] {port});
        dataSource.setDatabaseName(database);
        dataSource.setUser(user);
        if (password != null) {
            dataSource.setPassword(password);
        }
        return dataSource;
    }

    /** Never shows the password. */
    @Override
    public @NonNull String toString() {
        return "database " + database + " on " + host + ":" + port + " as " + user;
    }
}
