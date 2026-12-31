package pl.skidam.automodpack_core.platforms;

import static org.junit.jupiter.api.Assertions.*;

import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Sha1CollisionFixture;
import pl.skidam.automodpack_core.fs.CacheFileNames;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.utils.HashUtils;

class ModrinthSha512Test {

	@TempDir
	Path tempDir;

	@Test
	void rejectsModrinthTwinAndKeepsPlatformCacheAtFormat5() throws Exception {
		Path cacheFile = tempDir.resolve(CacheFileNames.PLATFORM_CACHE);
		try (PlatformCache cache = new PlatformCache(cacheFile)) {
			// Seed an rc.12 cached entry (which has no SHA-512) pointing at Modrinth's twin A.
			ModrinthAPI twinA = new ModrinthAPI(
					"proj1", "https://cdn.modrinth.com/data/proj1/a.jar", "1.0.0", "a.jar",
					Sha1CollisionFixture.A.length, Sha1CollisionFixture.SHA1, "client", Sha1CollisionFixture.SHA512_A);
			cache.putModrinth(Sha1CollisionFixture.SHA1, twinA, "https://modrinth.com/mod/proj1");

			FetchManager.Lookups lookups = new FetchManager.Lookups(
					hashes -> List.of(twinA), ids -> Map.of("proj1", "proj-slug"), murmurs -> List.of());

			// Client expects B; Modrinth returns twin A -> must be treated as unlisted with no download source!
			FetchManager.FetchData expectB = new FetchManager.FetchData(
					"mods/mod.jar", Sha1CollisionFixture.SHA1, null, "mod", Sha1CollisionFixture.SHA512_B);
			FetchManager manager = new FetchManager(List.of(expectB), cache, lookups);
			manager.fetch();
			assertFalse(manager.hasListing(Sha1CollisionFixture.SHA1));
			assertTrue(manager.sourcesFor(Sha1CollisionFixture.SHA1).isEmpty());
			assertNull(manager.modrinthSha512For(Sha1CollisionFixture.SHA1));

			// When head has no sha512 map (rc.12 server), Modrinth's sha512 is kept as fallback!
			FetchManager.FetchData legacy = new FetchManager.FetchData(
					"mods/mod.jar", Sha1CollisionFixture.SHA1, null, "mod");
			FetchManager legacyManager = new FetchManager(List.of(legacy), cache, lookups);
			legacyManager.fetch();
			assertTrue(legacyManager.hasListing(Sha1CollisionFixture.SHA1));

			// Server export / FallbackPolicy check: hosted object is B, Modrinth holds twin A -> NOT omitted!
			Path objectB = tempDir.resolve("object-b.bin");
			Files.write(objectB, Sha1CollisionFixture.B);
			PlatformSourceLookup lookup = PlatformSourceLookup.resolving(cache, lookups);
			Map<String, Long> sizes = lookup.platformSizes(
					List.of(
							new PlatformSourceLookup.Query(
									Sha1CollisionFixture.SHA1, Sha1CollisionFixture.B.length, objectB)));
			assertTrue(sizes.isEmpty(), "server must not leave out file B because Modrinth holds twin A");

			// With matching object A, Modrinth does serve it and reports its SHA-512.
			Path objectA = tempDir.resolve("object-a.bin");
			Files.write(objectA, Sha1CollisionFixture.A);
			Map<String, Long> matching = lookup.platformSizes(
					List.of(
							new PlatformSourceLookup.Query(
									Sha1CollisionFixture.SHA1, Sha1CollisionFixture.A.length, objectA)));
			assertEquals((long) Sha1CollisionFixture.A.length, matching.get(Sha1CollisionFixture.SHA1));
		}

		// PlatformCache binary format stays at version 5 for rc.12 compatibility.
		try (DataInputStream in = new DataInputStream(Files.newInputStream(cacheFile))) {
			assertEquals(0x414D5043, in.readInt());
			assertEquals(5, in.readInt(), "platform-cache.bin format version must stay at 5");
		}
	}

	@Test
	void exposesModrinthSha512FallbackWhenHeadOmitsMap() throws Exception {
		ModrinthAPI info = new ModrinthAPI(
				"proj2", "https://cdn.modrinth.com/data/proj2/b.jar", "1.0.0", "b.jar", Sha1CollisionFixture.B.length,
				Sha1CollisionFixture.SHA1, "client", Sha1CollisionFixture.SHA512_B);
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				hashes -> List.of(info), ids -> Map.of("proj2", "proj-two"), murmurs -> List.of());

