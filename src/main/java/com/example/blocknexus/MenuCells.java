package com.example.blocknexus;

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.Objects;
import java.util.function.Supplier;

final class MenuCells {
    private final Inventory inventory;
    private final Object[] models;

    MenuCells(Inventory inventory) {
        this.inventory = inventory;
        models = new Object[inventory.getSize()];
    }

    Object model(int slot) {
        return models[slot];
    }

    void render(int slot, Object model, Supplier<ItemStack> icon) {
        if (Objects.equals(models[slot], model)) return;
        inventory.setItem(slot, model == null ? null : icon.get());
        models[slot] = model;
    }

    void clear(int slot) {
        render(slot, null, () -> null);
    }
}
