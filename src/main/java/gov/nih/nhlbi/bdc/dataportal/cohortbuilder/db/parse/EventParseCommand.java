package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.PostgresConnectionOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The shared part of the parse-x commands that fill one BDC-HM class's rows of hm.event:
 * {@code parse-condition-event}, {@code parse-measurement-observation-event}. A subclass
 * names its class and turns one object into a row ({@link #parse}); everything else is
 * here.
 *
 * <p>The objects of type {@link #sourceType()} are read from the source ordered by id, so
 * the objects with the same id from different files come together. The same object
 * loaded from several files is written once, with the first file name in byte order; an
 * id with different content in different files is skipped. source_file is the file's
 * name without its directories. A required value that's missing ({@link #required()}) is
 * written as {@value #NOT_AVAILABLE}. A record is skipped when a value is present but bad,
 * or when its {@code associated_participant} has no ordinal in the release. Everything
 * skipped or filled in is counted in the log, with example ids.
 *
 * <p>Memory doesn't grow with the data: the source is read through a cursor, and the
 * ordinals are looked up {@value #LOOKUP_BATCH} records at a time ({@link Batch}), on a
 * second connection to the target, through hm.participant_ordinal's unique
 * (release, participant_id) index.
 *
 * <p>It deletes only the release's rows of its source_class, so the other classes' rows
 * stay. It stops, changing nothing, when the release has no participant ordinals.
 */
public abstract class EventParseCommand extends ReleaseParseCommand {

    /** Written for a required value that's missing. */
    public static final String NOT_AVAILABLE = "N/A";

    static final String NO_ORDINAL = "with no participant_ordinal for associated_participant in this release";
    static final String CONFLICT = "with different content in different files with the same id";

    /** How many records share one ordinal lookup. */
    static final int LOOKUP_BATCH = 10_000;

    /** hm.event's columns, in the order of the COPY and of a row's values. */
    static final String[] COLUMNS = {"release", "source_record_id", "source_class", "source_file",
            "record_provenance", "ordinal", "visit_id", "age_start_days", "age_end_days", "age_start_slot", "concept",
            "status", "relationship", "value_numeric", "value_operator", "unit"};
    static final int RELEASE = 0;
    static final int SOURCE_RECORD_ID = 1;
    static final int SOURCE_CLASS = 2;
    static final int SOURCE_FILE = 3;
    static final int RECORD_PROVENANCE = 4;
    static final int ORDINAL = 5;
    static final int VISIT_ID = 6;
    static final int AGE_START_DAYS = 7;
    static final int AGE_END_DAYS = 8;
    static final int AGE_START_SLOT = 9;
    static final int CONCEPT = 10;
    static final int STATUS = 11;
    static final int RELATIONSHIP = 12;
    static final int VALUE_NUMERIC = 13;
    static final int VALUE_OPERATOR = 14;
    static final int UNIT = 15;

    /** Reads numbers exactly, as they were written: decimals as BigDecimal, trailing zeros kept. */
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();
    private static final BigDecimal MIN_INT = BigDecimal.valueOf(Integer.MIN_VALUE);
    private static final BigDecimal MAX_INT = BigDecimal.valueOf(Integer.MAX_VALUE);

    private static final Logger log = LoggerFactory.getLogger(EventParseCommand.class);

    /** The json_object type of the objects read, e.g. "Condition". */
    protected abstract String sourceType();

    /** The source_class written, e.g. "Condition". */
    protected abstract String sourceClass();

    /**
     * The columns that are written as {@value #NOT_AVAILABLE} when missing, by index, with the
     * BDC-HM slot each comes from, for the log. Sorted, so the log lines come out in column
     * order.
     */
    protected abstract SortedMap<Integer, String> required();

    /**
     * One object as its pending row ({@link #newRow}), with the ordinal still null, and the
     * required columns null when missing.
     *
     * @throws BadValue when a value is present but can't be used
     */
    protected abstract Pending parse(String release, String id, String file, JsonNode object) throws BadValue;

    @Override
    protected String fills() {
        return "hm.event (" + sourceClass() + ")";
    }

    @Override
    protected Fill fill(ApplicationArguments args) {
        return this::fill;
    }

    /**
     * A record parsed, waiting for its participant's ordinal: its row, its participant, and
     * notes on what was decided for it, counted in the log if it's written.
     */
    record Pending(String id, String participant, Object[] row, List<String> notes) {
        Pending(String id, String participant, Object[] row) {
            this(id, participant, row, List.of());
        }
    }

    /** A row with the columns every event has; the rest are null. */
    Object[] newRow(String release, String id, String file) {
        Object[] row = new Object[COLUMNS.length];
        row[RELEASE] = release;
        row[SOURCE_RECORD_ID] = id;
        row[SOURCE_CLASS] = sourceClass();
        row[SOURCE_FILE] = file;
        return row;
    }

    /**
     * The finished row, with {@code ordinal} and {@value #NOT_AVAILABLE} for a missing
     * required value, counting those and the record's notes in {@code noted}; or null when
     * the participant has no ordinal.
     */
    Object[] complete(Pending record, Integer ordinal, Problems noted) {
        if (ordinal == null) {
            return null;
        }
        Object[] row = record.row().clone();
        row[ORDINAL] = ordinal;
        for (Map.Entry<Integer, String> column : required().entrySet()) {
            if (row[column.getKey()] == null) {
                row[column.getKey()] = NOT_AVAILABLE;
                noted.add("with no " + column.getValue() + " (written as " + NOT_AVAILABLE + ")", record.id());
            }
        }
        for (String note : record.notes()) {
            noted.add(note, record.id());
        }
        return row;
    }

    private String fill(Run run) throws SQLException, BadSourceData {
        Connection to = run.to();
        String release = run.release();
        if (!hasParticipants(to, release)) {
            throw new BadSourceData("release " + release + " has no participants in hm.participant_ordinal; "
                    + "run parse-participant-ordinal for it first");
        }
        int deleted;
        try (PreparedStatement delete = to.prepareStatement(
                "DELETE FROM hm.event WHERE release = ? AND source_class = ?")) {
            delete.setString(1, release);
            delete.setString(2, sourceClass());
            deleted = delete.executeUpdate();
        }

        Problems skipped = new Problems();
        Problems noted = new Problems();
        String read = "SELECT id, file_path, data::text FROM " + run.table() + " WHERE type = ? "
                + "ORDER BY id COLLATE \"C\", file_path COLLATE \"C\"";
        int written;
        try (OrdinalLookup ordinals = new OrdinalLookup(run.target(), release);
                CopyWriter copy = new CopyWriter(to, "hm.event", COLUMNS);
                PreparedStatement statement = run.from().prepareStatement(read)) {
            Batch batch = new Batch(copy, ordinals, skipped, noted);
            statement.setFetchSize(FETCH_SIZE);
            statement.setString(1, sourceType());
            try (ResultSet rows = statement.executeQuery()) {
                String id = null;       // the id being collected
                String file = null;     // its first file
                String data = null;     // its first object, as jsonb text (normalized, so equal objects are equal text)
                boolean conflict = false;
                while (rows.next()) {
                    if (rows.getString(1).equals(id)) {
                        conflict |= !rows.getString(3).equals(data);
                        continue;
                    }
                    add(batch, release, id, file, data, conflict, skipped);
                    id = rows.getString(1);
                    file = rows.getString(2);
                    data = rows.getString(3);
                    conflict = false;
                }
                add(batch, release, id, file, data, conflict, skipped);
            }
            batch.flush();
            copy.finish();
            written = copy.rows();
        }

        for (String line : noted.lines()) {
            log.info("{} records {}", sourceType(), line);
        }
        for (String line : skipped.lines()) {
            log.warn("Skipped {} records {}", sourceType(), line);
        }
        return written + " " + sourceClass() + " events written, " + skipped.total() + " records skipped ("
                + deleted + " rows replaced)";
    }

    /** Queues one record, or counts why it was skipped. Does nothing for a null id (before the first row). */
    private void add(Batch batch, String release, String id, String file, String data, boolean conflict,
            Problems skipped) throws SQLException {
        if (id == null) {
            return;
        }
        if (conflict) {
            skipped.add(CONFLICT, id);
            return;
        }
        try {
            batch.add(parse(release, id, fileName(file), JSON.readTree(data)));
        } catch (BadValue e) {
            skipped.add(e.getMessage(), id);
        }
    }

    /** Whether the release has any rows in hm.participant_ordinal. */
    static boolean hasParticipants(Connection to, String release) throws SQLException {
        try (PreparedStatement statement = to.prepareStatement(
                "SELECT EXISTS (SELECT FROM hm.participant_ordinal WHERE release = ?)")) {
            statement.setString(1, release);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    /**
     * Looks up participants' ordinals in the release, a batch at a time, through the
     * unique (release, participant_id) index, on its own connection: the transaction's
     * connection is busy with the COPY. hm.participant_ordinal was committed by
     * parse-participant-ordinal, so this connection sees the same rows.
     */
    static final class OrdinalLookup implements AutoCloseable {
        private final Connection connection;
        private final PreparedStatement statement;

        OrdinalLookup(PostgresConnectionOptions target, String release) throws SQLException {
            connection = target.dataSource().getConnection();
            try {
                connection.setReadOnly(true);
                statement = connection.prepareStatement("SELECT participant_id, ordinal FROM hm.participant_ordinal "
                        + "WHERE release = ? AND participant_id = ANY (?)");
                statement.setString(1, release);
            } catch (SQLException e) {
                connection.close();
                throw e;
            }
        }

        /** The ordinals of those of {@code participants} that are in the release. */
        Map<String, Integer> ordinals(Set<String> participants) throws SQLException {
            Map<String, Integer> ordinals = new HashMap<>(participants.size() * 2);
            statement.setArray(2, connection.createArrayOf("text", participants.toArray()));
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ordinals.put(rows.getString(1), rows.getInt(2));
                }
            }
            return ordinals;
        }

        @Override
        public void close() throws SQLException {
            connection.close();
        }
    }

    /**
     * Records waiting for their participants' ordinals: up to {@value #LOOKUP_BATCH}, then
     * one lookup for the batch, and its rows are written or skipped. So memory holds one
     * batch, however many participants and records there are.
     */
    final class Batch {
        private final CopyWriter copy;
        private final OrdinalLookup lookup;
        private final Problems skipped;
        private final Problems noted;
        private final List<Pending> pending = new ArrayList<>(LOOKUP_BATCH);

        Batch(CopyWriter copy, OrdinalLookup lookup, Problems skipped, Problems noted) {
            this.copy = copy;
            this.lookup = lookup;
            this.skipped = skipped;
            this.noted = noted;
        }

        void add(Pending record) throws SQLException {
            pending.add(record);
            if (pending.size() >= LOOKUP_BATCH) {
                flush();
            }
        }

        void flush() throws SQLException {
            if (pending.isEmpty()) {
                return;
            }
            Set<String> participants = new LinkedHashSet<>();
            for (Pending p : pending) {
                if (p.participant() != null) {
                    participants.add(p.participant());
                }
            }
            Map<String, Integer> ordinals = participants.isEmpty() ? Map.of() : lookup.ordinals(participants);
            for (Pending p : pending) {
                Object[] row = complete(p, p.participant() == null ? null : ordinals.get(p.participant()), noted);
                if (row == null) {
                    skipped.add(NO_ORDINAL, p.id());
                } else {
                    copy.row(row);
                }
            }
            pending.clear();
        }
    }

    /** A value that's present but can't be used; its message is the kind of problem. */
    static final class BadValue extends Exception {
        BadValue(String field, String why) {
            super("with a bad " + field + " (" + why + ")");
        }
    }

    /** The field's value as text; null when it's missing, null or blank. */
    static String text(JsonNode object, String field) throws BadValue {
        return text(object, field, field);
    }

    /** {@link #text(JsonNode, String)}, naming the field {@code path} in a problem. */
    static String text(JsonNode object, String field, String path) throws BadValue {
        JsonNode value = object == null ? null : object.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isContainer()) {
            throw new BadValue(path, "not a single value");
        }
        String text = value.asString();
        return text.isBlank() ? null : text;
    }

    /** The field's object; null when it's missing or null. */
    static JsonNode object(JsonNode object, String field) throws BadValue {
        JsonNode value = object.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isObject()) {
            throw new BadValue(field, "not an object");
        }
        return value;
    }

    /** The field's number, exactly; null when it's missing or null. */
    static BigDecimal number(JsonNode object, String field, String path) throws BadValue {
        JsonNode value = object == null ? null : object.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isNumber()) {
            throw new BadValue(path, "not a number");
        }
        return value.decimalValue();
    }

    /** The field's whole number of days; null when it's missing or null. */
    static Integer days(JsonNode object, String field) throws BadValue {
        BigDecimal number = number(object, field, field);
        if (number == null) {
            return null;
        }
        if (number.stripTrailingZeros().scale() > 0) {
            throw new BadValue(field, "not a whole number");
        }
        if (number.compareTo(MIN_INT) < 0 || number.compareTo(MAX_INT) > 0) {
            throw new BadValue(field, "out of range");
        }
        return number.intValueExact();
    }

    /** The last part of a path, with either separator. */
    static String fileName(String path) {
        return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
    }

    /** The usage text of an event command; {@code details} are its own lines, each starting with two spaces. */
    static String eventUsage(String command, String sourceType, String details) {
        return """
                Usage: java -jar app.jar %1$s --source.db.name=DATABASE [OPTIONS] RELEASE
                  Fills RELEASE's %2$s rows
                  of hm.event from the source json_object table's %2$s objects
                  (written by the load command), in one transaction: creates the release's
                  missing hm partitions (hm.create_release_partitions), then replaces the
                  release's rows of this class; other classes' rows stay. Each row's ordinal is
                  its associated_participant's in hm.participant_ordinal, so run
                  parse-participant-ordinal for the release first.
                %3$s  Skipped and logged: records whose participant has no ordinal, with a bad
                  value (e.g. an age that isn't a whole number), or whose id has different
                  content in different files.
                %4$sExit status: 0 filled (some records may have been skipped: see the log), 1 the
                  release has no participants or a statement failed (nothing changed), 2 usage
                  error, PostgreSQL unavailable, or a database is missing.
                """.formatted(command, sourceType, details, connectionUsage());
    }
}
