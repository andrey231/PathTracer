package dev.pathtracer.mc;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.fabric.api.resource.v1.reloader.ResourceReloaderKeys;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PathTracerClient implements ClientModInitializer {
	public static final String MOD_ID = "pathtracer";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	public static boolean isBlockedByOtherMods() {
		return FabricLoader.getInstance().isModLoaded("iris");
	}

	@Override
	public void onInitializeClient() {
		ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> PathTracer.get().onChunkLoad(level, chunk));
		ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> PathTracer.get().onChunkUnload(level, chunk));
		var resources = ResourceLoader.get(PackType.CLIENT_RESOURCES);
		var shaderReload = Identifier.fromNamespaceAndPath(MOD_ID, "render_resources");
		resources.registerReloadListener(shaderReload, (state, prepare, barrier, apply) ->
				PathTracer.get().reloadRenderResources(state.resourceManager(), prepare, barrier, apply));
		resources.addListenerOrdering(ResourceReloaderKeys.Client.ATLAS, shaderReload);
		ClientTickEvents.END_CLIENT_TICK.register(client -> PathTracer.get().warmStartupRenderer(client));
		ClientLifecycleEvents.CLIENT_STOPPING.register(client -> PathTracer.get().shutdown());

		FabricLoader loader = FabricLoader.getInstance();
		if (loader.isDevelopmentEnvironment() && loader.isModLoaded("agentbridge")) {
			try {
				Class.forName("dev.pathtracer.mc.compat.AgentBridgeProbes").getMethod("register").invoke(null);
			} catch (ReflectiveOperationException e) {
				LOGGER.warn("Agent Bridge probes unavailable", e);
			}
		}

		LOGGER.info("[{}] client initialized (F7 toggle, F8 reload shader pack)", MOD_ID);
	}
}
