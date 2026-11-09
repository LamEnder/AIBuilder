/*
 *    MCreator note: This file will be REGENERATED on each build.
 */
package net.mcreator.aibuilder.init;

import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.api.distmarker.Dist;

import net.mcreator.aibuilder.client.renderer.JenRenderer;

@EventBusSubscriber(Dist.CLIENT)
public class AibuilderModEntityRenderers {
	@SubscribeEvent
	public static void registerEntityRenderers(EntityRenderersEvent.RegisterRenderers event) {
		event.registerEntityRenderer(AibuilderModEntities.JEN.get(), JenRenderer::new);
	}
}