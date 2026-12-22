package pl.skidam.automodpack_core.modpack.boot;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.loader.DeclaredMod;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver;
import pl.skidam.automodpack_core.modpack.group.GroupValidationException;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;

/** The check looks at few combinations; these packs are small enough to try them all and compare. */
class GroupBootCheckPropertyTest {
	private static final int GROUPS = 6;

	@Test
	void findsExactlyWhatTryingEveryCombinationFinds() {
		int checked = 0;
		int withCauses = 0;
		for (int seed = 0; seed < 3_000; seed++) {
			Random random = new Random(seed);
			BootFixtures pack = randomPack(random);
			GroupManifest manifest;
			try {
				manifest = pack.manifest();
			} catch (GroupValidationException unpublishable) {
				continue;
			}
			Set<BootCause.Identity> expected = tryEverything(manifest, pack);
			Set<BootCause.Identity> found = GroupBootCheck.identities(manifest, pack.shipped(), pack.rules());
			Set<BootCause.Identity> missed = new HashSet<>(expected);
			missed.removeAll(found);
			Set<BootCause.Identity> wrong = new HashSet<>(found);
			wrong.removeAll(expected);
			assertTrue(
					missed.isEmpty() && wrong.isEmpty(),
					"seed " + seed + ": missed " + missed + ", wrong " + wrong + describe(manifest, pack));
			checked++;
			if (!expected.isEmpty()) withCauses++;
		}
		assertTrue(checked > 300 && withCauses > 200, checked + " packs, " + withCauses + " with causes");
	}

	private static String describe(GroupManifest manifest, BootFixtures pack) {
		StringBuilder text = new StringBuilder();
		manifest.categories()
				.forEach((id, category) -> text.append("\n").append(id).append(" ").append(category.pick()));
		manifest.groups()
				.forEach(
						(id, group) -> text.append("\n")
								.append(id)
								.append(" ")
								.append(group)
								.append(" ")
								.append(pack.shipped().jars().get(id).get(0).mods()));
		return text.toString();
	}

	private static Set<BootCause.Identity> tryEverything(GroupManifest manifest, BootFixtures pack) {
		Set<BootCause.Identity> causes = new HashSet<>();
		List<String> ids = List.copyOf(manifest.groups().keySet());
		for (ClientPlatform platform : manifest.coveredPlatforms()) {
			for (int choice = 0; choice < 1 << ids.size(); choice++) {
				Set<String> on = new TreeSet<>();
				Set<String> off = new TreeSet<>();
				for (int index = 0; index < ids.size(); index++) {
					if (!manifest.groups().get(ids.get(index)).selection().choosable()) continue;
					((choice >> index & 1) == 1 ? on : off).add(ids.get(index));
				}
				try {
					Set<String> groups = GroupSelectionResolver
							.resolve(manifest, new SelectionIntent(on, off), platform)
							.selectedGroups();
					ClientMods
							.causes(
									pack.rules(), pack.shipped().jars(), ids.stream().filter(groups::contains).toList(),
									DependencyOverrides.NONE)
							.forEach(cause -> causes.add(cause.identity()));
				} catch (SelectionResolutionException impossible) {
					// No player can choose this.
				}
			}
		}
		return causes;
	}

	private static BootFixtures randomPack(Random random) {
		BootFixtures pack = new BootFixtures(random.nextBoolean() ? "fabric" : "neoforge");
		CategoryPickMode[] modes = CategoryPickMode.values();
		for (String category : List.of("x", "y")) pack.category(category, modes[random.nextInt(modes.length)]);
		for (int index = 0; index < GROUPS; index++) {
			GroupSelectionMode[] selections = GroupSelectionMode.values();
			JarFacts jar = pack.jar(randomMod(pack, random, "m" + random.nextInt(GROUPS)));
			pack.group("g" + index, selections[random.nextInt(selections.length)], jar);
			var fields = pack.fieldsOf("g" + index);
			if (fields.selection.choosable() && random.nextInt(2) == 0) {
				fields.category = random.nextBoolean() ? "x" : "y";
			}
			if (random.nextInt(4) == 0) fields.requires = Set.of("g" + (index + 1) % GROUPS);
			if (random.nextInt(6) == 0) fields.conflicts = Set.of("g" + (index + 2) % GROUPS);
			if (random.nextInt(6) == 0) fields.compatiblePlatforms = Set.of("windows");
		}
		return pack;
	}

	private static DeclaredMod randomMod(BootFixtures pack, Random random, String id) {
		String[] rules = new String[random.nextInt(3)];
		for (int index = 0; index < rules.length; index++) {
			String kind = List.of("needs", "optional", "breaks").get(random.nextInt(3));
			rules[index] = kind + " m" + random.nextInt(GROUPS) + " " + (random.nextBoolean() ? ">=" : "<")
					+ random.nextInt(4);
		}
		return pack.mod(id, String.valueOf(random.nextInt(4)), rules);
	}
}
