package net.mcreator.aibuilder.builder.gen;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;

import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;

/**
 * If a voxel generator is installed, loads it in the background at startup, so the first build doesn't wait for it
 * and a broken install (missing native library, bad files) shows up in the log straight away.
 * Reads no config: aibuilder.json is untouched here.
 */
@EventBusSubscriber
public final class GeneratorPreload {
	private GeneratorPreload() {
	}

	@SubscribeEvent
	public static void onCommonSetup(FMLCommonSetupEvent event) {
		if (Files.exists(VoxelGenerator.dir().resolve("generator.json")))
			CompletableFuture.runAsync(VoxelGenerator::get);
	}
}
