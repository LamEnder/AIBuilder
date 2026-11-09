/*
 *    MCreator note: This file will be REGENERATED on each build.
 */
package net.mcreator.aibuilder.init;

import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.DeferredItem;

import net.minecraft.world.item.SpawnEggItem;
import net.minecraft.world.item.Item;

import net.mcreator.aibuilder.AibuilderMod;

import java.util.function.Function;

public class AibuilderModItems {
	public static final DeferredRegister.Items REGISTRY = DeferredRegister.createItems(AibuilderMod.MODID);
	public static final DeferredItem<Item> JEN_SPAWN_EGG;
	static {
		JEN_SPAWN_EGG = register("jen_spawn_egg", properties -> new SpawnEggItem(properties.spawnEgg(AibuilderModEntities.JEN.get())));
	}

	// Start of user code block custom items
	// End of user code block custom items
	private static <I extends Item> DeferredItem<I> register(String name, Function<Item.Properties, ? extends I> supplier) {
		return REGISTRY.registerItem(name, supplier, Item.Properties::new);
	}
}