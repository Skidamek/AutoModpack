package pl.skidam.automodpack_core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;

/** Installs a process environment for a test; no loader exists there, so the side stays unknown unless the test asks for one. */
public final class TestEnvironment {
	/** The patch lines the test jar boots on every loader, so switch flows plan against a jar that can start them. */
	private static final List<String> COVERED_LINES = List
			.of("1.18", "1.19", "1.20", "1.21", "26.1", "26.2", "26.3", "26.4");
	private static final List<String> LOADERS = List.of("fabric", "forge", "neoforge");
	private static Path outerJar;

	private TestEnvironment() {}

	/** A minimal outer jar holding only {@code impl/header.json}: what a switch reads to ask whether the next boot starts. */
	public static synchronized Path outerJar() {
		if (outerJar != null) return outerJar;
		try {
			Path jar = Files.createTempFile("automodpack-test", ".jar");
			jar.toFile().deleteOnExit();
			List<String> impls = new ArrayList<>();
			for (String line : COVERED_LINES) {
				for (String loader : LOADERS) {
					impls.add(
							"{\"id\":\"" + line + "-" + loader + "\",\"covers\":[\"~" + line + "\"],\"sha1\":\""
									+ "a".repeat(40) + "\",\"length\":1}");
				}
			}
			String header = "{\"format\":2,\"digest\":\"" + "a".repeat(40) + "\",\"impls\":[" + String.join(",", impls)
					+ "]}";
			try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
				zip.putNextEntry(new ZipEntry("impl/header.json"));
				zip.write(header.getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
			outerJar = jar;
			return jar;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public static Environment swap(String loader, String mcVersion, String modVersion, String loaderVersion) {
		return swap(null, ModPlatform.FABRIC, loader, mcVersion, loaderVersion, modVersion, outerJar());
	}

	/** Returns the environment that was installed before, so the test can put it back in a finally. */
	public static Environment swap(
			EnvironmentType side,
			ModPlatform platform,
			String loader,
			String mcVersion,
			String loaderVersion,
			String modVersion,
			Path thisModJar) {
		Environment previous = Environment.installed();
		Environment.install(side, platform, loader, mcVersion, loaderVersion, modVersion, false, thisModJar, false);
		return previous;
	}

	/** A loader that loads nothing, for flows that only need a loader to exist. */
	public static ModpackLoaderService noopLoader() {
		return request -> {};
	}

	public static void restore(Environment previous) {
		Environment.restore(previous);
	}
}
