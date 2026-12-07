package com.enthusia.enthusiacurrency.storage;

import com.enthusia.enthusiacurrency.EnthusiaCurrencyPlugin;
import com.enthusia.enthusiacurrency.debug.DebugMetrics;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SqlitePayoutRepositoryTest {
    @TempDir Path directory;

    @Test
    void samePayoutOnlyCreditsTheKillerOnceAcrossConnectionsAndRestart() throws Exception {
        Path file = directory.resolve("balances.db");
        UUID payout = UUID.randomUUID();
        UUID killer = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        var repo = new SqliteBalanceRepository(file);
        repo.initialize();
        repo.saveBalances(Map.of(killer, new BalanceRepository.StoredBalance(25, 3)));
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> repo.creditOnce(payout, killer, 100, 0));
            var replay = workers.submit(() -> new SqliteBalanceRepository(file).creditOnce(payout, killer, 100, 0));
            assertEquals(first.get(8, TimeUnit.SECONDS), replay.get(8, TimeUnit.SECONDS));
        }

        var reopened = new SqliteBalanceRepository(file);
        reopened.initialize();
        var receipt = reopened.findPayout(payout).orElseThrow();
        assertEquals(receipt, reopened.creditOnce(payout, killer, 100, 0));
        assertThrows(IllegalArgumentException.class, () -> reopened.creditOnce(payout, other, 100, 0));
        assertThrows(IllegalArgumentException.class, () -> reopened.creditOnce(payout, killer, 200, 0));
        assertEquals(Map.of(killer, new BalanceRepository.StoredBalance(125, 4)), reopened.loadAllBalances());

        // A historical receipt is not the recipient's current balance.
        reopened.saveBalances(Map.of(killer, new BalanceRepository.StoredBalance(110, 5)));
        assertEquals(receipt, reopened.creditOnce(payout, killer, 100, 0));
        assertEquals(new BalanceRepository.StoredBalance(110, 5), reopened.loadAllBalances().get(killer));
    }

    @Test
    void writerFencesTheRecipientAndPreservesNewerOrdinaryBalancesOnReplay() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var repository = new SqliteBalanceRepository(directory.resolve("writer.db")) {
            @Override
            PayoutReceipt creditOnce(UUID payoutId, UUID recipient, long amount, long startingBalance) throws Exception {
                entered.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for test payout release");
                }
                return super.creditOnce(payoutId, recipient, amount, startingBalance);
            }
        };
        repository.initialize();
        var plugin = mock(EnthusiaCurrencyPlugin.class);
        when(plugin.getDebugMetrics()).thenReturn(mock(DebugMetrics.class));
        var writer = new BalanceStorage(plugin);
        var repositoryField = BalanceStorage.class.getDeclaredField("repository");
        repositoryField.setAccessible(true);
        repositoryField.set(writer, repository);
        UUID recipient = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID payout = UUID.randomUUID();
        try {
            assertEquals(25L, writer.deposit(recipient, 25));
            var credit = writer.creditPayout(payout, recipient, 100);
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertTrue(writer.isPayoutPending(recipient));
            assertFalse(writer.withdraw(recipient, 1));
            assertThrows(IllegalArgumentException.class, () -> writer.deposit(recipient, 1));
            assertEquals(7L, writer.deposit(other, 7));
            release.countDown();
            assertEquals(125L, credit.get(10, TimeUnit.SECONDS).balanceAfter().amount());
            assertFalse(writer.isPayoutPending(recipient));
            assertTrue(writer.withdraw(recipient, 10));
            assertEquals(125L, writer.creditPayout(payout, recipient, 100).get(10, TimeUnit.SECONDS).balanceAfter().amount());
            assertEquals(115L, writer.getBalance(recipient));
            assertEquals(7L, writer.getBalance(other));
        } finally {
            release.countDown();
            writer.close();
        }
    }

    @Test
    void receiptWriteFailureRollsBackTheBalanceChange() throws Exception {
        Path file = directory.resolve("balances.db");
        var repo = new SqliteBalanceRepository(file);
        repo.initialize();
        UUID payout = UUID.randomUUID();
        UUID killer = UUID.randomUUID();
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TRIGGER fixture_receipt_failure BEFORE INSERT ON payout_receipts
                    BEGIN SELECT RAISE(ABORT, 'fixture failure'); END
                    """);
            assertThrows(SQLException.class, () -> repo.creditOnce(payout, killer, 100, 0));
            assertTrue(repo.loadAllBalances().isEmpty());
            assertTrue(repo.findPayout(payout).isEmpty());
            statement.execute("DROP TRIGGER fixture_receipt_failure");
        }
        assertEquals(100, repo.creditOnce(payout, killer, 100, 0).balanceAfter().amount());
    }
}
