package pl.skidam.automodpack_core.fs;

/** The durable cache file names shared by the data-root layout and the identity cache opener. */
public final class CacheFileNames {
	public static final String FILE_CACHE = "file-cache.bin";
	public static final String SHA512_CACHE = "sha512-cache.bin";
	public static final String MOD_CACHE = "mod-cache.bin";
	public static final String PLATFORM_CACHE = "platform-cache.bin";
	public static final String MODRINTH_SHA512_CACHE = "modrinth-sha512-cache.bin";

	private CacheFileNames() {}
}
