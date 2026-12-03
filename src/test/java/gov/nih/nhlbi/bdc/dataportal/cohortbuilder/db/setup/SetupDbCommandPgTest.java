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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs setup-db against a real PostgreSQL 16+ server, as in deployment: the bootstrap
 * command first (with --bootstrap.clean, before each test), then setup-db as
 * deploy_migrations.
 *
 * <p>DESTRUCTIVE, so opt-in twice over, like BootstrapCommandPgTest: it drops and
 * recreates bdc_dp_metadata, bdc_dp_hm_index and the bootstrap roles, and leaves them
 * behind. Runs only when PG_TEST_BOOTSTRAP=true and PG_TEST_DB and PG_TEST_USER name a
 * database and a superuser on a disposable server; PG_TEST_PASSWORD, PG_TEST_HOST
 * (default localhost) and PG_TEST_PORT (default 5432) are optional. For example:
 * {@code PG_TEST_BOOTSTRAP=true PG_TEST_DB=postgres PG_TEST_USER=postgres PG_TEST_PASSWORD=... mvn test}
 */
class SetupDbCommandPgTest {

    private static final String DEPLOY_PASSWORD = "test-only";

    private static final String DB = env("PG_TEST_DB", null);
    private static final String USER = env("PG_TEST_USER", null);
    private static final String PASSWORD = env("PG_TEST_PASSWORD", null);
    private static final String HOST = env("PG_TEST_HOST", "localhost");
    private static final String PORT = env("PG_TEST_PORT", "5432");

    private JdbcTemplate admin;
    private JdbcTemplate metadata;
    private JdbcTemplate hm;

    @BeforeEach
    void bootstrap() {
        assumeTrue("true".equals(System.getenv("PG_TEST_BOOTSTRAP")),
                "Set PG_TEST_BOOTSTRAP=true (and PG_TEST_DB, PG_TEST_USER) to run the setup-db tests; they drop "
                        + "bdc_dp_metadata, bdc_dp_hm_index and the bootstrap roles");
        assumeTrue(DB != null && USER != null, "Set PG_TEST_DB and PG_TEST_USER to run the PostgreSQL tests");
        DriverManagerDataSource source = dataSource(DB);
        try (Connection connection = source.getConnection()) {
            assumeTrue(connection.isValid(5), "PostgreSQL connection is not usable");
        } catch (SQLException e) {
            assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
        }
        List<String> args = new ArrayList<>(List.of("bootstrap", "--db.host=" + HOST, "--db.port=" + PORT,
                "--db.name=" + DB, "--db.user=" + USER, "--bootstrap.clean"));
        if (PASSWORD != null) {
            args.add("--db.password=" + PASSWORD);
        }
        assertThat(Commands.dispatch(args.toArray(String[]::new)).orElseThrow()).isEqualTo(CliCommand.EXIT_OK);
        admin = new JdbcTemplate(source);
        admin.execute("ALTER ROLE deploy_migrations PASSWORD '" + DEPLOY_PASSWORD + "'");
        metadata = new JdbcTemplate(dataSource("bdc_dp_metadata"));
        hm = new JdbcTemplate(dataSource("bdc_dp_hm_index"));
    }

    @Test
    void runsBothScriptsInTheirDatabasesByDefault() {
        assertThat(setup()).isEqualTo(CliCommand.EXIT_OK);

        assertThat(tables(metadata, "catalog")).isEqualTo(10);
        assertThat(tables(metadata, "access")).isEqualTo(3);
        assertThat(schemaExists(metadata, "hm")).isFalse();
        // 8 participant-level tables and release_check, plus public_summary
        assertThat(tables(hm, "hm")).isEqualTo(9);
        // release_suffix, create_release_partitions, retire_release_partitions and the three valid_public_*
        assertThat(count(hm, "SELECT count(*) FROM pg_proc WHERE pronamespace = 'hm'::regnamespace")).isEqualTo(6);
        assertThat(schemaExists(hm, "catalog")).isFalse();
    }

    /** deploy_migrations logs in, but bootstrap.sql makes it bdc_dp_owner, which owns everything. */
    @Test
    void theOwnerOwnsEverything() {
        assertThat(setup()).isEqualTo(CliCommand.EXIT_OK);

        String owners = "SELECT DISTINCT pg_get_userbyid(c.relowner) FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname IN ('hm', 'catalog', 'access')";
        assertThat(metadata.queryForList(owners, String.class)).containsExactly("bdc_dp_owner");
        assertThat(hm.queryForList(owners, String.class)).containsExactly("bdc_dp_owner");
    }

