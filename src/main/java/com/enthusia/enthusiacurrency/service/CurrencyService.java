package com.enthusia.enthusiacurrency.service;

import com.enthusia.enthusiacurrency.EnthusiaCurrencyPlugin;
import com.enthusia.enthusiacurrency.analytics.CurrencyAnalyticsAction;
import com.enthusia.enthusiacurrency.event.CurrencyBalanceZeroEvent;
import com.enthusia.enthusiacurrency.event.CurrencyDepositEvent;
import com.enthusia.enthusiacurrency.event.CurrencyPayEvent;
import com.enthusia.enthusiacurrency.event.CurrencyPaySelfAttemptEvent;
import com.enthusia.enthusiacurrency.event.CurrencyWithdrawEvent;
import com.enthusia.enthusiacurrency.storage.BalanceStorage;
import com.enthusia.enthusiacurrency.util.CurrencyManager;
import com.enthusia.enthusiacurrency.util.CurrencyUtils;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.UUID;

public class CurrencyService {

    private record CachedItemBalance(long amount, long expiresAtNanos) {
    }

    private record PayDebitResult(boolean success, long senderBalance) {
    }

    private static final long ITEM_BALANCE_CACHE_TTL_NANOS = 2_000_000_000L;
    private static final String REASON_OVERFLOW = "overflow";
    private static final String REASON_PENDING_PAYOUT = "pending-payout";
    private static final String REASON_INVALID = "invalid";
    private static final String REASON_INSUFFICIENT = "insufficient";
    private static final String REASON_INVENTORY_FULL = "inventory-full";

    public record BalanceView(long bank, long items, long total) {
    }

    public record DepositResult(boolean success, long depositedAmount, long newBalance) {
    }

    public record WithdrawResult(boolean success, long withdrawnAmount, long newBalance, String failureReason) {
    }

    public record PayResult(boolean success, long amount, long senderBalance, String failureReason) {
    }

    public record VaultWithdrawResult(boolean success, long amountRemoved, long newBalance, String failureReason) {
    }

    private final EnthusiaCurrencyPlugin plugin;
    private final BalanceStorage balanceStorage;
    private final CurrencyManager currencyManager;
    private final CurrencyInventoryWithdrawal inventoryWithdrawal;
    private final Map<UUID, CachedItemBalance> itemBalanceCache = new ConcurrentHashMap<>();

    public CurrencyService(EnthusiaCurrencyPlugin plugin, BalanceStorage balanceStorage, CurrencyManager currencyManager) {
        this.plugin = plugin;
        this.balanceStorage = balanceStorage;
        this.currencyManager = currencyManager;
        this.inventoryWithdrawal = new CurrencyInventoryWithdrawal(currencyManager);
    }

    public long getBankBalance(UUID playerId) {
        return balanceStorage.getBalance(playerId);
    }

    public long getBankBalance(OfflinePlayer player) {
        return getBankBalance(player.getUniqueId());
    }

    public BalanceView getBalanceView(OfflinePlayer player) {
        long bank = balanceStorage.getBalance(player.getUniqueId());
        long items = 0L;
        if (player.isOnline() && player.getPlayer() != null) {
            items = getCachedItemBalance(player.getPlayer());
        }
        return new BalanceView(bank, items, bank + items);
    }

    public BalanceView getCachedBalanceView(OfflinePlayer player) {
        long bank = balanceStorage.getBalance(player.getUniqueId());
        long items = 0L;
        if (player.isOnline() && player.getPlayer() != null && plugin.getItemBalanceTracker() != null) {
            items = plugin.getItemBalanceTracker().getCachedTotal(player.getPlayer());
        }
        return new BalanceView(bank, items, bank + items);
    }

    public Map<UUID, Long> getBankSnapshot() {
        return balanceStorage.getAllBalancesSnapshot();
    }

