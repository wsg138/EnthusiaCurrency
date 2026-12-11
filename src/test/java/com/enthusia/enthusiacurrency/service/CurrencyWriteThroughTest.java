package com.enthusia.enthusiacurrency.service;

import com.enthusia.enthusiacurrency.EnthusiaCurrencyPlugin;
import com.enthusia.enthusiacurrency.storage.BalanceStorage;
import com.enthusia.enthusiacurrency.storage.PlayerProfileStorage;
import com.enthusia.enthusiacurrency.util.CurrencyManager;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.HashMap;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CurrencyWriteThroughTest {
    private final EnthusiaCurrencyPlugin plugin = mock(EnthusiaCurrencyPlugin.class);
    private final BalanceStorage storage = mock(BalanceStorage.class);
    private final CurrencyManager manager = mock(CurrencyManager.class);
    private final CurrencyService currency = new CurrencyService(plugin, storage, manager);

    @Test
    void queuesVaultDepositAndWithdrawalAfterTheBankMutation() {
        UUID account = UUID.randomUUID();
        OfflinePlayer player = mock(OfflinePlayer.class);
        when(player.getUniqueId()).thenReturn(account);
        when(plugin.getPlayerProfileStorage()).thenReturn(mock(PlayerProfileStorage.class));
        when(storage.deposit(account, 20L)).thenReturn(20L);
        when(storage.withdraw(account, 5L)).thenReturn(true);
        when(storage.getBalance(account)).thenReturn(15L);

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            assertEquals(20L, currency.depositBank(account, 20L));
            assertEquals(new CurrencyService.VaultWithdrawResult(true, 5L, 15L, null),
                    currency.withdrawTotal(player, 5L));
        }

        var calls = inOrder(storage);
        calls.verify(storage).deposit(account, 20L);
        calls.verify(storage).requestWriteThrough();
        calls.verify(storage).withdraw(account, 5L);
        calls.verify(storage).requestWriteThrough();
    }

    @Test
    void fullInventoryStillRejectsWithdrawalWithoutADebitOrWrite() {
        UUID account = UUID.randomUUID();
        Player player = mock(Player.class);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(player.getUniqueId()).thenReturn(account);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getStorageContents()).thenReturn(new ItemStack[0]);
        Material material = mock(Material.class);
        when(material.getMaxStackSize()).thenReturn(64);
        when(manager.getMaterial()).thenReturn(material);
        ItemStack incoming = mock(ItemStack.class);
        when(incoming.getAmount()).thenReturn(1);
        when(manager.createCurrencyItem(1)).thenReturn(incoming);
        when(plugin.getPlayerProfileStorage()).thenReturn(mock(PlayerProfileStorage.class));
        when(storage.getBalance(account)).thenReturn(20L);

        var result = currency.withdrawToInventory(player, 1L);

        assertFalse(result.success());
        assertEquals("inventory-full", result.failureReason());
        verify(storage, never()).withdraw(account, 1L);
        verify(storage, never()).requestWriteThrough();
    }

    @Test
    void successfulPhysicalWithdrawalDeliversBeforeRequestingPersistence() {
        UUID account = UUID.randomUUID();
        Player player = mock(Player.class);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(player.getUniqueId()).thenReturn(account);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getStorageContents()).thenReturn(new ItemStack[1]);
        Material material = mock(Material.class);
        when(material.getMaxStackSize()).thenReturn(64);
        when(manager.getMaterial()).thenReturn(material);
        ItemStack incoming = mock(ItemStack.class);
        when(incoming.getAmount()).thenReturn(1);
        when(incoming.getMaxStackSize()).thenReturn(64);
        when(incoming.clone()).thenReturn(mock(ItemStack.class));
        when(manager.createCurrencyItem(1)).thenReturn(incoming);
        when(inventory.addItem(incoming)).thenReturn(new HashMap<>());
        when(plugin.getPlayerProfileStorage()).thenReturn(mock(PlayerProfileStorage.class));
        when(storage.getBalance(account)).thenReturn(20L, 19L);
        when(storage.withdraw(account, 1L)).thenReturn(true);

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            assertEquals(new CurrencyService.WithdrawResult(true, 1L, 19L, null),
                    currency.withdrawToInventory(player, 1L));
        }

        var calls = inOrder(storage, inventory);
        calls.verify(storage).withdraw(account, 1L);
        calls.verify(inventory).addItem(incoming);
        calls.verify(storage).requestWriteThrough();
    }

    @Test
    void successfulPaymentRequestsOneWriteAfterBothBalancesChange() {
        UUID senderId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        Player sender = mock(Player.class);
        OfflinePlayer recipient = mock(OfflinePlayer.class);
        when(sender.getUniqueId()).thenReturn(senderId);
        when(recipient.getUniqueId()).thenReturn(recipientId);
        when(plugin.getPlayerProfileStorage()).thenReturn(mock(PlayerProfileStorage.class));
        when(storage.getBalance(senderId)).thenReturn(20L, 15L);
        when(storage.withdraw(senderId, 5L)).thenReturn(true);
        when(storage.withBalanceBatch(any())).thenAnswer(call -> call.<Supplier<?>>getArgument(0).get());

        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            assertTrue(currency.pay(sender, recipient, 5L).success());
        }

        var calls = inOrder(storage);
        calls.verify(storage).withdraw(senderId, 5L);
        calls.verify(storage).deposit(recipientId, 5L);
        calls.verify(storage).requestWriteThrough();
        verify(storage).requestWriteThrough();
    }
}
