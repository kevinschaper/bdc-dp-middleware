package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.setup;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import gov.nih.nhlbi.bdc.dataportal.cohortbuilder.db.load.JsonObjectPathLoader;

/**
 * Runs a psql script without psql, for servers and containers that don't have it. It
 * covers the subset of psql that bootstrap.sql and bootstrap-clean.sql (in
 * src/main/resources/db) use, and rejects any other backslash command, so a script that
 * needs more fails instead of running differently than under psql.
 *
 * <p>SQL is split into statements at semicolons outside quotes ({@code '...'},
 * {@code "..."}, {@code $tag$...$tag$}) and comments, and each statement is sent on its
 * own, autocommitted, as psql does. Backslash commands:
 * <ul>
 *   <li>{@code \set NAME [VALUE...]}, <code>&#92;unset NAME</code>: psql variables;
 *       {@code ON_ERROR_STOP} is accepted and has no effect, since any error stops the script.
 *   <li>{@code \gset}: runs the pending query, which must return one row, and sets a
 *       variable for each column (unset when null).
 *   <li>{@code \gexec}: runs the pending query and runs each non-null value it returns
 *       as a statement.
 *   <li>{@code \if}, {@code \elif}, {@code \else}, {@code \endif}, with psql's boolean
 *       values (true/false, on/off, yes/no, 1/0, and their prefixes, e.g. {@code t}).
 *   <li>{@code \connect DATABASE} ({@code \c}): reconnects, same server and user.
 *   <li>{@code \echo TEXT...}: logs the text.
 * </ul>
 * Variables are substituted only in backslash commands' arguments, as {@code :NAME},
 * {@code :'NAME'} (a quoted literal) and {@code :{?NAME}} (TRUE or FALSE, whether it is
 * set); an unset {@code :NAME} is left as it is, as in psql. SQL text is sent unchanged,
 * so a script can't use variables in its SQL. {@code E'...'} strings with backslash
 * escapes aren't recognized.
 *
 * <p>One instance keeps its variables across {@link #run} calls, like one psql session
 * that several files are pasted into.
 */
public final class PsqlScript {

    /** Where the statements go: one database session that can switch databases. */
    public interface Session {

        /** Runs one statement. */
        void execute(String sql) throws SQLException;

        /** Runs one query: its rows, each column label to its text value (null stays null). */
        List<Map<String, String>> query(String sql) throws SQLException;

        /** Switches to {@code database}: same server, user and password. */
        void connect(String database) throws SQLException;

        /** Shows {@code text} from {@code \echo}. */
        void echo(String text);
    }

    /** A script error that isn't the server's: an unknown command, a bad \if, a missing \endif. */
    public static final class ScriptException extends Exception {
        ScriptException(String message) {
            super(message);
        }
    }

    /** A statement the server rejected, with the line of the script it started on. */
    public static final class StatementFailed extends Exception {
        private final int line;

        StatementFailed(String script, int line, SQLException cause) {
            super(script + ":" + line + ": " + cause.getMessage(), cause);
            this.line = line;
        }

        public int line() {
            return line;
        }

        @Override
        public synchronized SQLException getCause() {
            return (SQLException) super.getCause();
        }
    }

    private static final Pattern DOLLAR_TAG = Pattern.compile("\\$([A-Za-z_][A-Za-z_0-9]*)?\\$");
    private static final Pattern VARIABLE = Pattern.compile(":(?:'([A-Za-z_][A-Za-z_0-9]*)'"
            + "|\\{\\?([A-Za-z_][A-Za-z_0-9]*)}|([A-Za-z_][A-Za-z_0-9]*))");

    private final Session session;
    private final Map<String, String> variables = new HashMap<>();

    public PsqlScript(Session session) {
        this.session = session;
    }

    /** Sets a psql variable before a script runs, like {@code psql -v NAME=VALUE}. */
    public PsqlScript set(String name, String value) {
        variables.put(name, value);
        return this;
    }

    /** The current value of a psql variable, or null if unset. */
    public String variable(String name) {
        return variables.get(name);
    }

