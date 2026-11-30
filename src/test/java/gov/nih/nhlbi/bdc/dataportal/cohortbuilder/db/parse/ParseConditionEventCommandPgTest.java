package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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
 * Runs parse-condition-event against a real PostgreSQL 16+ server, as in deployment:
 * bootstrap (with --bootstrap.clean) and setup-db before each test, then
 * parse-participant-ordinal and parse-condition-event as rebuild_job. The source is a
 * json_object table, shaped like the load command's, in a throwaway schema of PG_TEST_DB,
 * dropped after each test.
 *
 * <p>DESTRUCTIVE, so opt-in twice over, like BootstrapCommandPgTest: it drops and
 * recreates bdc_dp_metadata, bdc_dp_hm_index and the bootstrap roles, and leaves them
 * behind. Runs only when PG_TEST_BOOTSTRAP=true and PG_TEST_DB and PG_TEST_USER name a
 * database and a superuser on a disposable server; PG_TEST_PASSWORD, PG_TEST_HOST
 * (default localhost) and PG_TEST_PORT (default 5432) are optional.
 */
class ParseConditionEventCommandPgTest {

    private static final String ROLE_PASSWORD = "test-only";
    private static final String SOURCE_SCHEMA = "parse_condition_test";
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
                "Set PG_TEST_BOOTSTRAP=true (and PG_TEST_DB, PG_TEST_USER) to run the parse-condition-event "
                        + "tests; they drop bdc_dp_metadata, bdc_dp_hm_index and the bootstrap roles");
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
        participant("p1", "phs000001.c1");
        participant("p2", "phs000001.c2");
    }

    @AfterEach
    void dropSource() {
        if (admin != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + SOURCE_SCHEMA + " CASCADE");
        }
    }

    @Test
    void fillsTheConditionColumnsWithTheParticipantsOrdinals() {
        condition("c1", """
                {"id": "c1", "associated_participant": "p2", "associated_visit": "v1", "age_at_condition_start": 22043,
                 "age_at_condition_end": null, "condition_concept": "MONDO:0005148", "condition_status": "PRESENT",
                 "condition_provenance": "PATIENT_SELF-REPORTED_CONDITION", "relationship_to_participant": "ONESELF",
                 "associated_evidence": "self-report questionnaire"}""");
        condition("c2", """
                {"id": "c2", "associated_participant": "p1", "condition_status": "ABSENT"}""");
        assertThat(parse("parse-participant-ordinal", "--parse.default-consent-group=x")).isEqualTo(CliCommand.EXIT_OK);

        assertThat(parse("parse-condition-event")).isEqualTo(CliCommand.EXIT_OK);

        assertThat(events()).containsExactly(
                "c1 Condition SYNTH1-Condition--data.yaml PATIENT_SELF-REPORTED_CONDITION 2 v1 22043 null "
                        + "age_at_condition_start MONDO:0005148 PRESENT ONESELF null null null",
                "c2 Condition SYNTH1-Condition--data.yaml null 1 null null null "
                        + "age_at_condition_start N/A ABSENT N/A null null null");
        assertThat(hm.queryForObject("SELECT DISTINCT tableoid::regclass::text FROM hm.event", String.class))
                .isEqualTo("hm.event_r2026_10");
    }

    @Test
    void skipsBadRecordsAndWritesTheRest() {
        condition("good", "{\"associated_participant\": \"p1\", \"condition_concept\": \"MONDO:1\"}");
        condition("unknown", "{\"associated_participant\": \"nobody\"}");
        condition("noParticipant", "{\"condition_concept\": \"MONDO:1\"}");
        condition("badAge", "{\"associated_participant\": \"p1\", \"age_at_condition_start\": 1.5}");
        condition("same", "{\"associated_participant\": \"p1\"}");
        condition("same", "{\"associated_participant\": \"p1\"}", "/b/Other-Condition.yaml");
        condition("differs", "{\"associated_participant\": \"p1\"}");
        condition("differs", "{\"associated_participant\": \"p2\"}", "/b/Other-Condition.yaml");
        admin.update("INSERT INTO " + SOURCE_SCHEMA + ".json_object VALUES ('Procedure', 'x', '{}', '/a/P.yaml')");
        assertThat(parse("parse-participant-ordinal", "--parse.default-consent-group=x")).isEqualTo(CliCommand.EXIT_OK);

        assertThat(parse("parse-condition-event")).isEqualTo(CliCommand.EXIT_OK);

        assertThat(hm.queryForList("SELECT source_record_id || ' ' || source_file FROM hm.event ORDER BY 1",
                String.class)).containsExactly("good SYNTH1-Condition--data.yaml", "same SYNTH1-Condition--data.yaml");
    }

    @Test
    void aRerunReplacesOnlyTheReleasesConditionRows() {
        condition("c1", "{\"associated_participant\": \"p1\"}");
        condition("c2", "{\"associated_participant\": \"p2\"}");
        assertThat(parse("parse-participant-ordinal", "--parse.default-consent-group=x")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(parse("parse-condition-event")).isEqualTo(CliCommand.EXIT_OK);
        hm.update("INSERT INTO hm.event (release, source_record_id, source_class, source_file, ordinal, "
                + "age_start_slot, concept) VALUES (?, 'proc1', 'Procedure', 'f', 1, 'age_at_procedure', 'X')", RELEASE);
        hm.execute("SELECT hm.create_release_partitions('2026.09')");
        hm.update("INSERT INTO hm.event (release, source_record_id, source_class, source_file, ordinal, "
                + "age_start_slot, concept) VALUES ('2026.09', 'old', 'Condition', 'f', 1, 's', 'X')");

        admin.update("DELETE FROM " + SOURCE_SCHEMA + ".json_object WHERE id = 'c1'");
        assertThat(parse("parse-condition-event")).isEqualTo(CliCommand.EXIT_OK);

        assertThat(hm.queryForList("SELECT release || ' ' || source_record_id FROM hm.event ORDER BY 1", String.class))
                .containsExactly("2026.09 old", "2026.10 c2", "2026.10 proc1");
    }

    /** More Conditions than one lookup batch: every batch gets its ordinals, and unknown participants are skipped. */
    @Test
    void looksUpOrdinalsBatchByBatch() {
        int conditions = 2 * ParseConditionEventCommand.LOOKUP_BATCH + 7;
        admin.update("INSERT INTO " + SOURCE_SCHEMA + ".json_object SELECT 'Condition', 'c' || i, "
                + "jsonb_build_object('associated_participant', CASE WHEN i % 1000 = 0 THEN 'nobody' "
                + "WHEN i % 2 = 0 THEN 'p1' ELSE 'p2' END), '/a/SYNTH1-Condition--data.yaml' "
                + "FROM generate_series(1, ?) i", conditions);
        assertThat(parse("parse-participant-ordinal", "--parse.default-consent-group=x")).isEqualTo(CliCommand.EXIT_OK);

        assertThat(parse("parse-condition-event")).isEqualTo(CliCommand.EXIT_OK);

        int skipped = conditions / 1000;
        assertThat(hm.queryForList("SELECT ordinal || ' ' || count(*) FROM hm.event GROUP BY ordinal ORDER BY ordinal",
                String.class)).containsExactly("1 " + (conditions / 2 - skipped), "2 " + (conditions - conditions / 2));
    }

    @Test
    void needsTheReleasesParticipantOrdinalsFirst() {
        condition("c1", "{\"associated_participant\": \"p1\"}");
        assertThat(parse("parse-condition-event")).isEqualTo(ReleaseParseCommand.EXIT_FAILED);
        assertThat(count("SELECT count(*) FROM pg_class WHERE relnamespace = 'hm'::regnamespace AND relispartition"))
                .as("nothing was created").isZero();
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

    private void participant(String id, String consentGroup) {
        admin.update("INSERT INTO " + SOURCE_SCHEMA + ".json_object VALUES ('Participant', ?, ?::jsonb, ?)", id,
                "{\"id\": \"" + id + "\", \"member_of_research_study\": \"S\", \"consent_group_id\": \""
                        + consentGroup + "\"}", "/a/SYNTH1-Participant--data.yaml");
    }

    private void condition(String id, String json) {
        condition(id, json, "/a/SYNTH1-Condition--data.yaml");
    }

    private void condition(String id, String json, String file) {
        admin.update("INSERT INTO " + SOURCE_SCHEMA + ".json_object VALUES ('Condition', ?, ?::jsonb, ?)", id, json,
                file);
    }

    /** The release's events, every column after release, space-separated, by id. */
    private List<String> events() {
        return hm.queryForList("SELECT source_record_id, source_class, source_file, record_provenance, ordinal, "
                + "visit_id, age_start_days, age_end_days, age_start_slot, concept, status, relationship, "
                + "value_numeric, value_operator, unit FROM hm.event WHERE release = ? ORDER BY source_record_id",
                RELEASE).stream().map(ParseConditionEventCommandPgTest::row).toList();
    }

    private static String row(Map<String, Object> r) {
        return String.join(" ", r.values().stream().map(String::valueOf).toList());
    }

    private int count(String sql) {
        return Objects.requireNonNull(hm.queryForObject(sql, Integer.class));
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
