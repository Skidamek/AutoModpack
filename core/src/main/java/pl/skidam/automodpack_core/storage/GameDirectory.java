package pl.skidam.automodpack_core.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.fs.JarUtils;

/** Resolves the game directory supplied to this process by its launcher. */
public final class GameDirectory {
	private static final Path CURRENT = Path.of(System.getProperty("user.dir"));

	private GameDirectory() {}

	public static Path current() {
		return CURRENT;
	}

	/**
	 * The running jar under the name this instance gives it, {@code mods/<file>}. The game directory, the mods directory or
	 * the jar itself may be a symbolic link or junction, and a loader may then report the resolved location, which no
	 * instance path ever equals: the self-update could not replace the jar, and archive and repair would take it for a
	 * stranger's mod. A jar the mods directory does not hold keeps the reported path.
	 */
	public static Path instanceJar(Path gameDirectory, Path reportedJar) throws IOException {
		Path reported = reportedJar.toAbsolutePath().normalize();
		Path mods = gameDirectory.resolve(ModpackPathPolicy.MODS_ROOT).toAbsolutePath().normalize();
		if (mods.equals(reported.getParent()) || !Files.isDirectory(mods)) return reported;
		try (Stream<Path> entries = Files.list(mods)) {
			return entries.filter(entry -> JarUtils.hasJarExtension(entry) && isSameFile(entry, reported))
					.findFirst()
					.orElse(reported);
		}
	}

	/** An entry that cannot be opened, such as a dangling link, is not the jar this process runs from. */
	private static boolean isSameFile(Path entry, Path jar) {
		try {
			return Files.isSameFile(entry, jar);
		} catch (IOException e) {
			return false;
		}
	}
}