    /**
     * Runs {@code text}; {@code name} identifies it in errors. Stops at the first error:
     * the statements before it stay committed.
     */
    public void run(String name, String text) throws SQLException, ScriptException, StatementFailed {
        new Runner(name, text).run();
    }

    /** One pass over one script. */
    private final class Runner {
        private final String name;
        private final String text;
        private final StringBuilder pending = new StringBuilder();
        private final Deque<Branch> branches = new ArrayDeque<>();
        private int line = 1;
        private int pendingLine = 1;  // where the pending statement starts

        Runner(String name, String text) {
            this.name = name;
            this.text = text;
        }

        void run() throws SQLException, ScriptException, StatementFailed {
            int i = 0;
            int n = text.length();
            while (i < n) {
                char c = text.charAt(i);
                char next = i + 1 < n ? text.charAt(i + 1) : '\0';
                if (c == '-' && next == '-') {
                    i = skipLineComment(i);
                } else if (c == '/' && next == '*') {
                    i = skipBlockComment(i);
                } else if (c == '\'' || c == '"') {
                    i = copyQuoted(i, c);
                } else if (c == '$' && dollarTag(i) != null) {
                    i = copyDollarQuoted(i, dollarTag(i));
                } else if (c == ';') {
                    append(";");
                    i++;
                    if (active()) {
                        execute(pending.toString());
                    }
                    clear();
                } else if (c == '\\') {
                    int end = text.indexOf('\n', i);
                    end = end < 0 ? n : end;
                    command(text.substring(i + 1, end));
                    i = end;
                } else {
                    append(String.valueOf(c));
                    i++;
                }
            }
            if (!branches.isEmpty()) {
                throw new ScriptException(name + ": \\if without \\endif");
            }
            if (active() && !pending.isEmpty()) {
                execute(pending.toString());  // psql runs an unterminated last statement too
            }
        }

        private int skipLineComment(int i) {
            int end = text.indexOf('\n', i);
            return end < 0 ? text.length() : end;  // the newline itself is copied next
        }

        private int skipBlockComment(int i) throws ScriptException {
            int depth = 0;
            int j = i;
            while (j < text.length()) {
                if (text.startsWith("/*", j)) {
                    depth++;
                    j += 2;
                } else if (text.startsWith("*/", j)) {
                    depth--;
                    j += 2;
                    if (depth == 0) {
                        countLines(text.substring(i, j));
                        if (!pending.isEmpty()) {
                            pending.append(' ');
                        }
                        return j;
                    }
                } else {
                    j++;
                }
            }
            throw new ScriptException(name + ":" + line + ": unterminated /* comment");
        }

        private int copyQuoted(int i, char quote) throws ScriptException {
            int j = i + 1;
            while (j < text.length()) {
                if (text.charAt(j) == quote) {
                    if (j + 1 < text.length() && text.charAt(j + 1) == quote) {
                        j += 2;  // a doubled quote inside
                        continue;
                    }
                    append(text.substring(i, j + 1));
                    return j + 1;
                }
                j++;
            }
            throw new ScriptException(name + ":" + line + ": unterminated " + quote + " quote");
        }

        private int copyDollarQuoted(int i, String tag) throws ScriptException {
            int end = text.indexOf(tag, i + tag.length());
            if (end < 0) {
                throw new ScriptException(name + ":" + line + ": unterminated " + tag + " quote");
            }
            append(text.substring(i, end + tag.length()));
            return end + tag.length();
        }

        /** The $tag$ starting at {@code i}, or null if it isn't one (e.g. a $1 parameter). */
        private String dollarTag(int i) {
            if (i > 0 && (Character.isLetterOrDigit(text.charAt(i - 1)) || text.charAt(i - 1) == '_')) {
                return null;
            }
            Matcher m = DOLLAR_TAG.matcher(text).region(i, text.length());
            return m.lookingAt() ? m.group() : null;
        }

