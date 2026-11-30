package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.Commands;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs parse-measurement-observation-event against a real PostgreSQL 16+ server, as in
 * deployment: bootstrap (with --bootstrap.clean) and setup-db before each test, then the
 * parse-x commands as rebuild_job. The source is a json_object table, shaped like the load
 * command's, in a throwaway schema of PG_TEST_DB, dropped after each test.
 *
 * <p>DESTRUCTIVE, so opt-in twice over, like BootstrapCommandPgTest: it drops and
 * recreates bdc_dp_metadata, bdc_dp_hm_index and the bootstrap roles, and leaves them
 * behind. Runs only when PG_TEST_BOOTSTRAP=true and PG_TEST_DB and PG_TEST_USER name a
 * database and a superuser on a disposable server; PG_TEST_PASSWORD, PG_TEST_HOST
 * (default localhost) and PG_TEST_PORT (default 5432) are optional.
 */
class ParseMeasurementObservationEventCommandPgTest {

    private static final String ROLE_PASSWORD = "test-only";
    private static final String SOURCE_SCHEMA = "parse_observation_test";
    private static final String RELEASE = "2026.10";

    private static final String DB = env("PG_TEST_DB", null);
    private static final String USER = env("PG_TEST_USER", null);
    private static final String PASSWORD = env("PG_TEST_PASSWORD", null);
    private static final String HOST = env("PG_TEST_HOST", "localhost");
    private static final String PORT = env("PG_TEST_PORT", "5432");

    private JdbcTemplate admin;
    private JdbcTemplate hm;

    @BeforeEach
    void bootstrapAndSetUp() {
        assumeTrue("true".equals(System.getenv("PG_TEST_BOOTSTRAP")),
                "Set PG_TEST_BOOTSTRAP=true (and PG_TEST_DB, PG_TEST_USER) to run the "
                        + "parse-measurement-observation-event tests; they drop bdc_dp_metadata, bdc_dp_hm_index and "
                        + "the bootstrap roles");
        assumeTrue(DB != null && USER != null, "Set PG_TEST_DB and PG_TEST_USER to run the PostgreSQL tests");
        DriverManagerDataSource source = dataSource(DB, USER, PASSWORD);
        try (Connection connection = source.getConnection()) {
            assumeTrue(connection.isValid(5), "PostgreSQL connection is not usable");
        } catch (SQLException e) {
            assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
        }
        assertThat(command("bootstrap", "--db.name=" + DB, "--db.user=" + USER, "--bootstrap.clean"))
                .isEqualTo(CliCommand.EXIT_OK);
        admin = new JdbcTemplate(source);
        admin.execute("ALTER ROLE deploy_migrations PASSWORD '" + ROLE_PASSWORD + "'");
        admin.execute("ALTER ROLE rebuild_job PASSWORD '" + ROLE_PASSWORD + "'");
        assertThat(command("setup-db", "--db.user=deploy_migrations", "--db.password=" + ROLE_PASSWORD, "hm"))
                .isEqualTo(CliCommand.EXIT_OK);
        hm = new JdbcTemplate(dataSource("bdc_dp_hm_index", USER, PASSWORD));

        admin.execute("DROP SCHEMA IF EXISTS " + SOURCE_SCHEMA + " CASCADE");
        admin.execute("CREATE SCHEMA " + SOURCE_SCHEMA);
        admin.execute("CREATE TABLE " + SOURCE_SCHEMA + ".json_object (type text, id text, data jsonb, "
                + "file_path text, PRIMARY KEY (type, id, file_path))");
        object("Participant", "p1", "{\"member_of_research_study\": \"S\", \"consent_group_id\": \"phs000001.c1\"}");
        object("Participant", "p2", "{\"member_of_research_study\": \"S\", \"consent_group_id\": \"phs000001.c2\"}");
        assertThat(parse("parse-participant-ordinal")).isEqualTo(CliCommand.EXIT_OK);
    }

