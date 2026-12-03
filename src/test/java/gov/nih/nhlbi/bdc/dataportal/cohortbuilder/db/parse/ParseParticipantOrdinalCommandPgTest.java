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
 * Runs parse-participant-ordinal against a real PostgreSQL 16+ server, as in deployment:
 * bootstrap (with --bootstrap.clean) and setup-db before each test, then the command as
 * rebuild_job. The source is a json_object table, shaped like the load command's, in a
 * throwaway schema of PG_TEST_DB, dropped after each test.
 *
 * <p>DESTRUCTIVE, so opt-in twice over, like BootstrapCommandPgTest: it drops and
 * recreates bdc_dp_metadata, bdc_dp_hm_index and the bootstrap roles, and leaves them
 * behind. Runs only when PG_TEST_BOOTSTRAP=true and PG_TEST_DB and PG_TEST_USER name a
 * database and a superuser on a disposable server; PG_TEST_PASSWORD, PG_TEST_HOST
 * (default localhost) and PG_TEST_PORT (default 5432) are optional.
 */
class ParseParticipantOrdinalCommandPgTest {

    private static final String ROLE_PASSWORD = "test-only";
    private static final String SOURCE_SCHEMA = "parse_ordinal_test";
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
                "Set PG_TEST_BOOTSTRAP=true (and PG_TEST_DB, PG_TEST_USER) to run the parse-participant-ordinal "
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
    }

    @AfterEach
    void dropSource() {
        if (admin != null) {
            admin.execute("DROP SCHEMA IF EXISTS " + SOURCE_SCHEMA + " CASCADE");
        }
    }

    @Test
    void numbersParticipantsByConsentGroupStudyAndId() {
        participant("p3", "Study B", "phs000002.c1");
        participant("p1", "Study A", "phs000001.c2");
        participant("p2", "Study A", "phs000001.c1");
        participant("p0", "Study A", "phs000001.c1");
        participant("p0", "Study A", "phs000001.c1", "/other/file.yaml");  // the same object from another file
        object("Person", "p9", "{}");                                       // not a Participant

        assertThat(parse(RELEASE)).isEqualTo(CliCommand.EXIT_OK);

        assertThat(rows()).containsExactly(
                "1 p0 Study A phs000001.c1", "2 p2 Study A phs000001.c1", "3 p1 Study A phs000001.c2",
                "4 p3 Study B phs000002.c1");
        assertThat(count("SELECT count(*) FROM pg_class WHERE relnamespace = 'hm'::regnamespace "
                + "AND relispartition AND relname LIKE '%_r2026_10'")).as("all 8 partitions, public_summary's included").isEqualTo(8);
        assertThat(hm.queryForObject("SELECT tableoid::regclass::text FROM hm.participant_ordinal LIMIT 1",
                String.class)).isEqualTo("hm.participant_ordinal_r2026_10");
    }

    @Test
    void aRerunReplacesTheReleaseAndLeavesOtherReleases() {
        participant("p1", "Study A", "phs000001.c1");
        participant("p2", "Study A", "phs000001.c1");
        assertThat(parse(RELEASE)).isEqualTo(CliCommand.EXIT_OK);
        assertThat(parse("2026.11")).isEqualTo(CliCommand.EXIT_OK);

        admin.update("DELETE FROM " + SOURCE_SCHEMA + ".json_object WHERE id = 'p1'");
        participant("p0", "Study A", "phs000001.c1");
        assertThat(parse(RELEASE)).isEqualTo(CliCommand.EXIT_OK);

        assertThat(rows()).containsExactly("1 p0 Study A phs000001.c1", "2 p2 Study A phs000001.c1");
        assertThat(count("SELECT count(*) FROM hm.participant_ordinal WHERE release = '2026.11'")).isEqualTo(2);
    }

    @Test
    void aMissingConsentGroupIsAnErrorUnlessThereIsADefault() {
        participant("p1", "Study A", "phs000001.c1");
        participant("p2", "Study A", null);
        object("Participant", "p3", "{\"id\": \"p3\", \"member_of_research_study\": \"Study A\", "
                + "\"consent_group_id\": \"  \"}");

        assertThat(parse(RELEASE)).isEqualTo(ParseParticipantOrdinalCommand.EXIT_FAILED);
        assertThat(count("SELECT count(*) FROM pg_class WHERE relnamespace = 'hm'::regnamespace AND relispartition"))
                .as("nothing was created").isZero();

        assertThat(parse(RELEASE, "--parse.default-consent-group=phs000001.c0")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(rows()).containsExactly("1 p2 Study A phs000001.c0", "2 p3 Study A phs000001.c0",
                "3 p1 Study A phs000001.c1");
    }

    @Test
    void conflictingOrMissingStudiesChangeNothing() {
        participant("p1", "Study A", "phs000001.c1");
        assertThat(parse(RELEASE)).isEqualTo(CliCommand.EXIT_OK);

        participant("p1", "Study B", "phs000001.c1", "/other/file.yaml");
        participant("p2", null, "phs000001.c1");
        assertThat(parse(RELEASE)).isEqualTo(ParseParticipantOrdinalCommand.EXIT_FAILED);
        assertThat(rows()).as("the earlier rows stay").containsExactly("1 p1 Study A phs000001.c1");
    }

    @Test
    void aMissingSourceTableChangesNothing() {
        assertThat(parse(RELEASE, "--source.table=nope")).isEqualTo(ParseParticipantOrdinalCommand.EXIT_FAILED);
        assertThat(parse(RELEASE, "--source.db.name=no_such_db")).isEqualTo(CliCommand.EXIT_ERROR);
    }

    @Test
    void anEmptySourceEmptiesThePartition() {
        participant("p1", "Study A", "phs000001.c1");
        assertThat(parse(RELEASE)).isEqualTo(CliCommand.EXIT_OK);
        admin.update("DELETE FROM " + SOURCE_SCHEMA + ".json_object");
        assertThat(parse(RELEASE)).isEqualTo(CliCommand.EXIT_OK);
        assertThat(rows()).isEmpty();
    }

    private int parse(String release, String... options) {
        List<String> args = new ArrayList<>(List.of("parse-participant-ordinal",
                "--db.password=" + ROLE_PASSWORD, "--db.host=" + HOST, "--db.port=" + PORT,
                "--source.db.name=" + DB, "--source.db.user=" + USER, "--source.schema=" + SOURCE_SCHEMA));
        if (PASSWORD != null) {
            args.add("--source.db.password=" + PASSWORD);
        }
        args.addAll(List.of(options));
        args.add(release);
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

    private void participant(String id, String study, String consentGroup) {
        participant(id, study, consentGroup, "/data/Participant.yaml");
    }

    private void participant(String id, String study, String consentGroup, String file) {
        StringBuilder json = new StringBuilder("{\"id\": \"" + id + "\"");
        if (study != null) {
            json.append(", \"member_of_research_study\": \"").append(study).append('"');
        }
        if (consentGroup != null) {
            json.append(", \"consent_group_id\": \"").append(consentGroup).append('"');
        }
        object("Participant", id, json.append('}').toString(), file);
    }

    private void object(String type, String id, String json) {
        object(type, id, json, "/data/" + type + ".yaml");
    }

    private void object(String type, String id, String json, String file) {
        admin.update("INSERT INTO " + SOURCE_SCHEMA + ".json_object VALUES (?, ?, ?::jsonb, ?)", type, id, json, file);
    }

    /** The release's rows as "ordinal participant study consent", in ordinal order. */
    private List<String> rows() {
        return hm.queryForList("SELECT ordinal, participant_id, research_study_id, consent_group "
                + "FROM hm.participant_ordinal WHERE release = ? ORDER BY ordinal", RELEASE).stream()
                .map(ParseParticipantOrdinalCommandPgTest::row).toList();
    }

    private static String row(Map<String, Object> r) {
        return r.get("ordinal") + " " + r.get("participant_id") + " " + r.get("research_study_id") + " "
                + r.get("consent_group");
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