        /** Adds to the pending statement; whitespace before a statement is dropped. */
        private void append(String s) {
            if (pending.isEmpty()) {
                if (s.isBlank()) {
                    countLines(s);
                    return;
                }
                pendingLine = line + leadingNewlines(s);
            }
            pending.append(s);
            countLines(s);
        }

        private int leadingNewlines(String s) {
            int count = 0;
            for (int k = 0; k < s.length() && Character.isWhitespace(s.charAt(k)); k++) {
                if (s.charAt(k) == '\n') {
                    count++;
                }
            }
            return count;
        }

        private void countLines(String s) {
            line += (int) s.chars().filter(ch -> ch == '\n').count();
        }

        private void clear() {
            pending.setLength(0);
        }

        private boolean active() {
            return branches.stream().allMatch(Branch::active);
        }

        private void command(String commandLine) throws SQLException, ScriptException, StatementFailed {
            String[] parts = commandLine.strip().split("\\s+", 2);
            String command = parts[0];
            String rest = parts.length > 1 ? parts[1] : "";
            switch (command) {
                case "if" -> {
                    boolean enclosingActive = active();
                    boolean value = enclosingActive && bool(arguments(rest));
                    branches.push(new Branch(enclosingActive, value));
                }
                case "elif" -> {
                    Branch branch = current("\\elif");
                    if (branch.inElse) {
                        throw new ScriptException(where() + "\\elif after \\else");
                    }
                    branch.take(branch.enclosingActive && !branch.taken && bool(arguments(rest)));
                }
                case "else" -> {
                    Branch branch = current("\\else");
                    if (branch.inElse) {
                        throw new ScriptException(where() + "\\else after \\else");
                    }
                    branch.inElse = true;
                    branch.take(branch.enclosingActive && !branch.taken);
                }
                case "endif" -> {
                    current("\\endif");
                    branches.pop();
                }
                default -> {
                    if (active()) {
                        other(command, rest);
                    } else if (command.equals("gset") || command.equals("gexec")) {
                        clear();  // a skipped query is dropped with its \g command
                    }
                }
            }
        }

        private void other(String command, String rest) throws SQLException, ScriptException, StatementFailed {
            switch (command) {
                case "set" -> {
                    List<String> args = arguments(rest);
                    if (args.isEmpty()) {
                        throw new ScriptException(where() + "\\set needs a variable name");
                    }
                    variables.put(args.getFirst(), String.join("", args.subList(1, args.size())));
                }
                case "unset" -> {
                    List<String> args = arguments(rest);
                    if (args.size() != 1) {
                        throw new ScriptException(where() + "\\unset needs one variable name");
                    }
                    variables.remove(args.getFirst());
                }
                case "gset" -> gset();
                case "gexec" -> gexec();
                case "connect", "c" -> {
                    List<String> args = arguments(rest);
                    if (args.size() != 1) {
                        throw new ScriptException(where() + "\\connect takes one database name here");
                    }
                    session.connect(args.getFirst());
                }
                case "echo" -> session.echo(String.join(" ", arguments(rest)));
                default -> throw new ScriptException(where() + "unsupported psql command \\" + command);
            }
        }

        private void gset() throws SQLException, ScriptException, StatementFailed {
            String sql = takePending("\\gset");
            List<Map<String, String>> rows = query(sql);
            if (rows.size() != 1) {
                throw new ScriptException(where() + "\\gset query returned " + rows.size() + " rows, not 1");
            }
            for (Map.Entry<String, String> column : rows.getFirst().entrySet()) {
                if (column.getValue() == null) {
                    variables.remove(column.getKey());
                } else {
                    variables.put(column.getKey(), column.getValue());
                }
            }
        }

        private void gexec() throws SQLException, ScriptException, StatementFailed {
            String sql = takePending("\\gexec");
            for (Map<String, String> row : query(sql)) {
                for (String statement : row.values()) {
                    if (statement != null) {
                        execute(statement);
                    }
                }
            }
        }

        private String takePending(String command) throws ScriptException {
            String sql = pending.toString();
            clear();
            if (sql.isEmpty()) {
                throw new ScriptException(where() + command + " with no query before it");
            }
            return sql;
        }