    public DepositResult depositAll(Player player) {
        plugin.getPlayerProfileStorage().recordOnlinePlayer(player);
        CurrencyUtils.CurrencyBreakdown breakdown = CurrencyUtils.getCurrencyBreakdown(currencyManager, player);
        long totalValue = breakdown.totalValue();
        if (totalValue <= 0) {
            recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, false, player, null, 0L, getBankBalance(player.getUniqueId()), "no-items");
            return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
        }
        if (balanceStorage.wouldOverflow(player.getUniqueId(), totalValue)) {
            recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, false, player, null, totalValue, getBankBalance(player.getUniqueId()), REASON_OVERFLOW);
            return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
        }

        long newBalance = depositItems(player, totalValue, breakdown.items(), breakdown.blocks());
        if (newBalance < 0L) {
            return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
        }
        invalidateItemBalance(player.getUniqueId());
        refreshTrackedItems(player, "deposit-all");
        fireDepositEvent(player.getUniqueId(), totalValue, newBalance);
        recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, true, player, null, totalValue, newBalance, null);
        markLeaderboardDirty();
        return new DepositResult(true, totalValue, newBalance);
    }

    public DepositResult deposit(Player player, long amount) {
        plugin.getPlayerProfileStorage().recordOnlinePlayer(player);
        CurrencyUtils.CurrencyBreakdown breakdown = CurrencyUtils.getCurrencyBreakdown(currencyManager, player);
        if (amount <= 0 || amount > breakdown.totalValue()) {
            recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, false, player, null, Math.max(0L, amount), getBankBalance(player.getUniqueId()), REASON_INVALID);
            return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
        }
        if (balanceStorage.wouldOverflow(player.getUniqueId(), amount)) {
            recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, false, player, null, amount, getBankBalance(player.getUniqueId()), REASON_OVERFLOW);
            return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
        }

        long itemsToRemove;
        long blocksToRemove;

        if (amount <= breakdown.items()) {
            itemsToRemove = amount;
            blocksToRemove = 0L;
        } else {
            int blockValue = currencyManager.getBlockValue();
            if (blockValue <= 0) {
                recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, false, player, null, amount, getBankBalance(player.getUniqueId()), "invalid-block-value");
                return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
            }

            long needFromBlocks = amount - breakdown.items();
            if (needFromBlocks % blockValue != 0) {
                recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, false, player, null, amount, getBankBalance(player.getUniqueId()), "invalid-denomination");
                return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
            }

            long requiredBlocks = needFromBlocks / blockValue;
            if (requiredBlocks > breakdown.blocks()) {
                recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, false, player, null, amount, getBankBalance(player.getUniqueId()), "not-enough-items");
                return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
            }

            itemsToRemove = breakdown.items();
            blocksToRemove = requiredBlocks;
        }

        long newBalance = depositItems(player, amount, itemsToRemove, blocksToRemove);
        if (newBalance < 0L) {
            return new DepositResult(false, 0L, getBankBalance(player.getUniqueId()));
        }
        invalidateItemBalance(player.getUniqueId());
        refreshTrackedItems(player, "deposit");
        fireDepositEvent(player.getUniqueId(), amount, newBalance);
        recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, true, player, null, amount, newBalance, null);
        markLeaderboardDirty();
        return new DepositResult(true, amount, newBalance);
    }

    private long depositItems(Player player, long amount, long items, long blocks) {
        return balanceStorage.withBalanceBatch(() -> {
            UUID playerId = player.getUniqueId();
            if (balanceStorage.isPayoutPending(playerId) || balanceStorage.wouldOverflow(playerId, amount)) {
                return -1L;
            }
            CurrencyUtils.removeAllFromPlayer(currencyManager, player, Math.toIntExact(items), Math.toIntExact(blocks));
            return balanceStorage.deposit(playerId, amount);
        });
    }

    public WithdrawResult withdrawToInventory(Player player, long amount) {
        plugin.getPlayerProfileStorage().recordOnlinePlayer(player);
        if (amount <= 0) {
            recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, Math.max(0L, amount), getBankBalance(player.getUniqueId()), REASON_INVALID);
            return new WithdrawResult(false, 0L, getBankBalance(player.getUniqueId()), REASON_INVALID);
        }

        long bankBalance = getBankBalance(player.getUniqueId());
        if (bankBalance < amount) {
            recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, amount, bankBalance, REASON_INSUFFICIENT);
            return new WithdrawResult(false, 0L, bankBalance, REASON_INSUFFICIENT);
        }

        CurrencyInventoryWithdrawal.WithdrawalStacks stacks = inventoryWithdrawal.plan(amount);

        if (!inventoryWithdrawal.canFit(player.getInventory(), stacks)) {
            recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, amount, bankBalance, REASON_INVENTORY_FULL);
            return new WithdrawResult(false, 0L, bankBalance, REASON_INVENTORY_FULL);
        }

        if (!balanceStorage.withdraw(player.getUniqueId(), amount)) {
            recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, amount, getBankBalance(player.getUniqueId()), REASON_INSUFFICIENT);
            return new WithdrawResult(false, 0L, getBankBalance(player.getUniqueId()), REASON_INSUFFICIENT);
        }

        inventoryWithdrawal.deliver(player, stacks);

        invalidateItemBalance(player.getUniqueId());
        refreshTrackedItems(player, "withdraw");
        long newBalance = getBankBalance(player.getUniqueId());
        fireWithdrawEvent(player.getUniqueId(), amount, newBalance);
        recordAnalytics(CurrencyAnalyticsAction.WITHDRAW, true, player, null, amount, newBalance, null);
        markLeaderboardDirty();
        return new WithdrawResult(true, amount, newBalance, null);
    }

    public PayResult pay(Player sender, OfflinePlayer target, long amount) {
        plugin.getPlayerProfileStorage().recordOnlinePlayer(sender);
        plugin.getPlayerProfileStorage().recordKnownPlayer(target);
        if (target.getUniqueId().equals(sender.getUniqueId())) {
            Bukkit.getPluginManager().callEvent(new CurrencyPaySelfAttemptEvent(sender.getUniqueId()));
            return failPay(sender, target, amount, getBankBalance(sender.getUniqueId()), "self");
        }

        BalanceView senderView = getBalanceView(sender);
        if (amount <= 0 || senderView.total() < amount) {
            return failPay(sender, target, Math.max(0L, amount), senderView.bank(), REASON_INSUFFICIENT);
        }
        if (balanceStorage.wouldOverflow(target.getUniqueId(), amount)) {
            return failPay(sender, target, amount, getBankBalance(sender.getUniqueId()), REASON_OVERFLOW);
        }

        PayDebitResult debit = balanceStorage.withBalanceBatch(() -> {
            if (balanceStorage.isPayoutPending(sender.getUniqueId()) || balanceStorage.isPayoutPending(target.getUniqueId())
                    || balanceStorage.wouldOverflow(target.getUniqueId(), amount)) {
                return null;
            }
            PayDebitResult result = debitSenderForPay(sender, target, amount);
            if (result.success()) {
                balanceStorage.deposit(target.getUniqueId(), amount);
            }
            return result;
        });
        if (debit == null) {
            return failPay(sender, target, amount, getBankBalance(sender.getUniqueId()), REASON_PENDING_PAYOUT);
        }
        if (!debit.success()) {
            return new PayResult(false, 0L, debit.senderBalance(), REASON_INSUFFICIENT);
        }
        completePay(sender, target, amount, debit.senderBalance());
        return new PayResult(true, amount, debit.senderBalance(), null);
    }

    private PayResult failPay(Player sender, OfflinePlayer target, long analyticsAmount, long senderBalance, String reason) {
        recordAnalytics(CurrencyAnalyticsAction.PAY_FAILED, false, sender, target, analyticsAmount, senderBalance, reason);
        return new PayResult(false, 0L, senderBalance, reason);
    }

    private PayDebitResult debitSenderForPay(Player sender, OfflinePlayer target, long amount) {
        long remaining = amount;
        long totalRefund = 0L;
        long bankAvailable = getBankBalance(sender.getUniqueId());
        long fromBank = Math.min(bankAvailable, remaining);
        if (fromBank > 0) {
            if (!balanceStorage.withdraw(sender.getUniqueId(), fromBank)) {
                recordAnalytics(CurrencyAnalyticsAction.PAY_FAILED, false, sender, target, amount, getBankBalance(sender.getUniqueId()), REASON_INSUFFICIENT);
                return new PayDebitResult(false, getBankBalance(sender.getUniqueId()));
            }
            remaining -= fromBank;
            totalRefund += fromBank;
        }
        return debitPayItems(sender, target, amount, remaining, totalRefund);
    }

    private PayDebitResult debitPayItems(Player sender, OfflinePlayer target, long amount, long remaining, long totalRefund) {
        if (remaining <= 0) {
            return new PayDebitResult(true, getBankBalance(sender.getUniqueId()));
        }
        int removed = CurrencyUtils.removeCurrencyFromPlayer(currencyManager, sender, Math.toIntExact(remaining));
        if (removed < remaining) {
            refundFailedPay(sender, totalRefund);
            recordAnalytics(CurrencyAnalyticsAction.PAY_FAILED, false, sender, target, amount, getBankBalance(sender.getUniqueId()), REASON_INSUFFICIENT);
            return new PayDebitResult(false, getBankBalance(sender.getUniqueId()));
        }
        if (removed > remaining) {
            balanceStorage.deposit(sender.getUniqueId(), removed - remaining);
        }
        invalidateItemBalance(sender.getUniqueId());
        refreshTrackedItems(sender, "pay");
        return new PayDebitResult(true, getBankBalance(sender.getUniqueId()));
    }

    private void refundFailedPay(Player sender, long totalRefund) {
        if (totalRefund > 0) {
            balanceStorage.deposit(sender.getUniqueId(), totalRefund);
        }
        invalidateItemBalance(sender.getUniqueId());
        refreshTrackedItems(sender, "pay-failed-refund");
    }

    private void completePay(Player sender, OfflinePlayer target, long amount, long senderBalance) {
        if (!target.isOnline() && plugin.getOfflinePaymentNotificationStorage() != null) {
            plugin.getOfflinePaymentNotificationStorage().record(
                    target.getUniqueId(),
                    sender.getUniqueId(),
                    sender.getName(),
                    amount
            );
        }
        Bukkit.getPluginManager().callEvent(new CurrencyPayEvent(sender.getUniqueId(), target.getUniqueId(), amount));

        if (senderBalance <= 0) {
            Bukkit.getPluginManager().callEvent(new CurrencyBalanceZeroEvent(sender.getUniqueId()));
        }

        recordAnalytics(CurrencyAnalyticsAction.PAY, true, sender, target, amount, senderBalance, null);
        markLeaderboardDirty();
    }

    public long depositBank(UUID playerId, long amount) {
        if (amount <= 0) {
            return getBankBalance(playerId);
        }
        long newBalance = balanceStorage.withBalanceBatch(() -> {
            if (balanceStorage.wouldOverflow(playerId, amount)) {
                throw new IllegalArgumentException("Deposit would overflow balance for " + playerId);
            }
            return balanceStorage.deposit(playerId, amount);
        });
        fireDepositEvent(playerId, amount, newBalance);
        recordAnalytics(CurrencyAnalyticsAction.DEPOSIT, true, playerId, null, null, null, amount, newBalance, null);
        markLeaderboardDirty();
        return newBalance;
    }

    public VaultWithdrawResult withdrawTotal(OfflinePlayer player, long amount) {
        var result = balanceStorage.withBalanceBatch(() -> balanceStorage.isPayoutPending(player.getUniqueId())
                ? new VaultWithdrawResult(false, 0L, getBankBalance(player), REASON_PENDING_PAYOUT)
                : withdrawTotalAvailable(player, amount));
        if (result.success()) {
            fireWithdrawEvent(player.getUniqueId(), amount, getBankBalance(player));
            recordAnalytics(CurrencyAnalyticsAction.WITHDRAW, true, player, null, amount, result.newBalance(), null);
        }
        return result;
    }

    private VaultWithdrawResult withdrawTotalAvailable(OfflinePlayer player, long amount) {
        plugin.getPlayerProfileStorage().recordKnownPlayer(player);
        if (amount <= 0) {
            recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, Math.max(0L, amount), getBankBalance(player), REASON_INVALID);
            return new VaultWithdrawResult(false, 0L, getBankBalance(player), REASON_INVALID);
        }

        Player onlinePlayer = player.getPlayer();
        if (onlinePlayer != null && onlinePlayer.isOnline()) {
            BalanceView balanceView = getBalanceView(player);
            if (balanceView.total() < amount) {
                recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, amount, balanceView.total(), REASON_INSUFFICIENT);
                return new VaultWithdrawResult(false, 0L, balanceView.total(), REASON_INSUFFICIENT);
            }

            long bankTaken = Math.min(balanceView.bank(), amount);
            if (bankTaken > 0 && !balanceStorage.withdraw(player.getUniqueId(), bankTaken)) {
                recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, amount, getBankBalance(player), REASON_INSUFFICIENT);
                return new VaultWithdrawResult(false, 0L, getBankBalance(player), REASON_INSUFFICIENT);
            }

            long remaining = amount - bankTaken;
            if (remaining > 0) {
                int removed = CurrencyUtils.removeCurrencyFromPlayer(currencyManager, onlinePlayer, Math.toIntExact(remaining));
                if (removed < remaining) {
                    if (bankTaken > 0) {
                        balanceStorage.deposit(player.getUniqueId(), bankTaken);
                    }
                    invalidateItemBalance(player.getUniqueId());
                    refreshTrackedItems(onlinePlayer, "vault-withdraw-failed-refund");
                    recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, amount, getBalanceView(player).total(), REASON_INSUFFICIENT);
                    return new VaultWithdrawResult(false, bankTaken, getBalanceView(player).total(), REASON_INSUFFICIENT);
                }
                if (removed > remaining) {
                    balanceStorage.deposit(player.getUniqueId(), removed - remaining);
                }
                invalidateItemBalance(player.getUniqueId());
                refreshTrackedItems(onlinePlayer, "vault-withdraw");
            }

            return new VaultWithdrawResult(true, amount, getBalanceView(player).total(), null);
        }

        if (!balanceStorage.withdraw(player.getUniqueId(), amount)) {
            recordAnalytics(CurrencyAnalyticsAction.WITHDRAW_FAILED, false, player, null, amount, getBankBalance(player), REASON_INSUFFICIENT);
            return new VaultWithdrawResult(false, 0L, getBankBalance(player), REASON_INSUFFICIENT);
        }

        long newBalance = getBankBalance(player);
        return new VaultWithdrawResult(true, amount, newBalance, null);
    }

    public void markLeaderboardDirty() {
        if (plugin.getBaltopTracker() != null) {
            plugin.getBaltopTracker().refreshTop3();
        }
        if (plugin.getLeaderboardExportService() != null) {
            plugin.getLeaderboardExportService().markDirty();
        }
    }

    private void fireDepositEvent(UUID playerId, long amount, long newBalance) {
        Bukkit.getPluginManager().callEvent(new CurrencyDepositEvent(playerId, amount, newBalance));
    }

    private void fireWithdrawEvent(UUID playerId, long amount, long newBalance) {
        Bukkit.getPluginManager().callEvent(new CurrencyWithdrawEvent(playerId, amount, newBalance));
        if (newBalance <= 0) {
            Bukkit.getPluginManager().callEvent(new CurrencyBalanceZeroEvent(playerId));
        }
    }

    private void recordAnalytics(
            CurrencyAnalyticsAction action,
            boolean success,
            OfflinePlayer actor,
            OfflinePlayer target,
            long amount,
            long balanceAfter,
            String reason
    ) {
        if (actor == null) {
            return;
        }
        recordAnalytics(
                action,
                success,
                actor.getUniqueId(),
                actor.getName(),
                target == null ? null : target.getUniqueId(),
                target == null ? null : target.getName(),
                amount,
                balanceAfter,
                reason
        );
    }

    private void recordAnalytics(
            CurrencyAnalyticsAction action,
            boolean success,
            UUID actorUuid,
            String actorName,
            UUID targetUuid,
            String targetName,
            long amount,
            long balanceAfter,
            String reason
    ) {
        if (plugin.getCurrencyAnalyticsStorage() == null) {
            return;
        }
        plugin.getCurrencyAnalyticsStorage().record(
                action,
                success,
                actorUuid,
                actorName,
                targetUuid,
                targetName,
                amount,
                balanceAfter,
                reason
        );
    }

    private long getCachedItemBalance(Player player) {
        long now = System.nanoTime();
        CachedItemBalance cached = itemBalanceCache.get(player.getUniqueId());
        if (cached != null && cached.expiresAtNanos() > now) {
            return cached.amount();
        }

        long amount = CurrencyUtils.countCurrencyInPlayer(currencyManager, player);
        itemBalanceCache.put(player.getUniqueId(), new CachedItemBalance(amount, now + ITEM_BALANCE_CACHE_TTL_NANOS));
        return amount;
    }

    private void invalidateItemBalance(UUID playerId) {
        itemBalanceCache.remove(playerId);
    }

    private void refreshTrackedItems(Player player, String reason) {
        if (plugin.getItemBalanceTracker() != null) {
            plugin.getItemBalanceTracker().scanNow(player, reason);
        }
    }
}
