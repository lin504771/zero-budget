package com.zachary.zero_budget.ingestion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;

import org.assertj.db.type.Source;
import org.assertj.db.type.Table;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import com.zachary.zero_budget.PostgresContainerConfig;

/**
 * End-to-end ingestion tests against a real Postgres (Step 3 of the guide).
 *
 * <p>How this differs from {@link IngestionServiceTest}:
 * <ul>
 *   <li>{@code @SpringBootTest} starts the <em>whole</em> application, not just the database
 *       layer, so it is the closest thing to production.</li>
 *   <li>There is no automatic rollback here. Data is really committed, as in production. That is
 *       what makes it possible to test commit behaviour and concurrent imports, which a
 *       rolled-back test transaction can't show. The price: tests must clean up after
 *       themselves, which {@link #cleanDatabase()} does.</li>
 * </ul>
 *
 * <p>TODO (yours): fill in the test bodies and remove {@code @Disabled}. Put any extra CSV files
 * you need in {@code src/test/resources/fixtures/}.
 */
@SpringBootTest
@Import(PostgresContainerConfig.class)
class IngestionIntegrationTest {

    @Autowired
    private IngestionService service;

    @Autowired
    private JdbcTemplate jdbc;

    // The same Flyway object Spring Boot used to run the migrations at startup.
    @Autowired
    private Flyway flyway;

    private static Path fixture(String name) throws IOException {
        return new ClassPathResource("fixtures/" + name).getFile().toPath();
    }

    /**
     * Test isolation: every test starts from empty tables. All four tables are listed in one
     * TRUNCATE. {@code RESTART IDENTITY} resets the auto-generated ids to 1, and {@code CASCADE}
     * also empties tables that reference these through foreign keys.
     */
    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("TRUNCATE transaction, import_file, category, account RESTART IDENTITY CASCADE");
    }

    @Test
    void importingAFileInsertsTheRightRows() throws IOException{
        // Import a fixture, then check the stored rows (count, and spot-check a few values).
        ImportResult result = service.importFile(fixture("overlap-a.csv"), "test-account");
        assertThat(result.rowsTotal()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT amount FROM transaction WHERE id = 3", BigDecimal.class)).isEqualByComparingTo("-58.20");
        assertThat(jdbc.queryForObject("SELECT name FROM account WHERE id = 1", String.class)).isEqualTo("test-account");
        assertThat(jdbc.queryForObject("SELECT amount FROM transaction WHERE id = 2", BigDecimal.class)).isEqualByComparingTo("-4.50");
    }

    @Test
    void reimportingTheSameFileInsertsZeroRows() throws IOException {
        // Import the same fixture twice; the second result should report only duplicates.
        service.importFile(fixture("overlap-a.csv"), "test-account");
        ImportResult result2 = service.importFile(fixture("overlap-a.csv"), "test-account");
        assertThat(result2.rowsInserted()).isEqualTo(0);
        assertThat(result2.rowsDuplicate()).isEqualTo(5);
    }

    @Test
    void twoFilesWithOverlappingRowsInsertOnlyTheNewOnes() throws IOException {
        // File B repeats some rows of file A and adds new ones. Different files, so different
        // hashes, so this is dedup by transaction key and not by file hash.
        service.importFile(fixture("overlap-a.csv"), "test-account");
        ImportResult result2 = service.importFile(fixture("overlap-b.csv"), "test-account");
        assertThat(result2.rowsInserted()).isEqualTo(3);
        assertThat(result2.rowsDuplicate()).isEqualTo(3);
    }

    @Test
    void migrationsApplyCleanlyOnAnEmptyDatabase() throws IOException {
        // Count the migration files instead of hardcoding 1, so adding V2__... later doesn't
        // break this test for no reason.
        int migrationFiles = new PathMatchingResourcePatternResolver()
                .getResources("classpath:db/migration/V*.sql").length;

        // 1. Flyway's own record: every migration file was applied, successfully, none left over.
        MigrationInfo[] applied = flyway.info().applied();
        assertThat(applied).hasSize(migrationFiles);
        assertThat(Arrays.stream(applied).map(MigrationInfo::getState))
                .allMatch(state -> state.isApplied() && !state.isFailed());
        assertThat(flyway.info().pending()).isEmpty();

        // 2. The applied migrations still match the files on disk (checksums). This fails if
        //    someone edits an already-applied migration instead of adding a new one.
        assertThatCode(flyway::validate).doesNotThrowAnyException();

        // 3. The schema we expect is really there.
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'",
                String.class);
        assertThat(tables).contains("account", "category", "import_file", "transaction");

        // 4. The constraints that idempotency depends on exist. The tables being present is not
        //    enough: without UNIQUE(dedup_key), ON CONFLICT would have nothing to conflict with.
        assertThat(uniqueColumns("transaction")).contains("dedup_key");
        assertThat(uniqueColumns("import_file")).contains("file_hash");
    }

    /** Names of the columns in UNIQUE constraints on a table, read from Postgres's own catalog. */
    private List<String> uniqueColumns(String table) {
        return jdbc.queryForList("""
                SELECT kcu.column_name
                FROM information_schema.table_constraints tc
                JOIN information_schema.key_column_usage kcu
                  ON tc.constraint_name = kcu.constraint_name
                 AND tc.table_schema = kcu.table_schema
                WHERE tc.constraint_type = 'UNIQUE'
                  AND tc.table_schema = 'public'
                  AND tc.table_name = ?
                """, String.class, table);
    }

    @Test
    @Disabled("TODO (stretch): write assertions")
    void concurrentImportsOfTheSameFileDoNotCreateDuplicates() {
        // Run the same import from several threads at once (ExecutorService), wait for all of them,
        // then check the transaction count. Think about what happens to the import_file row.
    }
}
