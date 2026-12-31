package com.evanchubbuck.manhunt;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.LodestoneTracker;

import java.util.List;
import java.util.Optional;

final class TrackingCompass {
    private static final String MARKER = "manhunt_compass";

    private static final net.minecraft.nbt.CompoundTag MARKED = new net.minecraft.nbt.CompoundTag();
    static { MARKED.putBoolean(MARKER, true); }

    private record RunnerStamp(String name, net.minecraft.nbt.CompoundTag tag) {}
    private static volatile RunnerStamp lastRunner;

    private static net.minecraft.nbt.CompoundTag runnerTag(String name) {
        var stamp = lastRunner;
        if (stamp == null || !stamp.name.equals(name)) {
            var tag = new net.minecraft.nbt.CompoundTag();
            tag.putString("manhunt_runner", name);
            lastRunner = stamp = new RunnerStamp(name, tag);
        }
        return stamp.tag;
    }

    private TrackingCompass() {}

    static boolean isTracking(ItemStack stack) {
        return (stack.is(Items.COMPASS) || stack.is(Items.RECOVERY_COMPASS))
                && stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY)
                .matchedBy(MARKED);
    }

    static ItemStack create(ManhuntState.Hunt hunt) {
        // Recovery compasses are not vanilla crafting or trade inputs. Use
        // the regular compass model so the lodestone component drives the needle.
        ItemStack compass = new ItemStack(Items.RECOVERY_COMPASS);
        compass.set(DataComponents.ITEM_MODEL, new ItemStack(Items.COMPASS).get(DataComponents.ITEM_MODEL));
        CustomData.update(DataComponents.CUSTOM_DATA, compass, tag -> tag.putBoolean(MARKER, true));
        update(compass, hunt);
        return compass;
    }

    static boolean update(ItemStack compass, ManhuntState.Hunt hunt) {
        var target = hunt.lastKnown();
        var tracker = compass.get(DataComponents.LODESTONE_TRACKER);
        if (tracker != null && !tracker.tracked() && target.equals(tracker.target().orElse(null))
                && compass.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).matchedBy(runnerTag(hunt.runnerName()))) return false;
        CustomData.update(DataComponents.CUSTOM_DATA, compass, tag -> tag.putString("manhunt_runner", hunt.runnerName()));
        var pos = target.pos();
        compass.set(DataComponents.CUSTOM_NAME, Component.literal("Manhunt Compass")
                .withStyle(ChatFormatting.GOLD));
        // tracked=false prevents vanilla from erasing the target when no lodestone exists there.
        compass.set(DataComponents.LODESTONE_TRACKER, new LodestoneTracker(Optional.of(target), false));
        compass.set(DataComponents.LORE, new ItemLore(List.of(
                Component.literal("Runner: " + hunt.runnerName()).withStyle(ChatFormatting.YELLOW),
                Component.literal("Last known: " + target.dimension().identifier())
                        .withStyle(ChatFormatting.GRAY),
                Component.literal("X: " + pos.getX() + "  Y: " + pos.getY() + "  Z: " + pos.getZ())
                        .withStyle(ChatFormatting.GRAY),
                Component.literal("Updates every 60 seconds").withStyle(ChatFormatting.DARK_GRAY)
        )));
        return true;
    }

    static void deactivate(ItemStack compass) {
        compass.remove(DataComponents.LODESTONE_TRACKER);
        compass.setCount(0);
    }
}
