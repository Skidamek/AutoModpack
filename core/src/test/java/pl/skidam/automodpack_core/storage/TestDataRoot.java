package pl.skidam.automodpack_core.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;

import pl.skidam.automodpack_core.update.ClientStorage;

/** Pins {@link ClientStorage} to a temp data root so tests never touch the platform CAS. */
public final class TestDataRoot {
	private TestDataRoot() {}

	/** One at a time: the property is process-wide, so storages opened together would share a data root. */
	public static synchronized ClientStorage open(Path gameDirectory, Path dataDirectory) throws Exception {
		Files.createDirectories(dataDirectory);
		return with(dataDirectory, () -> ClientStorage.open(gameDirectory));
	}

	/** Runs {@code body} with this configured data root, or with none at all when it is null. */
	public static synchronized <T> T with(Path dataDirectory, Callable<T> body) throws Exception {
		String previous = System.getProperty(StoragePaths.DATA_ROOT_PROPERTY);
		if (dataDirectory == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
		else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, dataDirectory.toAbsolutePath().normalize().toString());
		try {
			return body.call();
		} finally {
			if (previous == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previous);
		}
	}

	/** Opens a storage whose loader-visible {@code mods/} already exists, the shape every in-game install starts from. */
	public static ClientStorage openWithMods(Path gameDirectory, Path dataDirectory) throws Exception {
		ClientStorage storage = open(gameDirectory, dataDirectory);
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	/** Creates an NTFS junction; callers keep their Windows-only assumption guard. Returns the {@code mklink} exit code. */
	public static int mklinkJunction(Path link, Path target) throws Exception {
		Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
				.redirectErrorStream(true)
				.start();
		process.getInputStream().readAllBytes();
		return process.waitFor();
	}
}
