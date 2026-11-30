package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.parse;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.Commands;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Command-line behavior that needs no database; filling a partition is in ParseParticipantOrdinalCommandPgTest. */
class ParseParticipantOrdinalCommandTest {

    private static int parse(String... args) {
        String[] all = new String[args.length + 1];
        all[0] = "parse-participant-ordinal";
        System.arraycopy(args, 0, all, 1, args.length);
        return Commands.dispatch(all).orElseThrow();
    }

    /** Runs the command, expecting a usage error, and returns what it wrote to standard error. */
    private static String errors(String... args) {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            assertThat(parse(args)).isEqualTo(CliCommand.EXIT_ERROR);
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    @Test
    void needsExactlyOneRelease() {
        assertThat(errors("--source.db.name=src")).contains("missing RELEASE");
        assertThat(errors("--source.db.name=src", "2026.10", "2026.11")).contains("expected one RELEASE");
    }

    @Test
    void releaseNamesAreChecked() {
        assertThat(errors("--source.db.name=src", "bad release")).contains("invalid release name: bad release");
        assertThat(errors("--source.db.name=src", ".2026")).contains("invalid release name");
        assertThat(errors("--source.db.name=src", "r".repeat(32))).contains("invalid release name");
        assertThat(ReleaseParseCommand.RELEASE.matcher("2026.10-rc_1").matches()).isTrue();
    }

    @Test
    void theSourceDatabaseIsRequired() {
        assertThat(errors("2026.10")).contains("missing --source.db.name");
    }

    @Test
    void numbersAreChecked() {
        assertThat(errors("--source.db.name=src", "--db.port=abc", "2026.10")).contains("--db.port must be a number");
        assertThat(errors("--source.db.name=src", "--source.db.port=x", "2026.10"))
                .contains("--source.db.port must be a number");
    }

    @Test
    void helpSucceeds() {
        assertThat(parse("--help")).isEqualTo(CliCommand.EXIT_OK);
    }

    @Test
    void unreachablePostgresIsAnError() {
        assertThat(parse("--db.host=127.0.0.1", "--db.port=1", "--source.db.name=src", "2026.10"))
                .isEqualTo(CliCommand.EXIT_ERROR);
    }

    @Test
    void copyTextEscapesItsSpecialCharacters() {
        assertThat(ReleaseParseCommand.copyText("a\\b\tc\nd\re")).isEqualTo("a\\\\b\\tc\\nd\\re");
        StringBuilder row = new StringBuilder();
        ReleaseParseCommand.appendRow(row, "2026.10", 7, "p\t1", null, "phs000001.c1");
        assertThat(row).hasToString("2026.10\t7\tp\\t1\t\\N\tphs000001.c1\n");
    }

    @Test
    void identifiersAreQuoted() {
        assertThat(ReleaseParseCommand.quote("dp_data")).isEqualTo("\"dp_data\"");
        assertThat(ReleaseParseCommand.quote("a\"b")).isEqualTo("\"a\"\"b\"");
    }
}
