package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.setup;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.Commands;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the bootstrap command against a real PostgreSQL 16+ server.
 *
 * <p>DESTRUCTIVE, so opt-in twice over: it drops and recreates the databases
 * bdc_dp_metadata and bdc_dp_hm_index and the roles bootstrap.sql creates, and leaves
 * them behind. Runs only when PG_TEST_BOOTSTRAP=true and PG_TEST_DB and PG_TEST_USER name
 * a database and a superuser on a disposable server; PG_TEST_PASSWORD, PG_TEST_HOST
 * (default localhost) and PG_TEST_PORT (default 5432) are optional. For example:
 * {@code PG_TEST_BOOTSTRAP=true PG_TEST_DB=postgres PG_TEST_USER=postgres PG_TEST_PASSWORD=... mvn test}
 */
class BootstrapCommandPgTest {

    private static final List<String> ROLES = List.of("bdc_dp_owner", "deploy_migrations", "rebuild_job",
            "api_search", "api_counting", "api_public", "clearinghouse");

    private static final String DB = env("PG_TEST_DB", null);
    private static final String USER = env("PG_TEST_USER", null);
    private static final String PASSWORD = env("PG_TEST_PASSWORD", null);
    private static final String HOST = env("PG_TEST_HOST", "localhost");
    private static final String PORT = env("PG_TEST_PORT", "5432");

    private JdbcTemplate admin;

    @BeforeEach
    void connect() {
        assumeTrue("true".equals(System.getenv("PG_TEST_BOOTSTRAP")),
                "Set PG_TEST_BOOTSTRAP=true (and PG_TEST_DB, PG_TEST_USER) to run the bootstrap tests; they drop "
                        + "bdc_dp_metadata, bdc_dp_hm_index and the bootstrap roles");
        assumeTrue(DB != null && USER != null, "Set PG_TEST_DB and PG_TEST_USER to run the PostgreSQL tests");
        DriverManagerDataSource source = dataSource(DB, USER, PASSWORD);
        try (Connection connection = source.getConnection()) {
            assumeTrue(connection.isValid(5), "PostgreSQL connection is not usable");
        } catch (SQLException e) {
            assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
        }
        admin = new JdbcTemplate(source);
        assertThat(bootstrap(DB, "--bootstrap.clean")).isEqualTo(CliCommand.EXIT_OK);
    }

    @Test
    void createsTheRolesAndDatabasesAndCanRunAgain() {
        assertThat(bootstrap(DB)).isEqualTo(CliCommand.EXIT_OK);

        for (String role : ROLES) {
            assertThat(count("SELECT count(*) FROM pg_roles WHERE rolname = ?", role)).as(role).isEqualTo(1);
        }
        assertThat(admin.queryForList("SELECT pg_get_userbyid(datdba) FROM pg_database "
                + "WHERE datname IN ('bdc_dp_metadata', 'bdc_dp_hm_index')", String.class))
                .containsExactly("bdc_dp_owner", "bdc_dp_owner");
        assertThat(admin.queryForObject("SELECT has_database_privilege('api_search', 'bdc_dp_hm_index', 'CONNECT')",
                Boolean.class)).isFalse();
        assertThat(admin.queryForObject("SELECT rolconfig::text FROM pg_roles WHERE rolname = 'api_public'",
                String.class)).isEqualTo("{statement_timeout=2s}");
    }

    /** Clean drops the databases even when started inside one, with another session connected to it. */
    @Test
    void cleanDropsEverythingAndKeepsLoginRolesWhenAsked() throws Exception {
        JdbcTemplate hm = new JdbcTemplate(dataSource("bdc_dp_hm_index", USER, PASSWORD));
        hm.execute("CREATE SCHEMA leftover");
        admin.execute("ALTER ROLE rebuild_job PASSWORD 'kept'");
        try (Connection open = dataSource("bdc_dp_hm_index", USER, PASSWORD).getConnection()) {
            assertThat(bootstrap("bdc_dp_hm_index", "--bootstrap.clean", "--bootstrap.drop-login-roles=false"))
                    .isEqualTo(CliCommand.EXIT_OK);
            assertThat(open.isValid(2)).as("the other session was ended").isFalse();
        }
        assertThat(count("SELECT count(*) FROM pg_namespace WHERE nspname = 'leftover'", hm)).isZero();
        assertThat(count("SELECT count(*) FROM pg_authid WHERE rolname = 'rebuild_job' AND rolpassword IS NOT NULL"))
                .as("rebuild_job kept its password").isEqualTo(1);

        assertThat(bootstrap(DB, "--bootstrap.clean")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(count("SELECT count(*) FROM pg_authid WHERE rolname = 'rebuild_job' AND rolpassword IS NOT NULL"))
                .as("rebuild_job was dropped and recreated").isZero();
    }

    /**
     * A role with grants in another database can't be dropped; clean keeps it (with its
     * password) and goes on. Bootstrap then recreates the roles it did drop.
     */
    @Test
    void cleanKeepsARoleItCannotDropAndDropsTheRest() {
        admin.execute("CREATE TABLE bootstrap_test_grant (x int)");
        try {
            admin.execute("GRANT SELECT ON bootstrap_test_grant TO rebuild_job");
            admin.execute("ALTER ROLE rebuild_job PASSWORD 'kept'");
            admin.execute("ALTER ROLE api_public PASSWORD 'dropped'");
            assertThat(bootstrap(DB, "--bootstrap.clean")).isEqualTo(CliCommand.EXIT_OK);
            assertThat(count("SELECT count(*) FROM pg_authid WHERE rolname = 'rebuild_job' AND rolpassword IS NOT NULL"))
                    .as("rebuild_job wasn't dropped").isEqualTo(1);
            assertThat(count("SELECT count(*) FROM pg_authid WHERE rolname = 'api_public' AND rolpassword IS NOT NULL"))
                    .as("api_public was dropped and recreated").isZero();
            for (String role : ROLES) {
                assertThat(count("SELECT count(*) FROM pg_roles WHERE rolname = ?", role)).as(role).isEqualTo(1);
            }
        } finally {
            admin.execute("DROP TABLE bootstrap_test_grant");
        }
        assertThat(bootstrap(DB, "--bootstrap.clean")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(count("SELECT count(*) FROM pg_authid WHERE rolname = 'rebuild_job' AND rolpassword IS NOT NULL"))
                .as("rebuild_job was dropped once nothing depended on it").isZero();
    }

    private static int bootstrap(String database, String... options) {
        List<String> args = new ArrayList<>(List.of("bootstrap", "--db.host=" + HOST, "--db.port=" + PORT,
                "--db.name=" + database, "--db.user=" + USER));
        if (PASSWORD != null) {
            args.add("--db.password=" + PASSWORD);
        }
        args.addAll(List.of(options));
        return Commands.dispatch(args.toArray(String[]::new)).orElseThrow();
    }

    private int count(String sql, Object... args) {
        return count(sql, admin, args);
    }

    private static int count(String sql, JdbcTemplate on, Object... args) {
        return Objects.requireNonNull(on.queryForObject(sql, Integer.class, args));
    }

    private static DriverManagerDataSource dataSource(String database, String user, String password) {
        DriverManagerDataSource source = new DriverManagerDataSource(
                "jdbc:postgresql://" + HOST + ":" + PORT + "/" + database, user, password);
        source.setDriverClassName("org.postgresql.Driver");
        return source;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
