package com.enthusia.enthusiacurrency.storage;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class SqliteBalanceRepository implements BalanceRepository {

    private static final String CREATE_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS balances (
                uuid TEXT PRIMARY KEY,
                balance INTEGER NOT NULL,
                revision INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """;

    private static final String CREATE_PAYOUTS_SQL = """
            CREATE TABLE IF NOT EXISTS payout_receipts (
                payout_id TEXT PRIMARY KEY NOT NULL,
                recipient_id TEXT NOT NULL,
                amount INTEGER NOT NULL CHECK(amount > 0),
                balance_after INTEGER NOT NULL CHECK(balance_after >= amount),
                revision_after INTEGER NOT NULL CHECK(revision_after > 0)
            )
            """;

    public record PayoutReceipt(UUID payoutId, UUID recipient, long amount, StoredBalance balanceAfter) {}

    private final Path databasePath;
    private final String jdbcUrl;

    public SqliteBalanceRepository(Path databasePath) {
        this.databasePath = databasePath;
        this.jdbcUrl = "jdbc:sqlite:" + databasePath.toAbsolutePath();
    }

    @Override
    public void initialize() throws Exception {
        try (Connection connection = openConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA synchronous=NORMAL");
            statement.execute("PRAGMA busy_timeout=5000");
            statement.execute(CREATE_TABLE_SQL);
            statement.execute(CREATE_PAYOUTS_SQL);
            addRevisionColumnIfMissing(statement);
            addUpdatedAtColumnIfMissing(statement);
        }
    }

    @Override
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    public Map<UUID, StoredBalance> loadAllBalances() throws Exception {
        Map<UUID, StoredBalance> balances = new ConcurrentHashMap<>();
        try (Connection connection = openConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                     "SELECT uuid, balance, revision FROM balances"
             )) {
            while (resultSet.next()) {
                UUID uuid = UUID.fromString(resultSet.getString("uuid"));
                balances.put(
                        uuid,
                        new StoredBalance(
                                resultSet.getLong("balance"),
                                resultSet.getLong("revision")
                        )
                );
            }
        }
        return balances;
    }

    @Override
    public void saveBalances(Map<UUID, StoredBalance> balances) throws Exception {
        if (balances.isEmpty()) {
            return;
        }

        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO balances(uuid, balance, revision, updated_at) VALUES(?, ?, ?, ?) "
                            + "ON CONFLICT(uuid) DO UPDATE SET "
                            + "balance = excluded.balance, revision = excluded.revision, "
                            + "updated_at = excluded.updated_at"
            )) {
                long updatedAt = System.currentTimeMillis();
                for (Map.Entry<UUID, StoredBalance> entry : balances.entrySet()) {
                    statement.setString(1, entry.getKey().toString());
                    statement.setLong(2, entry.getValue().amount());
                    statement.setLong(3, entry.getValue().revision());
                    statement.setLong(4, updatedAt);
                    statement.addBatch();
                }
                statement.executeBatch();
            }
            connection.commit();
        }
    }

    /** Balance and receipt commit together. Use only through the owning balance writer. */
    PayoutReceipt creditOnce(UUID payoutId, UUID recipient, long amount, long startingBalance)
            throws Exception {
        Objects.requireNonNull(payoutId);
        Objects.requireNonNull(recipient);
        if (amount <= 0 || startingBalance < 0) {
            throw new IllegalArgumentException("Payout amount must be positive and starting balance nonnegative");
        }
        try (var connection = openConnection(); var transaction = connection.createStatement()) {
            transaction.execute("PRAGMA busy_timeout=5000");
            transaction.execute("PRAGMA synchronous=FULL");
            transaction.execute("BEGIN IMMEDIATE");
            try {
                var recorded = findPayout(connection, payoutId);
                PayoutReceipt receipt;
                if (recorded.isPresent()) {
                    receipt = recorded.orElseThrow();
                    if (!receipt.recipient().equals(recipient) || receipt.amount() != amount) {
                        throw new IllegalArgumentException("Payout ID already belongs to a different credit");
                    }
                } else {
                    receipt = createPayout(connection, payoutId, recipient, amount, startingBalance);
                }
                transaction.execute("COMMIT");
                return receipt;
            } catch (SQLException | RuntimeException failure) {
                try {
                    transaction.execute("ROLLBACK");
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    StoredBalance readCurrentBalance(UUID recipient, long startingBalance) throws Exception {
        try (var connection = openConnection()) {
            return readBalance(connection, recipient, startingBalance);
        }
    }

    Optional<PayoutReceipt> findPayout(UUID payoutId) throws Exception {
        try (var connection = openConnection()) {
            return findPayout(connection, payoutId);
        }
    }

    private static Optional<PayoutReceipt> findPayout(Connection connection, UUID payoutId) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT recipient_id, amount, balance_after, revision_after
                FROM payout_receipts WHERE payout_id = ?
                """)) {
            query.setString(1, payoutId.toString());
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                return Optional.of(new PayoutReceipt(payoutId, UUID.fromString(row.getString(1)), row.getLong(2),
                        new StoredBalance(row.getLong(3), row.getLong(4))));
            }
        }
    }

    private static PayoutReceipt createPayout(Connection connection, UUID payoutId, UUID recipient, long amount,
                                             long startingBalance) throws SQLException {
        StoredBalance current = readBalance(connection, recipient, startingBalance);
        var updated = new StoredBalance(Math.addExact(current.amount(), amount), Math.incrementExact(current.revision()));
        try (var update = connection.prepareStatement("""
                INSERT INTO balances(uuid, balance, revision, updated_at) VALUES (?, ?, ?, ?)
                ON CONFLICT(uuid) DO UPDATE SET balance = excluded.balance, revision = excluded.revision,
                    updated_at = excluded.updated_at
                """);
             var insert = connection.prepareStatement("""
                INSERT INTO payout_receipts (payout_id, recipient_id, amount, balance_after, revision_after)
                VALUES (?, ?, ?, ?, ?)
                """)) {
            update.setString(1, recipient.toString());
            update.setLong(2, updated.amount());
            update.setLong(3, updated.revision());
            update.setLong(4, System.currentTimeMillis());
            update.executeUpdate();
            insert.setString(1, payoutId.toString());
            insert.setString(2, recipient.toString());
            insert.setLong(3, amount);
            insert.setLong(4, updated.amount());
            insert.setLong(5, updated.revision());
            insert.executeUpdate();
        }
        return new PayoutReceipt(payoutId, recipient, amount, updated);
    }

    private static StoredBalance readBalance(Connection connection, UUID recipient, long startingBalance)
            throws SQLException {
        try (var query = connection.prepareStatement("SELECT balance, revision FROM balances WHERE uuid = ?")) {
            query.setString(1, recipient.toString());
            try (var row = query.executeQuery()) {
                return row.next() ? new StoredBalance(row.getLong(1), row.getLong(2))
                        : new StoredBalance(startingBalance, 0);
            }
        }
    }

    @Override
    public void close() {
        // Connections are short-lived; nothing to close.
    }

    private Connection openConnection() throws Exception {
        return DriverManager.getConnection(jdbcUrl);
    }

    private static void addRevisionColumnIfMissing(Statement statement) throws Exception {
        try {
            statement.execute(
                    "ALTER TABLE balances ADD COLUMN revision INTEGER NOT NULL DEFAULT 0"
            );
        } catch (Exception exception) {
            rethrowUnlessDuplicateColumn(exception);
        }
    }

    private static void addUpdatedAtColumnIfMissing(Statement statement) throws Exception {
        try {
            statement.execute(
                    "ALTER TABLE balances ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0"
            );
        } catch (Exception exception) {
            rethrowUnlessDuplicateColumn(exception);
        }
    }

    private static void rethrowUnlessDuplicateColumn(Exception exception) throws Exception {
        String message = exception.getMessage();
        if (message == null || !message.toLowerCase(Locale.ROOT).contains("duplicate column")) {
            throw exception;
        }
    }

    public Path getDatabasePath() {
        return databasePath;
    }
}