    @AfterEach
    void dropSource() {
        if (admin != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + SOURCE_SCHEMA + " CASCADE");
        }
    }

    @Test
    void fillsTheObservationColumns() {
        observation("m1", """
                {"associated_participant": "p2", "associated_visit": "v1", "age_at_observation": 24090,
                 "observation_type": "OMOP:3038553",
                 "value_quantity": {"value_decimal": 5.40, "unit": "mg/dL", "operator": "<"}}""");
        observation("m2", """
                {"associated_participant": "p1", "observation_type": "OMOP:4184637",
                 "value_quantity": {"value_concept": "normal weight"}}""");
        observation("m3", """
                {"associated_participant": "p1", "value_quantity": {"value_integer": 12, "unit": "cm"}}""");
        observation("m4", """
                {"associated_participant": "p1", "value_quantity": {"value_decimal": "high"}}""");

        assertThat(parse("parse-measurement-observation-event")).isEqualTo(CliCommand.EXIT_OK);

        assertThat(events()).containsExactly(
                "m1 MeasurementObservation SYNTH1-MeasurementObservation--data.yaml null 2 v1 24090 null "
                        + "age_at_observation OMOP:3038553 null null 5.40 < mg/dL",
                "m2 MeasurementObservation SYNTH1-MeasurementObservation--data.yaml null 1 null null null "
                        + "age_at_observation OMOP:4184637 null null null null null",
                "m3 MeasurementObservation SYNTH1-MeasurementObservation--data.yaml null 1 null null null "
                        + "age_at_observation N/A null null 12 null cm");
    }

    /** Conditions and observations share the release's partition; each command replaces only its own class. */
    @Test
    void eachEventCommandReplacesOnlyItsClass() {
        observation("m1", "{\"associated_participant\": \"p1\", \"observation_type\": \"X\"}");
        object("Condition", "c1", "{\"associated_participant\": \"p2\", \"condition_concept\": \"MONDO:1\"}");
        assertThat(parse("parse-measurement-observation-event")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(parse("parse-condition-event")).isEqualTo(CliCommand.EXIT_OK);

        admin.update("DELETE FROM " + SOURCE_SCHEMA + ".json_object WHERE id = 'm1'");
        observation("m2", "{\"associated_participant\": \"p2\", \"observation_type\": \"X\"}");
        assertThat(parse("parse-measurement-observation-event")).isEqualTo(CliCommand.EXIT_OK);

        assertThat(hm.queryForList("SELECT source_class || ' ' || source_record_id FROM hm.event ORDER BY 1",
                String.class)).containsExactly("Condition c1", "MeasurementObservation m2");
    }

    private int parse(String command, String... options) {
        List<String> args = new ArrayList<>(List.of(command,
                "--db.password=" + ROLE_PASSWORD, "--db.host=" + HOST, "--db.port=" + PORT,
                "--source.db.name=" + DB, "--source.db.user=" + USER, "--source.schema=" + SOURCE_SCHEMA));
        if (PASSWORD != null) {
            args.add("--source.db.password=" + PASSWORD);
        }
        args.addAll(List.of(options));
        args.add(RELEASE);
        return Commands.dispatch(args.toArray(String[]::new)).orElseThrow();
    }

    private static int command(String name, String... options) {
        List<String> args = new ArrayList<>(List.of(name, "--db.host=" + HOST, "--db.port=" + PORT));
        args.addAll(List.of(options));
        if (PASSWORD != null && args.stream().noneMatch(a -> a.startsWith("--db.password="))) {
            args.add("--db.password=" + PASSWORD);
        }
        return Commands.dispatch(args.toArray(String[]::new)).orElseThrow();
    }

    private void observation(String id, String json) {
        object("MeasurementObservation", id, json);
    }

    private void object(String type, String id, String json) {
        admin.update("INSERT INTO " + SOURCE_SCHEMA + ".json_object VALUES (?, ?, ?::jsonb, ?)", type, id, json,
                "/a/SYNTH1-" + type + "--data.yaml");
    }

    /** The release's events, every column after release, space-separated, by id. */
    private List<String> events() {
        return hm.queryForList("SELECT source_record_id, source_class, source_file, record_provenance, ordinal, "
                + "visit_id, age_start_days, age_end_days, age_start_slot, concept, status, relationship, "
                + "value_numeric, value_operator, unit FROM hm.event WHERE release = ? ORDER BY source_record_id",
                RELEASE).stream().map(ParseMeasurementObservationEventCommandPgTest::row).toList();
    }

    private static String row(Map<String, Object> r) {
        return String.join(" ", r.values().stream().map(String::valueOf).toList());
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
