package net.mcreator.aibuilder.builder.client;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;

import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.renderer.entity.ArmorModelSet;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.HumanoidMobRenderer;
import net.minecraft.client.renderer.entity.layers.HumanoidArmorLayer;
import net.minecraft.client.renderer.entity.state.HumanoidRenderState;
import net.minecraft.resources.Identifier;

import net.mcreator.aibuilder.entity.JenEntity;
import net.mcreator.aibuilder.init.AibuilderModEntities;

/**
 * Renders Jen with the slim "Alex" player model (3-pixel arms) instead of MCreator's wide "Biped" model.
 *
 * MCreator has no slim option and regenerates its own JenRenderer whenever the element's code is unlocked,
 * so this lives outside the generated files: it registers AFTER MCreator's renderer (lowest priority) and
 * replaces it. Change the skin in MCreator as usual; the texture is read from the same file.
 * The skin must be an Alex-format (slim) skin.
 */
@EventBusSubscriber(Dist.CLIENT)
public class JenSlimRenderer extends HumanoidMobRenderer<JenEntity, HumanoidRenderState, HumanoidModel<HumanoidRenderState>> {
	/** Same texture MCreator's element uses (elements/Jen.mod.json, "mobModelTexture"). Update both if you change the skin. */
	private static final Identifier TEXTURE = Identifier.parse("aibuilder:textures/entities/makinak-20204783.png");

	public JenSlimRenderer(EntityRendererProvider.Context context) {
		super(context, new HumanoidModel<HumanoidRenderState>(context.bakeLayer(ModelLayers.PLAYER_SLIM)), 0.5f);
		this.addLayer(new HumanoidArmorLayer(this, ArmorModelSet.bake(ModelLayers.PLAYER_SLIM_ARMOR, context.getModelSet(), HumanoidModel::new), context.getEquipmentRenderer()));
	}

	@Override
	public HumanoidRenderState createRenderState() {
		return new HumanoidRenderState();
	}

	@Override
	public Identifier getTextureLocation(HumanoidRenderState state) {
		return TEXTURE;
	}

	/** Runs after MCreator's AibuilderModEntityRenderers, so this renderer is the one that sticks. */
	@SubscribeEvent(priority = EventPriority.LOWEST)
	public static void register(EntityRenderersEvent.RegisterRenderers event) {
		event.registerEntityRenderer(AibuilderModEntities.JEN.get(), JenSlimRenderer::new);
	}
}
