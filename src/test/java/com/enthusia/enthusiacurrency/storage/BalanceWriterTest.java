package com.enthusia.enthusiacurrency.storage;

import com.enthusia.enthusiacurrency.EnthusiaCurrencyPlugin;
import com.enthusia.enthusiacurrency.debug.DebugMetrics;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BalanceWriterTest {
    @TempDir
    Path directory;

    @Test
    void writeThroughStartsWithoutWaitingForThePeriodicScheduler() throws Exception {
        try (var fixture = new WriterFixture()) {
            UUID player = UUID.randomUUID();
            var written = new CountDownLatch(1);
            var batch = Map.of(player, new BalanceRepository.StoredBalance(25L, 1L));
            doAnswer(call -> {
                written.countDown();
                return null;
            }).when(fixture.repository).saveBalances(batch);

            fixture.storage.setBalance(player, 25L);
            fixture.storage.requestWriteThrough();

            assertTrue(written.await(5L, TimeUnit.SECONDS));
        }
    }

    @Test
    void writesBothSidesOfAPaymentTogetherEvenWhenAFlushIsAlreadyRequested() throws Exception {
        try (var fixture = new WriterFixture()) {
            UUID sender = UUID.randomUUID();
            UUID recipient = UUID.randomUUID();
            fixture.storage.setBalance(sender, 20L);
            fixture.storage.flushAsync().get(5L, TimeUnit.SECONDS);
            Thread caller = Thread.currentThread();
            doAnswer(call -> {
                assertNotEquals(caller, Thread.currentThread());
                return null;
            }).when(fixture.repository).saveBalances(any());

            CompletableFuture<Void> flush = fixture.storage.withBalanceBatch(() -> {
                assertTrue(fixture.storage.withdraw(sender, 5L));
                var requested = fixture.storage.flushAsync();
                assertThrows(TimeoutException.class, () -> requested.get(150L, TimeUnit.MILLISECONDS));
                fixture.storage.deposit(recipient, 5L);
                return requested;
            });

            flush.get(5L, TimeUnit.SECONDS);
            verify(fixture.repository).saveBalances(Map.of(
                    sender, new BalanceRepository.StoredBalance(15L, 2L),
                    recipient, new BalanceRepository.StoredBalance(5L, 1L)
            ));
        }
    }

    @Test
    void newerRequestsWaitForTheirOwnSnapshotAndKeepConcurrentRevisionsDirty() throws Exception {
        try (var fixture = new WriterFixture()) {
            UUID player = UUID.randomUUID();
            var firstWrite = new CountDownLatch(1);
            var releaseFirst = new CountDownLatch(1);
            var secondWrite = new CountDownLatch(1);
            var releaseSecond = new CountDownLatch(1);

            var firstBatch = Map.of(player, new BalanceRepository.StoredBalance(10L, 1L));
            var secondBatch = Map.of(player, new BalanceRepository.StoredBalance(15L, 2L));
            doAnswer(call -> {
                firstWrite.countDown();
                assertTrue(releaseFirst.await(5L, TimeUnit.SECONDS));
                return null;
            }).when(fixture.repository).saveBalances(firstBatch);
            doAnswer(call -> {
                secondWrite.countDown();
                assertTrue(releaseSecond.await(5L, TimeUnit.SECONDS));
                return null;
            }).when(fixture.repository).saveBalances(secondBatch);

            try {
                fixture.storage.setBalance(player, 10L);
                var firstFlush = fixture.storage.flushAsync();
                assertTrue(firstWrite.await(5L, TimeUnit.SECONDS));
                fixture.storage.deposit(player, 5L);
                var nextFlush = fixture.storage.flushAsync();
                releaseFirst.countDown();
                firstFlush.get(5L, TimeUnit.SECONDS);
                assertTrue(secondWrite.await(5L, TimeUnit.SECONDS));
                assertFalse(nextFlush.isDone());
                releaseSecond.countDown();
                nextFlush.get(5L, TimeUnit.SECONDS);
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
            }
        }
    }

    @Test
    void aFailedWriteRemainsDirtyAndASeparateBackupErrorDoesNotFailACommittedWrite() throws Exception {
        try (var fixture = new WriterFixture()) {
            UUID player = UUID.randomUUID();
            var batch = Map.of(player, new BalanceRepository.StoredBalance(25L, 1L));
            doThrow(new SQLException("test database error")).doNothing().when(fixture.repository).saveBalances(batch);
            doThrow(new SQLException("test backup error")).when(fixture.repository).backup();

            fixture.storage.setBalance(player, 25L);
            var firstFlush = fixture.storage.flushAsync();
            var failure = assertThrows(ExecutionException.class, () -> firstFlush.get(5L, TimeUnit.SECONDS));
            assertEquals("test database error", failure.getCause().getMessage());
            fixture.storage.flushAsync().get(5L, TimeUnit.SECONDS);
            fixture.storage.flushAsync().get(5L, TimeUnit.SECONDS);
            verify(fixture.repository, times(2)).saveBalances(batch);
            verify(fixture.repository).backup();
        }
    }

    private final class WriterFixture implements AutoCloseable {
        private final MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
        private final MockedConstruction<SqliteBalanceRepository> repositories = mockConstruction(SqliteBalanceRepository.class);
        private final BalanceStorage storage;
        private final SqliteBalanceRepository repository;

        WriterFixture() {
            EnthusiaCurrencyPlugin plugin = mock(EnthusiaCurrencyPlugin.class);
            when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
            when(plugin.getConfig()).thenReturn(new YamlConfiguration());
            when(plugin.getDataFolder()).thenReturn(directory.toFile());
            when(plugin.getDebugMetrics()).thenReturn(mock(DebugMetrics.class));
            BukkitScheduler scheduler = mock(BukkitScheduler.class);
            bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTaskTimerAsynchronously(eq(plugin), any(Runnable.class), anyLong(), anyLong()))
                    .thenReturn(mock(BukkitTask.class));
            storage = new BalanceStorage(plugin);
            storage.load();
            repository = repositories.constructed().getFirst();
        }

        @Override
        public void close() {
            try {
                storage.close();
            } finally {
                repositories.close();
                bukkit.close();
            }
        }
    }
}