		try (PlatformCache empty = new PlatformCache(tempDir.resolve("empty-" + CacheFileNames.PLATFORM_CACHE))) {
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/b.jar", Sha1CollisionFixture.SHA1, null, "mod")), empty,
					lookups);
			manager.fetch();
			assertEquals(Sha1CollisionFixture.SHA512_B, manager.modrinthSha512For(Sha1CollisionFixture.SHA1));
			assertTrue(manager.hasListing(Sha1CollisionFixture.SHA1));
		}
	}

	@Test
	void persistsModrinthSha512AcrossRestartsSoWarmRunMakesZeroRequests() throws Exception {
		Path platformFile = tempDir.resolve("warm-" + CacheFileNames.PLATFORM_CACHE);
		Path sha512File = tempDir.resolve("warm-" + CacheFileNames.MODRINTH_SHA512_CACHE);
		byte[] modBytes = "warm-mod-bytes".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(modBytes);
		String sha512 = HashUtils.sha512(modBytes);
		ModrinthAPI info = new ModrinthAPI(
				"proj-warm", "https://cdn.modrinth.com/data/proj-warm/w.jar", "1.0.0", "w.jar", modBytes.length, sha1,
				"client", sha512);
		AtomicInteger calls = new AtomicInteger();
		FetchManager.Lookups lookups = new FetchManager.Lookups(hashes -> {
			calls.incrementAndGet();
			return List.of(info);
		}, ids -> Map.of("proj-warm", "warm-slug"), murmurs -> List.of());

		try (ModrinthSha512Cache modrinthSha512 = new ModrinthSha512Cache(sha512File);
				PlatformCache cache = new PlatformCache(platformFile, modrinthSha512)) {
			FetchManager cold = new FetchManager(
					List.of(new FetchManager.FetchData("mods/w.jar", sha1, null, "mod", sha512)), cache, lookups);
			cold.fetch();
			assertEquals(1, calls.get());
			assertTrue(cold.hasListing(sha1));
		}

		calls.set(0);
		try (ModrinthSha512Cache reopenedSha512 = new ModrinthSha512Cache(sha512File);
				PlatformCache reopened = new PlatformCache(platformFile, reopenedSha512)) {
			FetchManager warm = new FetchManager(
					List.of(new FetchManager.FetchData("mods/w.jar", sha1, null, "mod", sha512)), reopened, lookups);
			warm.fetch();
			assertEquals(0, calls.get(), "warm run with persisted Modrinth SHA-512 must make zero requests");
			assertTrue(warm.hasListing(sha1));
			assertEquals(1, warm.sourcesFor(sha1).size());
			assertEquals(sha512, warm.modrinthSha512For(sha1));
		}
	}

	@Test
	void keepsSavedSourceWhenModrinthUnreachableAndNoSha512SavedYet() throws Exception {
		Path platformFile = tempDir.resolve("rc12-" + CacheFileNames.PLATFORM_CACHE);
		Path sha512File = tempDir.resolve("rc12-" + CacheFileNames.MODRINTH_SHA512_CACHE);
		byte[] modBytes = "rc12-mod-bytes".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(modBytes);
		String sha512 = HashUtils.sha512(modBytes);
		ModrinthAPI info = new ModrinthAPI(
				"proj-rc12", "https://cdn.modrinth.com/data/proj-rc12/r.jar", "1.0.0", "r.jar", modBytes.length, sha1,
				"client", sha512);
		FetchManager.Lookups unreachable = new FetchManager.Lookups(hashes -> null, ids -> null, murmurs -> List.of());

		try (ModrinthSha512Cache modrinthSha512 = new ModrinthSha512Cache(sha512File);
				PlatformCache cache = new PlatformCache(platformFile, modrinthSha512)) {
			// Simulate rc.12 cache entry without a saved Modrinth SHA-512.
			cache.putModrinth(sha1, info, "https://modrinth.com/mod/rc12");
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/r.jar", sha1, null, "mod", sha512)), cache, unreachable);
			manager.fetch();
			assertTrue(manager.unreachableProviders().contains(DownloadSource.Provider.MODRINTH));
			assertEquals(1, manager.sourcesFor(sha1).size(), "saved download source must be kept while unreachable");
			assertEquals(info.downloadUrl(), manager.sourcesFor(sha1).get(0).url());
		}
	}

	@Test
	void askLiveReusesSha512CacheWithoutRehashing() throws Exception {
		Path object = tempDir.resolve("cached-obj.bin");
		byte[] bytes = "cached-object-bytes".getBytes(StandardCharsets.UTF_8);
		Files.write(object, bytes);
		Files.setLastModifiedTime(object, FileTime.fromMillis(1_600_000_000_000L));
		String sha1 = HashUtils.sha1(bytes);
		String sha512 = HashUtils.sha512(bytes);
		ModrinthAPI info = new ModrinthAPI(
				"proj-live", "https://cdn.modrinth.com/data/proj-live/l.jar", "1.0.0", "l.jar", bytes.length, sha1,
				"client", sha512);
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				hashes -> List.of(info), ids -> Map.of("proj-live", "live-slug"), murmurs -> List.of());

		try (Sha512Cache sha512Cache = new Sha512Cache(tempDir.resolve(CacheFileNames.SHA512_CACHE));
				PlatformCache cache = new PlatformCache(tempDir.resolve("live-" + CacheFileNames.PLATFORM_CACHE))) {
			PlatformSourceLookup lookup = PlatformSourceLookup.resolving(cache, sha512Cache, lookups);
			Sha512Cache.resetComputedHashCount();
			assertEquals(
					(long) bytes.length,
					lookup.platformSizes(List.of(new PlatformSourceLookup.Query(sha1, bytes.length, object)))
							.get(sha1));
			assertEquals(1L, Sha512Cache.computedHashCount());
			assertEquals(
					(long) bytes.length,
					lookup.platformSizes(List.of(new PlatformSourceLookup.Query(sha1, bytes.length, object)))
							.get(sha1));
			assertEquals(1L, Sha512Cache.computedHashCount(), "warm askLive must reuse Sha512Cache");
		}
	}
}
