package pl.skidam.automodpack.client;

import net.minecraft.client.Minecraft;

import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.hotwire.HotwireLookup;

/** Hands core's Hotwire integration a live mod service when Hotwire is present; every loader's client start calls it. */
public final class HotwireLiveMods {
	private HotwireLiveMods() {}

	/** Installs live loading when Hotwire's API is present, whatever the loader or the Minecraft version. */
	public static void installIfPresent() {
		LiveModService service = HotwireLookup
				.findOrNull(HotwireLiveMods.class.getClassLoader(), () -> Minecraft.getInstance().isSameThread());
		if (service != null) LoaderServices.installLiveMods(service);
	}
}
