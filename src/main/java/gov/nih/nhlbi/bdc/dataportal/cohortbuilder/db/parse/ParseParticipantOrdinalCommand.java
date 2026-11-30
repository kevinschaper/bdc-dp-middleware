package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.springframework.boot.ApplicationArguments;

/**
 * The {@code parse-participant-ordinal} command: fills one release's partition of
 * hm.participant_ordinal from the Participant objects that the {@code load} command
 * stored in a json_object table. See {@link #USAGE}, and {@link ReleaseParseCommand} for
 * the options, transaction and exit status it shares with the other parse-x commands.
 *
 * <p>Each row of type {@code Participant} is one participant: {@code id} is
 * participant_id, {@code data->>'member_of_research_study'} is research_study_id and
 * {@code data->>'consent_group_id'} is consent_group (or {@code --parse.default-consent-group}
 * when it's missing). The same object loaded from several files counts once. Ordinals
 * run from 1, in order of consent group, then study, then participant id (byte order,
 * not the server's collation), so each consent group's ordinals are contiguous and a
 * re-run numbers the same data the same way.
 *
 * <p>It checks the whole source first, and writes nothing when a participant has no
 * study, no consent group, or two different studies or consent groups. Then it deletes
 * the release's rows from hm.participant_ordinal and copies in the new ones.
 */
public class ParseParticipantOrdinalCommand extends ReleaseParseCommand {

    public static final String PARTICIPANT_TYPE = "Participant";

    public static final String USAGE = """
            Usage: java -jar app.jar parse-participant-ordinal --source.db.name=DATABASE [OPTIONS] RELEASE
              Fills RELEASE's partition of hm.participant_ordinal from the Participant objects in
              the source json_object table (written by the load command). First creates the
              release's hm partitions that don't exist yet (hm.create_release_partitions), then
              replaces the release's rows, all in one transaction. Ordinals run from 1 in order
              of consent group, study and participant id. Nothing is written when a participant
              has no study, no consent group, or conflicting ones.
            %sOptions:
              --parse.default-consent-group=ID
                                            consent group for participants without a
                                            consent_group_id (default: none, they're an error)
            Exit status: 0 filled, 1 bad source data or a statement failed (nothing changed),
              2 usage error, PostgreSQL unavailable, or a database is missing.
            """.formatted(connectionUsage());

    @Override
    protected String name() {
        return "parse-participant-ordinal";
    }

    @Override
    protected String usage() {
        return USAGE;
    }

    @Override
    protected String fills() {
        return "hm.participant_ordinal";
    }

    @Override
    protected Fill fill(ApplicationArguments args) {
        String defaultConsentGroup = option(args, "parse.default-consent-group");
        return run -> {
            Connection from = run.from();
            Connection to = run.to();
            String table = run.table();
            String release = run.release();
            check(from, table, defaultConsentGroup);
            int deleted;
            try (PreparedStatement delete = to.prepareStatement(
                    "DELETE FROM hm.participant_ordinal WHERE release = ?")) {
                delete.setString(1, release);
                deleted = delete.executeUpdate();
            }
            int written = copy(from, to, table, defaultConsentGroup, release);
            return written + " participants" + (written == 0 ? "" : ", ordinals 1 to " + written)
                    + " (" + deleted + " rows replaced)";
        };
    }

    /**
     * The source's participants, as SQL: one row per Participant object, with blank values
     * as NULL, and {@code ?} the default consent group.
     */
    static String participants(String table) {
        return """
                SELECT id AS participant_id,
                       nullif(btrim(data->>'member_of_research_study'), '') AS research_study_id,
                       coalesce(nullif(btrim(data->>'consent_group_id'), ''), ?::text) AS consent_group
                FROM %s WHERE type = '%s'""".formatted(table, PARTICIPANT_TYPE);
    }

    /** Fails, listing every kind of problem, if any participant can't be numbered. */
    static void check(Connection from, String table, String defaultConsentGroup) throws SQLException, BadSourceData {
        String sql = """
                WITH p AS (%s),
                     d AS (SELECT DISTINCT * FROM p),
                     conflict AS (SELECT participant_id FROM d GROUP BY participant_id HAVING count(*) > 1)
                SELECT 'no member_of_research_study' AS problem, count(*) AS n,
                       (array_agg(participant_id ORDER BY participant_id COLLATE "C"))[1:%d] AS examples
                  FROM d WHERE research_study_id IS NULL
                UNION ALL
                SELECT 'no consent_group_id', count(*),
                       (array_agg(participant_id ORDER BY participant_id COLLATE "C"))[1:%d]
                  FROM d WHERE consent_group IS NULL
                UNION ALL
                SELECT 'different studies or consent groups in different objects with the same id', count(*),
                       (array_agg(participant_id ORDER BY participant_id COLLATE "C"))[1:%d]
                  FROM conflict
                """.formatted(participants(table), EXAMPLES, EXAMPLES, EXAMPLES);
        List<String> problems = new ArrayList<>();
        try (PreparedStatement statement = from.prepareStatement(sql)) {
            statement.setString(1, defaultConsentGroup);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long n = rows.getLong("n");
                    if (n > 0) {
                        List<?> examples = Arrays.asList((Object[]) rows.getArray("examples").getArray());
                        problems.add(n + " participants with " + rows.getString("problem") + " (e.g. "
                                + examples.stream().map(String::valueOf).reduce((a, b) -> a + ", " + b).orElse("")
                                + ")");
                    }
                }
            }
        }
        if (!problems.isEmpty()) {
            if (defaultConsentGroup == null && problems.stream().anyMatch(p -> p.contains("no consent_group_id"))) {
                problems.add("give --parse.default-consent-group=ID to use ID for those without one");
            }
            throw new BadSourceData(String.join("; ", problems));
        }
    }

    /** Copies the source's participants, numbered, into hm.participant_ordinal; returns how many. */
    private static int copy(Connection from, Connection to, String table, String defaultConsentGroup, String release)
            throws SQLException {
        String read = """
                SELECT participant_id, research_study_id, consent_group FROM (SELECT DISTINCT * FROM (%s) p) d
                ORDER BY consent_group COLLATE "C", research_study_id COLLATE "C", participant_id COLLATE "C"
                """.formatted(participants(table));
        try (CopyWriter copy = new CopyWriter(to, "hm.participant_ordinal",
                "release", "ordinal", "participant_id", "research_study_id", "consent_group");
                PreparedStatement statement = from.prepareStatement(read)) {
            statement.setFetchSize(FETCH_SIZE);
            statement.setString(1, defaultConsentGroup);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    copy.row(release, Math.addExact(copy.rows(), 1), rows.getString(1), rows.getString(2),
                            rows.getString(3));
                }
            }
            copy.finish();
            return copy.rows();
        }
    }
}