    @Test
    void runsOnlyTheScriptsNamed() {
        assertThat(setup("hm")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(tables(hm, "hm")).isEqualTo(9);
        assertThat(schemaExists(metadata, "catalog")).isFalse();

        assertThat(setup("metadata")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(tables(metadata, "catalog")).isEqualTo(10);
    }

    @Test
    void releasePartitionsGetTheKeysAndIndexes() {
        assertThat(setup("hm")).isEqualTo(CliCommand.EXIT_OK);

        hm.execute("SELECT hm.create_release_partitions('2026.10')");

        // a primary key per partition (8, public_summary's included), participant_ordinal's unique
        // key, and the race, closure-descendant and 3 event indexes
        assertThat(count(hm, "SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indrelid "
                + "WHERE c.relnamespace = 'hm'::regnamespace AND c.relispartition")).isEqualTo(14);
        hm.execute("INSERT INTO hm.participant_ordinal VALUES ('2026.10', 1, 'p1', 's', 'c')");
        assertThatThrownBy(() -> hm.execute(
                "INSERT INTO hm.participant_ordinal VALUES ('2026.10', 2, 'p1', 's', 'c')"))
                .hasMessageContaining("duplicate key");
    }

    @Test
    void consentGroupIdMustStartWithItsStudy() {
        assertThat(setup("metadata")).isEqualTo(CliCommand.EXIT_OK);
        String insert = "INSERT INTO catalog.consent_group (consent_group_id, version, study_accession, "
                + "dbgap_abbreviation, primary_data_use, source_consent_text, curated_by, reviewed_by, curated_on) "
                + "VALUES (?, 1, ?, 'GRU', 'GRU', 'text', 'a', 'b', current_date)";

        assertThatThrownBy(() -> metadata.update(insert, "phs000001.c1", "phs000002"))
                .hasMessageContaining("check constraint");
        metadata.update(insert, "phs000001.c1", "phs000001");
    }

    @Test
    void aFailedScriptChangesNothing() {
        metadata.execute("CREATE SCHEMA access");  // metadata.sql creates catalog, then fails on access

        assertThat(setup("metadata")).isEqualTo(SetupDbCommand.EXIT_SCRIPT_FAILED);

        assertThat(schemaExists(metadata, "catalog")).isFalse();
    }

    @Test
    void aFailedScriptStopsTheOnesAfterIt() {
        metadata.execute("CREATE SCHEMA catalog");  // metadata runs first, and fails

        assertThat(setup()).isEqualTo(SetupDbCommand.EXIT_SCRIPT_FAILED);
        assertThat(schemaExists(hm, "hm")).as("hm didn't run").isFalse();
    }

    @Test
    void aFailedScriptKeepsTheOnesBeforeIt() {
        hm.execute("CREATE SCHEMA hm");  // hm runs second, and fails

        assertThat(setup()).isEqualTo(SetupDbCommand.EXIT_SCRIPT_FAILED);
        assertThat(tables(metadata, "catalog")).as("metadata stayed").isEqualTo(10);
    }

    @Test
    void aMissingDatabaseOrBadPasswordIsAnError() {
        assertThat(setup("--setup.hm-db=no_such_database", "hm")).isEqualTo(CliCommand.EXIT_ERROR);
        assertThat(Commands.dispatch("setup-db", "--db.host=" + HOST, "--db.port=" + PORT,
                "--db.password=wrong", "metadata").orElseThrow()).isEqualTo(CliCommand.EXIT_ERROR);
    }

    /** setup-db as deploy_migrations, with its password; {@code args} are scripts and options. */
    private static int setup(String... args) {
        List<String> all = new ArrayList<>(List.of("setup-db", "--db.host=" + HOST, "--db.port=" + PORT,
                "--db.password=" + DEPLOY_PASSWORD));
        all.addAll(List.of(args));
        return Commands.dispatch(all.toArray(String[]::new)).orElseThrow();
    }

    /** Tables in {@code schema}, partitions not counted. */
    private static int tables(JdbcTemplate db, String schema) {
        return count(db, "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND NOT c.relispartition", schema);
    }

    private static boolean schemaExists(JdbcTemplate db, String schema) {
        return count(db, "SELECT count(*) FROM pg_namespace WHERE nspname = ?", schema) > 0;
    }

    private static int count(JdbcTemplate db, String sql, Object... args) {
        return Objects.requireNonNull(db.queryForObject(sql, Integer.class, args), sql);
    }

    private static DriverManagerDataSource dataSource(String database) {
        return new DriverManagerDataSource("jdbc:postgresql://" + HOST + ":" + PORT + "/" + database, USER, PASSWORD);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
