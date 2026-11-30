package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.setup;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.CliCommand;
import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli.Commands;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Command-line behavior that needs no database; running the scripts is in BootstrapCommandPgTest. */
class BootstrapCommandTest {

    private static int bootstrap(String... args) {
        String[] all = new String[args.length + 1];
        all[0] = "bootstrap";
        System.arraycopy(args, 0, all, 1, args.length);
        return Commands.dispatch(all).orElseThrow();
    }

    /** Runs bootstrap, expecting a usage error, and returns what it wrote to standard error. */
    private static String errors(String... args) {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            assertThat(bootstrap(args)).isEqualTo(CliCommand.EXIT_ERROR);
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    @Test
    void databaseAndUserAreRequired() {
        assertThat(errors()).contains("missing --db.name, --db.user");
        assertThat(errors("--db.name=postgres")).contains("missing --db.user").doesNotContain("--db.name,");
    }

    @Test
    void optionsAreChecked() {
        assertThat(errors("--db.name=d", "--db.user=u", "--db.port=abc")).contains("--db.port must be a number");
        assertThat(errors("--db.name=d", "--db.user=u", "--bootstrap.clean=maybe"))
                .contains("--bootstrap.clean must be true or false");
        assertThat(errors("--db.name=d", "--db.user=u", "--bootstrap.drop-login-roles=false"))
                .contains("--bootstrap.drop-login-roles needs --bootstrap.clean");
        assertThat(errors("--db.name=d", "--db.user=u", "extra")).contains("unexpected arguments: extra");
    }

    @Test
    void helpSucceeds() {
        assertThat(bootstrap("--help")).isEqualTo(CliCommand.EXIT_OK);
        assertThat(Commands.all()).containsKey("bootstrap");
    }

    @Test
    void unreachablePostgresIsAnError() {
        assertThat(bootstrap("--db.host=127.0.0.1", "--db.port=1", "--db.name=d", "--db.user=u", "--bootstrap.clean"))
                .isEqualTo(CliCommand.EXIT_ERROR);
    }

    @Test
    void bundledScriptsAreCopiesOfSchemaDb() throws Exception {
        assertThat(SetupDbCommand.read(BootstrapCommand.BOOTSTRAP))
                .isEqualTo(Files.readString(Path.of("schema/db/bootstrap.sql")));
        assertThat(SetupDbCommand.read(BootstrapCommand.CLEAN))
                .isEqualTo(Files.readString(Path.of("schema/db/bootstrap-clean.sql")));
    }

    /** Every backslash command the bundled scripts use is one PsqlScript runs. */
    @Test
    void theScriptsUseOnlySupportedPsqlCommands() throws Exception {
        for (String resource : new String[] {BootstrapCommand.BOOTSTRAP, BootstrapCommand.CLEAN}) {
            String sql = SetupDbCommand.read(resource).replaceAll("--[^\\n]*", "");
            var commands = java.util.regex.Pattern.compile("\\\\(\\w+)").matcher(sql);
            while (commands.find()) {
                assertThat(commands.group(1)).as(resource)
                        .isIn("set", "unset", "gset", "gexec", "if", "elif", "else", "endif", "connect", "c", "echo");
            }
        }
    }
}
