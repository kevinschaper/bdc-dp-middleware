package gov.nih.nhlbi.bdc.dataportal.cohortbuilder.cli;

import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostgresConnectionOptionsTest {

    @Test
    void thePortDefaultsToPgportThen5432() {
        assertThat(PostgresConnectionOptions.defaultPort("6543")).isEqualTo(6543);
        assertThat(PostgresConnectionOptions.defaultPort(" 6543 ")).isEqualTo(6543);
        assertThat(PostgresConnectionOptions.defaultPort(null)).isEqualTo(5432);
        assertThat(PostgresConnectionOptions.defaultPort(" ")).isEqualTo(5432);
        assertThatThrownBy(() -> PostgresConnectionOptions.defaultPort("x"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("PGPORT must be a number: x");
    }

    @Test
    void anExplicitPortWins() {
        PostgresConnectionOptions options = PostgresConnectionOptions.from(
                new DefaultApplicationArguments("--db.port=7000"), "db", "user");
        assertThat(options.port()).isEqualTo(7000);
        PostgresConnectionOptions source = PostgresConnectionOptions.prefixed(
                new DefaultApplicationArguments("--source.db.name=other"), "source.db", options);
        assertThat(source.port()).as("a second connection falls back to the first's port").isEqualTo(7000);
    }
}
