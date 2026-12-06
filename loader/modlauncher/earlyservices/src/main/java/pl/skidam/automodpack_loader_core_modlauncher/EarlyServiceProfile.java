package pl.skidam.automodpack_loader_core_modlauncher;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.loader.ServiceJarIndex;

/**
 * One ModLauncher-family loader generation's early-service constants and probes: the service files it
 * hosts, the child SERVICE layer's display name, and the few decisions that differ per generation.
 *
 * <p>
 * This record names only shared ModLauncher and core types, never a Forge or NeoForge SPI type, so
 * the shared bridge that consumes it stays verifiable on both loaders. Each generation supplies its
 * instance from its own module, which is only ever loaded by that generation.
 */
public record EarlyServiceProfile(
		String transformationService,
		Set<String> handledServices,
		List<String> activelyRunServices,
		Set<String> handleableServices,
		String childLoaderName,
		ServiceJarIndex.ExtraFacts<Boolean> extraFacts,
		Predicate<ServiceJarIndex.Facts<?>> nativelyServiceClaimed,
		Predicate<Path> skipGameBridge) {}
