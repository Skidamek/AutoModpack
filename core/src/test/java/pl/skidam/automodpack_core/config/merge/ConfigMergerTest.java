package pl.skidam.automodpack_core.config.merge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.config.merge.ConfigMerger.Layer;
import pl.skidam.automodpack_core.config.merge.ConfigMerger.Merged;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.cstedit.Value;

class ConfigMergerTest {
	private static final boolean EDITABLE = true;
	private static final boolean ENFORCED = false;
	/** List items, some of which are equal as numbers but not as text. */
	private static final List<String> ITEMS = List.of("\"1.2\"", "\"1.20\"", "\"01\"", "\"1\"", "\"p\"", "\"q\"");

	/** One player's file, kept in sync by the same calls a client makes, receipt storage included. */
	private static final class PlayerFile {
		private final String path;
		private String text;
		private MergeReceipt receipt;

		private PlayerFile(String path, String text) {
			this.path = path;
			this.text = text;
		}

		private String sync(boolean editable, String... patches) throws IOException {
			return sync(Arrays.stream(patches).map(patch -> layer(patch, editable)).toArray(Layer[]::new));
		}

		private String sync(Layer... layers) throws IOException {
			Merged merged = ConfigMerger.apply(path, text == null ? null : utf8(text), List.of(layers), receipt);
			text = str(merged.bytes());
			receipt = ConfigTools.GSON.fromJson(ConfigTools.GSON.toJson(merged.receipt()), MergeReceipt.class);
			Merged again = ConfigMerger.apply(path, utf8(text), List.of(layers), receipt);
			assertEquals(text, str(again.bytes()), "a second sync must change nothing");
			return text;
		}

		private void edit(String from, String to) {
			assertTrue(text.contains(from), text);
			text = text.replace(from, to);
		}

		private String removePack() {
			Merged reverted = ConfigMerger.revert(path, text == null ? null : utf8(text), receipt);
			receipt = reverted.receipt();
			return text = reverted.bytes() == null ? null : str(reverted.bytes());
		}
	}

	private static Layer layer(String patch, boolean editable) {
		return new Layer(utf8(patch), editable);
	}

