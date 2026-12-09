package pl.skidam.automodpack.client.ui.versioned;

import pl.skidam.automodpack_core.env.Environment;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
/*? if >=1.21.9 {*/
import net.minecraft.network.chat.FontDescription;
/*?}*/
/*? if <= 1.19.1 {*/
/*import net.minecraft.network.chat.TextComponent;
import net.minecraft.network.chat.TranslatableComponent;
*//*?}*/

import pl.skidam.automodpack_core.text.L10n;

public class VersionedText {

	/*? if <=1.19.1 {*/
	/*public static MutableComponent translatable(String key, Object... args) {
		return new TranslatableComponent(key, args);
	}

	public static MutableComponent literal(String string) {
		return new TextComponent(string);
	}

	*//*?} else {*/
	public static MutableComponent translatable(String key, Object... args) {
		return Component.translatable(key, args);
	}

	public static MutableComponent literal(String string) {
		return Component.literal(string);
	}
	/*?}*/

	/** The style drawn in vanilla's Unifont-based uniform font, which every supported version ships. */
	@SuppressWarnings("removal")
	public static Style withUniformFont(Style style) {
		/*? if >=1.21.9 {*/
		return style.withFont(new FontDescription.Resource(Identifier.tryBuild("minecraft", "uniform")));
		/*?} else if >=1.19.2 {*/
		/*return style.withFont(Identifier.tryBuild("minecraft", "uniform"));
		*//*?} else {*/
		/*return style.withFont(new Identifier("minecraft", "uniform"));
		*//*?}*/
	}

	/** Our own lang keys ({@code automodpack.*}) resolve through {@link L10n} from our jar, never through the game's
	 * language manager: without FAPI's resource loader nothing merges mod lang files into it, and a server-pushed
	 * resource pack must not be able to override our UI text anyway. Vanilla keys stay on vanilla translation.
	 * Embedded components are flattened to their text the way the vanilla formatter would render them.
	 */
	public static MutableComponent text(String key, Object... args) {
		return literal(str(key, args));
	}

	/** The rendered string of {@link #text} - what every call site that only needs the String should use. */
	public static String str(String key, Object... args) {
		return L10n.get(languageCode(), key, flatten(args));
	}

	private static Object[] flatten(Object... args) {
		for (int i = 0; i < args.length; i++) {
			if (args[i] instanceof Component component) args[i] = component.getString();
		}
		return args;
	}

	private static String languageCode() {
		if (Environment.installed() != null && Environment.current().isClient()) {
			/*? if <1.20 {*/
			/*return Minecraft.getInstance().getLanguageManager().getSelected().getCode();
			*//*?} else {*/
			return Minecraft.getInstance().getLanguageManager().getSelected();
			/*?}*/
		}
		// Dedicated server feedback has no client language to honor.
		return "en_us";
	}
}