        private void execute(String sql) throws SQLException, StatementFailed {
            try {
                session.execute(sql.strip());
            } catch (SQLException e) {
                throw failure(e);
            }
        }

        private List<Map<String, String>> query(String sql) throws SQLException, StatementFailed {
            try {
                return session.query(sql.strip());
            } catch (SQLException e) {
                throw failure(e);
            }
        }

        /** The server's error, with where it happened; a lost connection is passed on as is. */
        private StatementFailed failure(SQLException e) throws SQLException {
            SQLException unavailable = JsonObjectPathLoader.connectionFailure(e);
            if (unavailable != null) {
                throw unavailable;
            }
            return new StatementFailed(name, pendingLine, e);
        }

        private Branch current(String command) throws ScriptException {
            if (branches.isEmpty()) {
                throw new ScriptException(where() + command + " without \\if");
            }
            return branches.peek();
        }

        private String where() {
            return name + ":" + line + ": ";
        }

        /** The arguments of a backslash command, with variables substituted. */
        private List<String> arguments(String rest) throws ScriptException {
            List<String> args = new ArrayList<>();
            int i = 0;
            while (i < rest.length()) {
                char c = rest.charAt(i);
                if (Character.isWhitespace(c)) {
                    i++;
                } else if (c == '\'') {
                    int end = rest.indexOf('\'', i + 1);
                    if (end < 0) {
                        throw new ScriptException(where() + "unterminated quote in \\ command");
                    }
                    args.add(rest.substring(i + 1, end));
                    i = end + 1;
                } else {
                    int end = i;
                    while (end < rest.length() && !Character.isWhitespace(rest.charAt(end))) {
                        end++;
                    }
                    args.add(substitute(rest.substring(i, end)));
                    i = end;
                }
            }
            return args;
        }

        private String substitute(String word) {
            Matcher m = VARIABLE.matcher(word);
            StringBuilder out = new StringBuilder();
            while (m.find()) {
                String replacement;
                if (m.group(1) != null) {
                    String value = variables.get(m.group(1));
                    replacement = value == null ? m.group() : "'" + value.replace("'", "''") + "'";
                } else if (m.group(2) != null) {
                    replacement = variables.containsKey(m.group(2)) ? "TRUE" : "FALSE";
                } else {
                    String value = variables.get(m.group(3));
                    replacement = value == null ? m.group() : value;
                }
                m.appendReplacement(out, Matcher.quoteReplacement(replacement));
            }
            m.appendTail(out);
            return out.toString();
        }

        private boolean bool(List<String> args) throws ScriptException {
            if (args.size() != 1) {
                throw new ScriptException(where() + "\\if needs one value, got " + args);
            }
            Boolean value = parseBool(args.getFirst());
            if (value == null) {
                throw new ScriptException(where() + "unrecognized value \"" + args.getFirst()
                        + "\" for \\if: Boolean expected");
            }
            return value;
        }
    }

    /** psql's boolean values: true/false, yes/no, on/off, 1/0, any case, and unique prefixes. */
    static Boolean parseBool(String value) {
        String v = value.strip().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) {
            return null;
        }
        if ("true".startsWith(v) || "yes".startsWith(v) || v.equals("1")) {
            return true;
        }
        if ("false".startsWith(v) || "no".startsWith(v) || v.equals("0")) {
            return false;
        }
        if (v.length() >= 2 && "on".startsWith(v)) {
            return true;
        }
        if (v.length() >= 2 && "off".startsWith(v)) {
            return false;
        }
        return null;
    }

    /** One \if ... \endif. */
    private static final class Branch {
        final boolean enclosingActive;
        boolean active;
        boolean taken;
        boolean inElse;

        Branch(boolean enclosingActive, boolean active) {
            this.enclosingActive = enclosingActive;
            take(active);
        }

        void take(boolean value) {
            active = value;
            taken |= value;
        }

        boolean active() {
            return active;
        }
    }
}