	private static byte[] utf8(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	private static String str(byte[] bytes) {
		return new String(bytes, StandardCharsets.UTF_8);
	}

	// --- Editable settings are presets, enforced ones always return ---

	@Test
	void aGameThatReadASectionInPlaceOfAValueIsRecognizedAfterAnEdit() throws IOException {
		byte[] launched = utf8("section = 1\nother = 1\n");
		Merged written = ConfigMerger.apply("a.toml", launched, List.of(layer("[section]\na = 2\n", EDITABLE)), null);
		byte[] edited = utf8(str(written.bytes()).replace("a = 2", "a = 3"));
		assertTrue(ConfigMerger.startedFromWritten("a.toml", edited, null, written.receipt()), str(edited));
		assertFalse(
				ConfigMerger.startedFromWritten("a.toml", utf8("section = 1\nother = 2\n"), null, written.receipt()));
	}

	@Test
	void editableSettingsKeepThePlayersEditUntilTheServerChangesThatSetting() throws Exception {
		String own = "# Iris config\nshaderPack=(disabled)\nenableShaders=false\nmaxShadowRenderDistance=16\n";
		PlayerFile iris = new PlayerFile("config/iris.properties", own);
		iris.sync(EDITABLE, "shaderPack=Complementary.zip\nenableShaders=true\n");
		iris.edit("shaderPack=Complementary.zip", "shaderPack=Mine.zip");
		iris.edit("enableShaders=true\n", "");

		String edited = "# Iris config\nshaderPack=Mine.zip\nmaxShadowRenderDistance=16\n";
		assertEquals(edited, iris.sync(EDITABLE, "shaderPack=Complementary.zip\nenableShaders=true\n"));

		// Only the setting the server changed is replaced; the removed one stays removed
		assertEquals(
				edited.replace("Mine.zip", "BSL.zip"), iris.sync(EDITABLE, "shaderPack=BSL.zip\nenableShaders=true\n"));
		assertEquals(edited, iris.removePack());
	}

	@Test
	void enforcedSettingsReturnAndRevertToTheOriginalValue() throws Exception {
		String own = "[General]\nview = 12\n\n[Fog]\nview = 3\n";
		PlayerFile file = new PlayerFile("config/mod.ini", own);
		String merged = "[General]\nview = 8\n\n[Fog]\nview = 3\n";
		assertEquals(merged, file.sync(ENFORCED, "[General]\nview=8\n"));
		file.edit("view = 8", "view = 32");
		assertEquals(merged, file.sync(ENFORCED, "[General]\nview=8\n"));
		assertEquals(own, file.removePack());
	}

	@Test
	void editableListItemsStayOffOnceDisabledWhoeverAddedThem() throws Exception {
		String own = "fov:0.5\nresourcePacks:[\"vanilla\",\"file/Fresh.zip\"]\nlang:en_us\n";
		String patch = "resourcePacks:[\"...\",\"file/Fresh.zip\",\"file/UI.zip\",\"file/Top.zip\"]\n";
		PlayerFile options = new PlayerFile("options.txt", own);
		assertEquals(
				own.replace("Fresh.zip\"", "Fresh.zip\",\"file/UI.zip\",\"file/Top.zip\""),
				options.sync(EDITABLE, patch));
		options.edit("\"file/Fresh.zip\",\"file/UI.zip\",", "");

		String disabled = "fov:0.5\nresourcePacks:[\"vanilla\",\"file/Top.zip\"]\nlang:en_us\n";
		assertEquals(disabled, options.sync(EDITABLE, patch));
		assertEquals(disabled.replace(",\"file/Top.zip\"", ""), options.removePack());
	}

	@Test
	void enforcedListItemsReturnToTheirPlace() throws Exception {
		PlayerFile options = new PlayerFile("options.txt", "resourcePacks:[\"vanilla\",\"file/Mine.zip\"]\n");
		String patch = "resourcePacks:[\"file/Base.zip\",\"...\",\"file/A.zip\",\"file/B.zip\"]\n";
		String merged = "resourcePacks:[\"file/Base.zip\",\"vanilla\",\"file/Mine.zip\",\"file/A.zip\",\"file/B.zip\"]\n";
		assertEquals(merged, options.sync(ENFORCED, patch));
		options.edit("\"file/A.zip\",", "");
		options.edit("\"file/Base.zip\",", "");
		assertEquals(merged, options.sync(ENFORCED, patch));
		assertEquals("resourcePacks:[\"vanilla\",\"file/Mine.zip\"]\n", options.removePack());
	}

	@Test
	void settingsAndItemsTheServerDropsAreTakenBackOut() throws Exception {
		PlayerFile options = new PlayerFile("options.txt", "fov:0.5\nresourcePacks:[\"vanilla\"]\n");
		options.sync(EDITABLE, "fov:0.9\ngamma:1.0\nresourcePacks:[\"...\",\"file/A.zip\",\"file/B.zip\"]\n");
		assertEquals(
				"fov:0.5\nresourcePacks:[\"vanilla\",\"file/B.zip\"]\n",
				options.sync(EDITABLE, "resourcePacks:[\"...\",\"file/B.zip\"]\n"));
	}

	@Test
	void numbersAModSavesInItsOwnWayAreNotPlayerEdits() throws Exception {
		String own = "{\n  \"scale\": 0.5,\n  \"speed\": 2\n}\n";
		PlayerFile file = new PlayerFile("config/mod.json", own);
		file.sync(EDITABLE, "{\"scale\": 0.1, \"speed\": 1}");
		file.edit("0.1", "0.10000000149011612"); // a float written back as a double
		file.edit("\"speed\": 1", "\"speed\": 1.0");
		String resaved = file.text;
		assertEquals(resaved, file.sync(ENFORCED, "{\"scale\": 0.1, \"speed\": 1}"));
		assertEquals(own, file.removePack());
	}

	@Test
	void whatAModMakesOfAnEnforcedValueGoesBackInItsPlace() throws Exception {
		record Case(String own, String patch, String ours, String saved) {}
		for (Case c : List.of(
				new Case("[\"dirt\"]", "[\"...\", \"Stone\"]", "\"Stone\"", "\"minecraft:stone\""),
				new Case("[\"stone\"]", "[\"...\", \"Stone\"]", "\"Stone\"", "\"stone\""),
				new Case(
						"[{\"id\": \"a\"}]", "[\"...\", {\"id\": \"b\", \"count\": 1}]", "\"count\":",
						"\"enabled\": true, \"count\":"))) {
			String own = "{\"items\": " + c.own() + "}";
			String patch = "{\"items\": " + c.patch() + "}";
			PlayerFile file = new PlayerFile("config/mod.json", own);
			String merged = file.sync(ENFORCED, patch);
			for (int launch = 0; launch < 5; launch++) {
				file.edit(c.ours(), c.saved());
				assertEquals(merged.replaceAll("\\s", ""), file.sync(ENFORCED, patch).replaceAll("\\s", ""));
			}
			file.edit(c.ours(), c.saved());
			assertEquals(own, file.removePack());
		}

		PlayerFile file = new PlayerFile("config/mod.json", "{\"mode\": \"NONE\"}");
		file.sync(ENFORCED, "{\"mode\": \"Fast\"}");
		file.edit("Fast", "FAST");
		assertEquals("{\"mode\": \"Fast\"}", file.sync(ENFORCED, "{\"mode\": \"Fast\"}"));
		file.edit("Fast", "FAST");
		assertEquals("{\"mode\": \"NONE\"}", file.removePack());
	}

	@Test
	void anEnforcedRuleCannotBeSwitchedOffByDroppingItsField() throws Exception {
		for (String rules : List
				.of("[\"...\", {\"mod\": \"x\", \"allow\": false}]", "[{\"mod\": \"x\", \"allow\": false}]")) {
			PlayerFile file = new PlayerFile("config/mod.toml", "rules = []\n");
			String patch = "rules = " + rules.replace("\"mod\":", "mod =").replace("\"allow\":", "allow =") + "\n";
			String merged = file.sync(ENFORCED, patch);
			file.edit(", allow = false", "");
			assertEquals(merged, file.sync(ENFORCED, patch));
		}
	}

	@Test
	void anItemThePlayerPutsInAnEnforcedItemsPlaceDoesNotStandInForIt() throws Exception {
		PlayerFile file = new PlayerFile("config/mod.json", "{\"items\": [\"stone\"]}");
		file.sync(ENFORCED, "{\"items\": [\"...\", \"Stone\"]}");
		file.edit("\"Stone\"", "\"dirt\"");
		assertEquals(
				"{\"items\": [\"stone\", \"dirt\", \"Stone\"]}",
				file.sync(ENFORCED, "{\"items\": [\"...\", \"Stone\"]}"));
	}

	@Test
	void textThatLooksLikeANumberIsStillText() throws Exception {
		record Case(String path, String own, String patch, String merged) {}
		for (Case c : List.of(
				new Case(
						"m.json", "{\"v\": [\"1.2\"]}", "{\"v\": [\"...\", \"1.20\"]}", "{\"v\": [\"1.2\", \"1.20\"]}"),
				new Case("m.toml", "v = [\"1.2\"]\n", "v = [\"...\", \"1.20\"]\n", "v = [\"1.2\", \"1.20\"]\n"),
				new Case("options.txt", "v:[\"1.2\"]\n", "v:[\"...\",\"1.20\"]\n", "v:[\"1.2\",\"1.20\"]\n"))) {
			PlayerFile file = new PlayerFile(c.path(), c.own());
			assertEquals(c.merged(), file.sync(ENFORCED, c.patch()));
			assertEquals(c.own(), file.removePack());
		}
		PlayerFile json = new PlayerFile("m.json", "{\"version\": \"1.0\"}");
		json.sync(ENFORCED, "{\"version\": \"1.20\"}");
		json.edit("1.20", "1.2");
		assertEquals("{\"version\": \"1.20\"}", json.sync(ENFORCED, "{\"version\": \"1.20\"}"));
	}

	@Test
	void aLineFilesNumberIsRecognizedAfterAModSavesIt() throws Exception {
		PlayerFile options = new PlayerFile("options.txt", "gamma:0.5\nlang:en_us\n");
		options.sync(ENFORCED, "gamma:0.1\n");
		options.edit("0.1", "0.10000000149011612");
		String resaved = options.text;
		assertEquals(resaved, options.sync(ENFORCED, "gamma:0.1\n"));
		assertEquals("gamma:0.5\nlang:en_us\n", options.removePack());
	}

	@Test
	void aSettingThatIsASectionInThePlayersFileIsLeftOutAndTheRestMerges() throws Exception {
		String own = "keep=1\nview=12\n\n[fog]\nnear=3\n";
		for (boolean editable : new boolean[]{EDITABLE, ENFORCED}) {
			PlayerFile file = new PlayerFile("config/mod.ini", own);
			assertEquals(own.replace("view=12", "view=8"), file.sync(editable, "view=8\nfog=2\n"));
			assertEquals(own, file.removePack());
		}
	}

	// --- Groups ---

	@Test
	void laterGroupsWinSettingsAndStackListItems() throws Exception {
		PlayerFile options = new PlayerFile("options.txt", "fov:0.5\nresourcePacks:[\"file/Mine.zip\"]\n");
		assertEquals(
				"fov:0.9\nresourcePacks:[\"file/Mine.zip\",\"file/A.zip\",\"file/B.zip\"]\n",
				options.sync(
						layer("fov:0.8\nresourcePacks:[\"...\",\"file/A.zip\"]\n", EDITABLE),
						layer("fov:0.9\nresourcePacks:[\"...\",\"file/B.zip\"]\n", ENFORCED)));
		options.edit(",\"file/A.zip\",\"file/B.zip\"", "");
		assertEquals(
				"fov:0.9\nresourcePacks:[\"file/Mine.zip\",\"file/B.zip\"]\n",
				options.sync(
						layer("fov:0.8\nresourcePacks:[\"...\",\"file/A.zip\"]\n", EDITABLE),
						layer("fov:0.9\nresourcePacks:[\"...\",\"file/B.zip\"]\n", ENFORCED)));
	}

	@Test
	void aLaterGroupAddsToTheListAnEarlierGroupReplaced() throws Exception {
		String own = "resourcePacks:[\"file/Mine.zip\"]\n";
		PlayerFile options = new PlayerFile("options.txt", own);
		assertEquals(
				"resourcePacks:[\"file/Only.zip\",\"file/Extra.zip\"]\n",
				options.sync(
						ENFORCED, "resourcePacks:[\"file/Only.zip\"]\n",
						"resourcePacks:[\"...\",\"file/Extra.zip\"]\n"));
		assertEquals(own, options.removePack());
	}

	// --- The rest of the file keeps its bytes ---

	@Test
	void json5KeepsCommentsAndSpelling() throws Exception {
		String own = """
				{
				  // YACL config
				  enabled: true, // keep inline
				  theme: 'dark',
				  tags: [
				    // mine
				    'alpha',
				  ],
				}
				""";
		PlayerFile file = new PlayerFile("config/yacl.json5", own);
		assertEquals(
				own.replace("enabled: true", "enabled: false").replace("'alpha',\n", "'alpha',\n    'server',\n"),
				file.sync(ENFORCED, "{enabled: false, tags: ['...', 'server']}"));
		assertEquals(own, file.removePack());
	}

	@Test
	void compactJsonAndWindowsLineEndingsStayThatWay() throws Exception {
		String json = "{\"quality\":{\"weather\":\"FANCY\",\"clouds\":true}}";
		PlayerFile sodium = new PlayerFile("config/sodium-options.json", json);
		assertEquals(json.replace("true", "false"), sodium.sync(ENFORCED, "{\"quality\": {\"clouds\": false}}"));
		assertEquals(json, sodium.removePack());

		String toml = "# FML\r\ncontrol = true\r\n";
		PlayerFile fml = new PlayerFile("config/fml.toml", toml);
		String merged = fml.sync(ENFORCED, "control = false\n[overrides]\nsable = [\"...\", \"-tiles\"]\n");
		assertTrue(merged.startsWith("# FML\r\ncontrol = false\r\n"), merged);
		assertTrue(merged.replace("\r\n", "").indexOf('\n') < 0, "a line lost its Windows ending: " + merged);
		assertEquals(toml, fml.removePack());
	}

	@Test
	void thePlayersOwnEmptyObjectSurvivesARevert() throws Exception {
		PlayerFile file = new PlayerFile("config/mod.json", "{\n  \"colors\": {}\n}\n");
		file.sync(ENFORCED, "{\"colors\": {\"sky\": \"blue\"}, \"extra\": {\"deep\": {\"on\": true}}}");
		String reverted = file.removePack();
		assertTrue(reverted.contains("colors") && !reverted.contains("sky") && !reverted.contains("extra"), reverted);
	}

	@Test
	void aValueInTheWayOfAnObjectComesBack() throws Exception {
		String own = "{\"clouds\": true, \"fov\": 70}";
		PlayerFile file = new PlayerFile("config/mod.json", own);
		assertEquals(
				"{\"clouds\": {\"height\": 5}, \"fov\": 70}",
				file.sync(ENFORCED, "{\"clouds\": {\"height\": 5}}").replaceAll("\\s*\\n\\s*", ""));
		assertEquals(own.replace(" ", ""), file.removePack().replace(" ", ""));
	}

	// --- No usable file ---

	@Test
	void withoutAFileTheMergeFileIsInstalledAsItIs() throws Exception {
		PlayerFile file = new PlayerFile("config/mod.json5", null);
		assertEquals(
				"{\n  // Ours\n  packs: ['a'], fov: 70,\n}\n",
				file.sync(EDITABLE, "{\n  // Ours\n  packs: ['...', 'a'], fov: 70,\n}\n"));
		assertNull(file.removePack());

		file.sync(EDITABLE, "{fov: 70}");
		file.edit("fov: 70", "fov: 70, mine: 1");
		assertEquals("{mine: 1}", file.removePack());
	}

	@Test
	void aFileThatCannotBeReadIsNeverReplacedByAPartOfOne() throws Exception {
		for (String[] own : new String[][]{{"config/mod.json", "{\"fov\": 70,, <<<<<<< HEAD", "{\"enabled\": false}"},
				{"config/mod.yml", "enabled: true\nworlds:\n  overworld:\n    height: 5\n", "enabled: false\n"},
				{"config/mod.toml", "[a.b]\nmode = fast\nsize = 1\n", "a.b.size = 2\n"}}) {
			for (boolean editable : new boolean[]{EDITABLE, ENFORCED}) {
				PlayerFile file = new PlayerFile(own[0], own[1]);
				assertEquals(own[1], file.sync(editable, own[2]), own[0]);
			}
		}

		PlayerFile file = new PlayerFile("config/mod.json", "{\"fov\": 70}");
		file.sync(ENFORCED, "{\"fov\": 90}");
		file.edit("90", "90,,");
		String broken = file.text;
		assertEquals(broken, file.sync(ENFORCED, "{\"fov\": 90}"));
		file.edit("90,,", "90");
		file.sync(ENFORCED, "{\"fov\": 90}");
		assertEquals("{\"fov\": 70}", file.removePack(), "a repaired file still knows the player's own value");

		file.sync(ENFORCED, "{\"fov\": 90}");
		file.text = broken;
		assertEquals(broken, file.removePack());
	}

	// --- Formats ---

	@Test
	void contentDecidesTheFormatAndTheExtensionOnlyHints() throws Exception {
		record Case(String path, String own, String patch, String merged) {}
		List<Case> cases = List.of(
				new Case("config/json.cfg", "{\"a\": 1, \"b\": 2}", "{\"a\": 5}", "{\"a\": 5, \"b\": 2}"),
				new Case("config/toml.conf", "[x]\na = [1,\n 2]\nb = 2\n", "x.b = 5\n", "[x]\na = [1,\n 2]\nb = 5\n"),
				new Case("config/lines.whatever", "a: 1\nb: text here\n", "a:5\n", "a: 5\nb: text here\n"),
				new Case("noextension", "a=C:\\Games\nb=2\n", "b=5\n", "a=C:\\Games\nb=5\n"));
		for (Case c : cases) {
			PlayerFile file = new PlayerFile(c.path(), c.own());
			assertEquals(c.merged(), file.sync(ENFORCED, c.patch()), c.path());
			assertEquals(c.own(), file.removePack(), c.path());
		}
	}

	@Test
	void unmergeablePackFilesAreRefused() {
		for (String[] refused : new String[][]{{"config/list.json", "[1, 2]"}, {"config/list.txt", "[\"a\"]"},
				{"config/mod.json", "{\"a\": }"}, {"config/mod.toml", "mode = fast\n"},
				{"config/mod.toml", "name = \"unclosed\n"}, {"config/mod.yml", "a:\n  b: 1\n"},
				{"config/forge.cfg", "general {\n    B:x=true\n}\n"}}) {
			assertThrows(
					IOException.class, () -> ConfigMerger.requireMergeable(refused[0], List.of(utf8(refused[1]))),
					refused[0]);
		}
		assertThrows(
				IOException.class,
				() -> ConfigMerger.requireMergeable("config/mod.cfg", List.of(utf8("{\"a\": 1}"), utf8("a=1\n"))));
		assertThrows(
				IOException.class,
				() -> ConfigMerger.requireMergeable("config/mod.ini", List.of(utf8("[a]\nb=1\n"), utf8("a=1\n"))));
	}

	/**
	 * For any file and any sequence of enforced or editable packs without player edits, every list item the pack asks for
	 * is there, syncing twice equals syncing once, and removing the pack gives back the exact original file.
	 */
	@Test
	void removingThePackRestoresAnyUneditedFile() throws Exception {
		Random random = new Random(42);
		String[] keys = {"a", "b", "c", "d"};
		for (int round = 0; round < 3000; round++) {
			int format = random.nextInt(3);
			String path = new String[]{"x.json", "x.toml", "x.txt"}[format];
			String own = randomConfig(random, format, keys, false);
			PlayerFile file = new PlayerFile(path, own);
			List<String> patches = new ArrayList<>();
			for (int sync = 0; sync <= random.nextInt(3); sync++) {
				String patch = randomConfig(random, format, keys, true);
				patches.add(patch);
				file.sync(random.nextBoolean(), patch);
				for (String item : ITEMS) {
					assertTrue(
							!patch.contains(item) || file.text.contains(item),
							() -> item + "\n" + patch + "\n" + file.text);
				}
			}
			String trace = "own:\n" + own + "\npatches:\n" + String.join("\n--\n", patches) + "\nmerged:\n" + file.text;
			assertArrayEquals(utf8(own), utf8(file.removePack()), trace + "\nreverted:\n" + file.text);
		}
	}

	/** For any file, any editable pack, and any player edits, turning the pack off and on again changes no value. */
	@Test
	void turningThePackOffAndOnKeepsEveryValueThePlayerLeft() throws Exception {
		Random random = new Random(7);
		String[] keys = {"a", "b", "c", "d"};
		for (int round = 0; round < 3000; round++) {
			int format = random.nextInt(3);
			String path = new String[]{"x.json", "x.toml", "x.txt"}[format];
			String patch = randomConfig(random, format, keys, true);
			PlayerFile file = new PlayerFile(path, randomConfig(random, format, keys, false));
			String own = file.text;
			file.sync(EDITABLE, patch);
			String assign = new String[]{": ", " = ", ":"}[format];
			for (String key : List.of("a", "b")) {
				String name = format == 0 ? "\"" + key + "\"" : key;
				if (random.nextBoolean()) file.text = file.text.replaceAll(name + assign + "\\d", name + assign + "9");
			}
			for (String item : ITEMS) {
				if (random.nextInt(3) == 0) file.text = file.text.replaceAll(item + ",? ?|, ?" + item, "");
			}
			file.text = file.text.replaceAll(", ?]", "]");
			String chosen = file.text;
			file.removePack();
			file.sync(EDITABLE, patch);
			assertEquals(
					values(path, chosen), values(path, file.text),
					"own:\n" + own + "\npatch:\n" + patch + "\nchosen:\n" + chosen + "\nafter:\n" + file.text);
		}
	}

	/** Every setting in a file by its name, lists as the items in them: one without any is the same as no list. */
	private static Map<String, String> values(String path, String text) throws IOException {
		Map<String, String> values = new TreeMap<>();
		MergeFormat.Opened opened = MergeFormat.open(path, null, List.of(utf8(text)));
		opened.documents().get(0).tree().members().forEach((key, value) -> {
			Value meaning = opened.format().meaning(value);
			if (!(meaning instanceof Value.Arr list)) {
				values.put(key, meaning.toString());
			} else if (list.size() > 0) {
				values.put(key, list.elements().stream().map(Value::toString).sorted().toList().toString());
			}
		});
		return values;
	}

	private static String randomConfig(Random random, int format, String[] keys, boolean patch) {
		List<String> members = new ArrayList<>();
		String assign = new String[]{": ", " = ", ":"}[format];
		for (String key : keys) {
			// Every key keeps one shape, as config keys do
			String value = switch (key) {
				case "a", "b" -> String.valueOf(random.nextInt(4));
				case "c" -> {
					List<String> items = new ArrayList<>();
					for (String item : ITEMS) {
						if (random.nextInt(3) == 0) items.add(item);
					}
					Collections.shuffle(items, random);
					if (patch && random.nextBoolean()) items.add(random.nextInt(items.size() + 1), "\"...\"");
					yield "[" + String.join(format == 2 ? "," : ", ", items) + "]";
				}
				default -> format == 2 ? "text here" : "{\"n\"" + assign + random.nextInt(4) + "}";
			};
			if (random.nextInt(3) > 0) members.add((format == 0 ? "\"" + key + "\"" : key) + assign + value);
		}
		if (members.isEmpty()) members.add((format == 0 ? "\"z\"" : "z") + assign + "1");
		// In a line file the pack may want a plain setting where the player has a section
		if (format == 2 && patch && random.nextInt(4) == 0) {
			members.add("s:1");
		} else if (format == 2 && random.nextBoolean()) {
			members.add("[s]\nn:" + random.nextInt(4));
		}
		return format == 0 ? "{\n  " + String.join(",\n  ", members) + "\n}\n" : String.join("\n", members) + "\n";
	}
}
