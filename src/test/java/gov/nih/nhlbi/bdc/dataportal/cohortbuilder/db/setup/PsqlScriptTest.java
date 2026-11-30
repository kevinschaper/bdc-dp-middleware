package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.setup;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PsqlScript against a session that records what it's sent; no database. */
class PsqlScriptTest {

    /** Records statements, \connect and \echo; answers queries with {@link #answers}. */
    private static final class Recording implements PsqlScript.Session {
        final List<String> sent = new ArrayList<>();
        Function<String, List<Map<String, String>>> answers = sql -> List.of();

        @Override
        public void execute(String sql) throws SQLException {
            if (sql.contains("FAIL")) {
                throw new SQLException("boom", "42601");
            }
            sent.add(sql);
        }

        @Override
        public List<Map<String, String>> query(String sql) {
            sent.add("query: " + sql);
            return answers.apply(sql);
        }

        @Override
        public void connect(String database) {
            sent.add("connect " + database);
        }

        @Override
        public void echo(String text) {
            sent.add("echo " + text);
        }
    }

    private static Map<String, String> row(String... labelsAndValues) {
        Map<String, String> row = new LinkedHashMap<>();
        for (int i = 0; i < labelsAndValues.length; i += 2) {
            row.put(labelsAndValues[i], labelsAndValues[i + 1]);
        }
        return row;
    }

    private static List<String> run(String script) throws Exception {
        Recording session = new Recording();
        new PsqlScript(session).run("t.sql", script);
        return session.sent;
    }

    @Test
    void splitsAtSemicolonsOutsideQuotesAndComments() throws Exception {
        assertThat(run("""
                -- a comment; not a statement
                SELECT 'a;b', "c;d";  /* x; y */ SELECT 1
                ;
                DO $$ BEGIN PERFORM 1; END $$;
                DO $body$ BEGIN RAISE NOTICE '$$;'; END $body$;
                SELECT 'it''s; fine';
                SELECT $1 FROM t;
                SELECT 2"""))
                .containsExactly(
                        "SELECT 'a;b', \"c;d\";",
                        "SELECT 1\n;",
                        "DO $$ BEGIN PERFORM 1; END $$;",
                        "DO $body$ BEGIN RAISE NOTICE '$$;'; END $body$;",
                        "SELECT 'it''s; fine';",
                        "SELECT $1 FROM t;",
                        "SELECT 2");
    }

    @Test
    void gexecRunsEachValue() throws Exception {
        Recording session = new Recording();
        session.answers = sql -> List.of(row("a", "CREATE x", "b", null), row("a", "CREATE y", "b", "CREATE z"));
        new PsqlScript(session).run("t.sql", "SELECT 'q'\n\\gexec\nSELECT 3;");
        assertThat(session.sent).containsExactly("query: SELECT 'q'", "CREATE x", "CREATE y", "CREATE z", "SELECT 3;");
    }

    @Test
    void gsetAndIfChooseTheBranch() throws Exception {
        Recording session = new Recording();
        session.answers = sql -> List.of(row("in_target", "t"));
        new PsqlScript(session).run("t.sql", """
                SELECT true AS in_target \\gset
                \\if :in_target
                \\connect postgres
                \\else
                SELECT 'not run';
                \\endif
                """);
        assertThat(session.sent).containsExactly("query: SELECT true AS in_target", "connect postgres");
    }

    @Test
    void skippedBranchesSendNothing() throws Exception {
        assertThat(run("""
                \\set flag off
                \\if :flag
                SELECT 'no';
                SELECT 'q'
                \\gexec
                \\connect other
                \\if true
                SELECT 'nested, still no';
                \\endif
                \\elif false
                SELECT 'no';
                \\else
                SELECT 'yes';
                \\endif
                """)).containsExactly("SELECT 'yes';");
    }

    @Test
    void variableDefaultsWithIsSet() throws Exception {
        String script = """
                \\if :{?drop_login_roles}
                \\else
                \\set drop_login_roles true
                \\endif
                \\if :drop_login_roles
                DROP ROLE r;
                \\endif
                DROP ROLE owner;
                """;
        assertThat(run(script)).containsExactly("DROP ROLE r;", "DROP ROLE owner;");

        Recording session = new Recording();
        new PsqlScript(session).set("drop_login_roles", "false").run("t.sql", script);
        assertThat(session.sent).containsExactly("DROP ROLE owner;");
    }

    @Test
    void echoSubstitutesVariables() throws Exception {
        assertThat(run("\\set who 'the admin'\n\\echo hello :who :'who' :missing\n"))
                .containsExactly("echo hello the admin 'the admin' :missing");
    }

    @Test
    void variablesPersistAcrossRuns() throws Exception {
        Recording session = new Recording();
        PsqlScript psql = new PsqlScript(session);
        psql.run("a.sql", "\\set ON_ERROR_STOP on\n\\set x yes\n");
        psql.run("b.sql", "\\if :x\nSELECT 1;\n\\endif\n");
        assertThat(session.sent).containsExactly("SELECT 1;");
        assertThat(psql.variable("ON_ERROR_STOP")).isEqualTo("on");
    }

    @Test
    void aFailedStatementStopsTheScriptAndSaysWhere() {
        Recording session = new Recording();
        assertThatThrownBy(() -> new PsqlScript(session).run("t.sql", "SELECT 1;\n\n-- c\nSELECT FAIL;\nSELECT 2;"))
                .isInstanceOf(PsqlScript.StatementFailed.class)
                .hasMessage("t.sql:4: boom")
                .satisfies(e -> assertThat(((PsqlScript.StatementFailed) e).line()).isEqualTo(4));
        assertThat(session.sent).containsExactly("SELECT 1;");
    }

    @Test
    void scriptErrorsAreReported() {
        assertThatThrownBy(() -> run("\\copy t from x\n")).hasMessageContaining("unsupported psql command \\copy");
        assertThatThrownBy(() -> run("\\if maybe\n\\endif\n")).hasMessageContaining("Boolean expected");
        assertThatThrownBy(() -> run("\\if true\n")).hasMessageContaining("\\if without \\endif");
        assertThatThrownBy(() -> run("\\endif\n")).hasMessageContaining("\\endif without \\if");
        assertThatThrownBy(() -> run("\\gexec\n")).hasMessageContaining("no query before it");
        assertThatThrownBy(() -> run("SELECT 'open;\n")).hasMessageContaining("unterminated ' quote");
    }

    @Test
    void psqlBooleans() {
        for (String yes : List.of("true", "T", "tr", "yes", "y", "on", "ON", "1")) {
            assertThat(PsqlScript.parseBool(yes)).as(yes).isTrue();
        }
        for (String no : List.of("false", "f", "no", "n", "off", "of", "0")) {
            assertThat(PsqlScript.parseBool(no)).as(no).isFalse();
        }
        for (String bad : List.of("", "o", "maybe", "2", ":{?x}")) {
            assertThat(PsqlScript.parseBool(bad)).as(bad).isNull();
        }
    }
}
