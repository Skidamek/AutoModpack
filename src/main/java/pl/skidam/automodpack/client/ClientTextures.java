package pl.skidam.automodpack.client;

import java.io.InputStream;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
/*? if >=26.4 {*/
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
/*?} else {*/
/*import net.minecraft.client.renderer.texture.DynamicTexture;
*//*?}*/
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack_core.utils.Assets;


/** Uploads our bundled gui sprites as in-memory dynamic textures under the exact ids the draw sites blit. The vanilla
 * TextureManager then answers every lookup from memory and never consults a resource pack, so a server-pushed pack
 * cannot stand in for our icons, progress bars or tooltip panels (pre-atlas versions lazily created a pack-backed
 * SimpleTexture for unknown ids instead - that is the hole this closes). Registration is lazy: the draw funnel calls
 * in on the render thread, where the texture manager exists on every loader.
 */
public final class ClientTextures {
	private static final Logger LOGGER = LogManager.getLogger(ClientTextures.class);

	/** Every bundled sprite that has a draw site; ids are file ids under textures/gui/sprites. */
	private static final List<String> SPRITES = List.of("progress_background", "green_progress", "checkbox", "folder", "reset", "music-note", "mute-music-note", "tooltip/background", "tooltip/frame");

	private static volatile boolean registered = false;

	private ClientTextures() {}

	/** Idempotent, render-thread only: every draw site calls this right before blitting one of our ids. */
	public static void ensureRegistered() {
		if (registered) return;
		synchronized (ClientTextures.class) {
			if (registered) return;
			TextureManager textureManager = Minecraft.getInstance().getTextureManager();
			for (String sprite : SPRITES) {
				register(textureManager, sprite);
			}
			registered = true;
		}
	}

	private static void register(TextureManager textureManager, String sprite) {
		Identifier id = Common.id("textures/gui/sprites/" + sprite + ".png");
		try (InputStream stream = Assets.stream("/assets/automodpack/textures/gui/sprites/" + sprite + ".png")) {
			/*? if >=26.4 {*/
			// 26.4 dropped DynamicTexture; the upload copies the pixels to the GPU, so the image is ours to close.
			try (NativeImage image = NativeImage.read(stream)) {
				textureManager.registerProvider(id, new ExternalTextureProvider(TextureResources.from2dImage(() -> "AutoModpack " + sprite, image)));
			}
			/*?} elif >=1.21.5 {*/
			/*textureManager.register(id, new DynamicTexture(() -> "AutoModpack " + sprite, NativeImage.read(stream)));
			*//*?} else {*/
			/*textureManager.register(id, new DynamicTexture(NativeImage.read(stream)));
			*//*?}*/
		} catch (Exception e) {
			LOGGER.error("Failed to load bundled sprite {}", id, e);
		}
	}
}
