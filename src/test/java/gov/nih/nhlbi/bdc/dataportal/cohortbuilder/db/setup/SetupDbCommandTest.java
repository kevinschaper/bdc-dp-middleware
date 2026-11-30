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

/** Command-line behavior that needs no database; running the scripts is in SetupDbCommandPgTest. */
class SetupDbCommandTest {

    private static int setup(String... args) {
        String[] all = new String[args.length + 1];
        all[0] = "setup-db";
        System.arraycopy(args, 0, all, 1, args.length);
        return Commands.dispatch(all).orElseThrow();
    }

    /** Runs setup-db, expecting a usage error, and returns what it wrote to standard error. */
    private static String setupErrors(String... args) {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            assertThat(setup(args)).isEqualTo(CliCommand.EXIT_ERROR);
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    @Test
    void unknownScriptsAreRejected() {
        assertThat(setupErrors("hm", "extra.sql", "meta"))
                .contains("unknown scripts: extra.sql, meta (choose from metadata, hm)");
    }

    @Test
    void theDatabaseComesFromTheScript() {
        assertThat(setupErrors("--db.name=mydb", "hm")).contains("--db.name isn't used");
    }

    @Test
    void numbersAreChecked() {
        assertThat(setupErrors("--db.port=abc")).contains("--db.port must be a number");
    }

    @Test
    void helpSucceeds() {
        assertThat(setup("--help")).isEqualTo(CliCommand.EXIT_OK);
    }

    /** No database, user or script is required: both scripts, as deploy_migrations, by default. */
    @Test
    void unreachablePostgresIsAnError() {
        assertThat(setup("--db.host=127.0.0.1", "--db.port=1")).isEqualTo(CliCommand.EXIT_ERROR);
    }

    @Test
    void eachScriptHasItsDatabase() {
        assertThat(SetupDbCommand.SCRIPTS).containsOnlyKeys("metadata", "hm");
        assertThat(SetupDbCommand.SCRIPTS.keySet()).containsExactly("metadata", "hm");
        assertThat(SetupDbCommand.SCRIPTS.get("metadata").database()).isEqualTo("bdc_dp_metadata");
        assertThat(SetupDbCommand.SCRIPTS.get("hm").database()).isEqualTo("bdc_dp_hm_index");
        assertThat(SetupDbCommand.DEFAULT_USER).isEqualTo("deploy_migrations");
    }

    @Test
    void bundledScriptsAreCopiesOfSchemaDb() throws Exception {
        assertThat(SetupDbCommand.script("hm")).isEqualTo(Files.readString(Path.of("schema/db/hm_index.sql")));
        assertThat(SetupDbCommand.script("metadata")).isEqualTo(Files.readString(Path.of("schema/db/metadata.sql")));
    }
}
