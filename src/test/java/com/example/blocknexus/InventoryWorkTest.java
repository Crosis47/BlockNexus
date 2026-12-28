package com.example.blocknexus;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InventoryWorkTest {
    private final Player player = mock(Player.class);
    private final PlayerInventory inventory = mock(PlayerInventory.class);

    private void storage(ItemStack... items) {
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getStorageContents()).thenReturn(items);
    }

    private static ItemStack stone(int amount) {
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(Material.STONE);
        when(stack.getAmount()).thenReturn(amount);
        return stack;
    }

    @Test void stopsAtRequestedCapacityAndRespectsStackLimits() {
        var template = stone(5);
        var partial = stone(14);
        var custom = stone(1);
        var last = stone(15);
        storage(partial, custom, null, last);
        when(inventory.getMaxStackSize()).thenReturn(16);
        when(template.getMaxStackSize()).thenReturn(64);
        when(template.isSimilar(partial)).thenReturn(true);
        when(template.isSimilar(last)).thenReturn(true);
        assertTrue(NexusMenuOperations.fits(player, template));
        verifyNoInteractions(last);
        assertEquals(19, NexusMenuOperations.inventoryCapacity(player, template, 64));
        storage(custom, partial);
        assertFalse(NexusMenuOperations.fits(player, template));
    }

    @Test void matchingOfferWritesOnlyEligibleSlotsAndClonesPartialStack() {
        var plugin = mock(NexusPlugin.class);
        var ops = new NexusMenuOperations(plugin);
        var first = stone(3);
        var custom = stone(8);
        var partial = stone(10);
        var copy = stone(10);
        when(partial.clone()).thenReturn(copy);
        when(plugin.isNexusStorableItem(first)).thenReturn(true);
        when(plugin.isNexusStorableItem(partial)).thenReturn(true);
        storage(first, custom, null, partial, stone(1));
        assertEquals(7, ops.depositMatchingInventoryItems(player, Material.STONE, 7));
        verify(inventory).getStorageContents();
        verify(inventory).setItem(0, null);
        verify(inventory).setItem(3, copy);
        verifyNoMoreInteractions(inventory);
        verify(copy).setAmount(6);
        verify(partial, never()).setAmount(anyInt());
    }
}
