package net.mcreator.aibuilder.builder;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import net.mcreator.aibuilder.entity.JenEntity;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Remembers THE Jen of this world (UUID + last known position), saved with the world in data/aibuilder_jen.dat.
 * Used to keep a single Jen per world even when she is in an unloaded chunk.
 */
public class JenRegistry extends SavedData {
	public static final Codec<JenRegistry> CODEC = RecordCodecBuilder.create(i -> i.group(
			Codec.STRING.optionalFieldOf("jen", "").forGetter(r -> r.jenId == null ? "" : r.jenId.toString()),
			BlockPos.CODEC.optionalFieldOf("pos", BlockPos.ZERO).forGetter(r -> r.lastPos),
			Codec.STRING.optionalFieldOf("dimension", "minecraft:overworld").forGetter(r -> r.dimension)).apply(i, JenRegistry::new));

	public static final SavedDataType<JenRegistry> TYPE = new SavedDataType<>(Identifier.fromNamespaceAndPath("aibuilder", "jen"), JenRegistry::new, CODEC);

	private @Nullable UUID jenId;
	private BlockPos lastPos;
	private String dimension;

	public JenRegistry() {
		this("", BlockPos.ZERO, "minecraft:overworld");
	}

	private JenRegistry(String id, BlockPos pos, String dimension) {
		UUID parsed = null;
		try {
			parsed = id.isEmpty() ? null : UUID.fromString(id);
		} catch (IllegalArgumentException ignored) {
		}
		this.jenId = parsed;
		this.lastPos = pos;
		this.dimension = dimension;
	}

	public static JenRegistry get(MinecraftServer server) {
		return server.getDataStorage().computeIfAbsent(TYPE);
	}

	public @Nullable UUID jenId() {
		return jenId;
	}

	public BlockPos lastPos() {
		return lastPos;
	}

	public String dimension() {
		return dimension;
	}

	public boolean isTheJen(Entity e) {
		return jenId != null && jenId.equals(e.getUUID());
	}

	public void adopt(JenEntity jen) {
		jenId = jen.getUUID();
		remember(jen);
	}

	public void remember(JenEntity jen) {
		lastPos = jen.blockPosition();
		dimension = jen.level().dimension().identifier().toString();
		setDirty();
	}

	public void clear() {
		jenId = null;
		setDirty();
	}

	public @Nullable ServerLevel level(MinecraftServer server) {
		Identifier id = Identifier.tryParse(dimension);
		return id == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
	}

	/** The registered Jen if her chunk is loaded, else null. */
	public @Nullable JenEntity findLoaded(MinecraftServer server) {
		if (jenId == null)
			return null;
		for (ServerLevel level : server.getAllLevels()) {
			Entity e = level.getEntity(jenId);
			if (e instanceof JenEntity jen && jen.isAlive())
				return jen;
		}
		return null;
	}

	public String describeLocation() {
		return lastPos.getX() + " " + lastPos.getY() + " " + lastPos.getZ() + (dimension.equals(Level.OVERWORLD.identifier().toString()) ? "" : " in " + dimension);
	}
}
