package com.enthusia.enthusiacurrency.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteBalanceBackupTest {
    @TempDir
    Path directory;

    @Test
    void capturesCommittedWalDataAsAStandaloneDatabase() throws Exception {
        Path database = directory.resolve("balances.db");
        try (var repository = new SqliteBalanceRepository(database)) {
            repository.initialize();
            UUID first = UUID.randomUUID();
            UUID second = UUID.randomUUID();
            var balances = Map.of(first, new BalanceRepository.StoredBalance(39L, 2L),
                    second, new BalanceRepository.StoredBalance(11L, 1L));
            try (var reader = DriverManager.getConnection("jdbc:sqlite:" + database);
                 var statement = reader.createStatement()) {
                reader.setAutoCommit(false);
                try (var rows = statement.executeQuery("SELECT COUNT(*) FROM balances")) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1));
                }
                repository.saveBalances(balances);
                assertTrue(Files.size(directory.resolve("balances.db-wal")) > 0);
                repository.backup();
            }

            Path backup = backups().getFirst();
            try (var recovered = new SqliteBalanceRepository(backup);
                 var connection = DriverManager.getConnection("jdbc:sqlite:" + backup);
                 var statement = connection.createStatement();
                 var result = statement.executeQuery("PRAGMA integrity_check")) {
                assertTrue(result.next());
                assertEquals("ok", result.getString(1));
                assertEquals(balances, recovered.loadAllBalances());
            }
            assertEquals(balances, repository.loadAllBalances());
        }
    }

    @Test
    void keepsFiveSnapshotsAndLeavesThemInPlaceWhenCreatingTheNextFails() throws Exception {
        Path database = directory.resolve("balances.db");
        try (var repository = new SqliteBalanceRepository(database)) {
            repository.initialize();
            Files.createDirectories(directory.resolve("backups"));
            Path unrelated = Files.writeString(directory.resolve("backups/operator-copy.db"), "keep");
            UUID player = UUID.randomUUID();
            for (long revision = 1; revision <= 7; revision++) {
                repository.saveBalances(Map.of(player, new BalanceRepository.StoredBalance(revision * 10L, revision)));
                repository.backup();
            }

            var before = backups();
            assertEquals(5, before.size());
            assertTrue(Files.exists(unrelated));
            try (var latest = new SqliteBalanceRepository(before.getLast())) {
                assertEquals(new BalanceRepository.StoredBalance(70L, 7L), latest.loadAllBalances().get(player));
            }

            Files.writeString(database, "invalid SQLite test fixture");
            assertThrows(SQLException.class, repository::backup);
            assertEquals(before, backups());
            try (var files = Files.list(directory.resolve("backups"))) {
                assertEquals(6, files.count());
            }
        }
    }

    private List<Path> backups() throws Exception {
        try (var paths = Files.list(directory.resolve("backups"))) {
            return paths.filter(path -> path.getFileName().toString().startsWith("balances-"))
                    .sorted()
                    .toList();
        }
    }
}
