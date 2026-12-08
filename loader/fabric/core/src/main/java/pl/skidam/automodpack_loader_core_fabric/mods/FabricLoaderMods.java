package pl.skidam.automodpack_loader_core_fabric.mods;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.fabricmc.loader.impl.ModContainerImpl;

// Inspired by preloading tricks by settingdust
public class FabricLoaderMods {

	private static final List<ModContainerImpl> mods;

	static {
		try {
			mods = new ArrayList<>(castMods(FabricLoaderImplAccessor.FIELD_MODS.get(FabricLoaderImpl.INSTANCE)));
		} catch (IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	@SuppressWarnings("unchecked")
	private static List<ModContainerImpl> castMods(Object value) {
		return (List<ModContainerImpl>) value;
	}

	/** Swaps FabricLoaderImpl's mod list for a proxy over ours, so mods added before loader discovery stick. Must run before Preload adds the modpack. */
	public static void install() throws IllegalAccessException {
		FabricLoaderImplAccessor.FIELD_MODS.set(
				FabricLoaderImpl.INSTANCE, Proxy.newProxyInstance(
						mods.getClass().getClassLoader(), mods.getClass().getInterfaces(), new ListProxy()));
	}

	public static Collection<ModContainer> getAllMods() {
		return Collections.unmodifiableList(mods);
	}

	public static void addMod(Object mod) {
		if (mod instanceof ModContainerImpl modContainer) {
			mods.add(modContainer);
			return;
		}

		throw new IllegalArgumentException("Mod must be an instance of ModContainerImpl");
	}

	// Proxy is necessary to be able to add/remove mods there
	// See: https://gist.github.com/Skidamek/605fe5bbdd9b62a5aeef823e5a5ba3d9
	// And:
	// https://github.com/FabricMC/fabric-loader/blob/c56386687036dbef28b065da4e3af63671240f38/src/main/java/net/fabricmc/loader/impl/FabricLoaderImpl.java#L465
	public static class ListProxy implements InvocationHandler {
		@Override
		public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
			return method.invoke(mods, args);
		}
	}
}
