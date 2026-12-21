package pl.skidam.automodpack_core.config.merge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.config.merge.ConfigMerger.ApplyResult;
import pl.skidam.automodpack_core.config.merge.ConfigMerger.Layer;
import pl.skidam.automodpack_core.config.merge.ConfigMerger.RevertResult;

class ConfigMergerTest {

	private static byte[] utf8(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	private static String str(byte[] bytes) {
		return new String(bytes, StandardCharsets.UTF_8);
	}

	@Test
	void detectsSupportedFormatsByExtensionOnly() {
		assertEquals(MergeFormat.KEY_VALUE, MergeFormat.forPath("options.txt"));
		assertEquals(MergeFormat.KEY_VALUE, MergeFormat.forPath("config/custom.txt"));
		assertEquals(MergeFormat.KEY_VALUE, MergeFormat.forPath("config/iris.properties"));
		assertEquals(MergeFormat.KEY_VALUE, MergeFormat.forPath("config/mod.cfg"));
		assertEquals(MergeFormat.JSON, MergeFormat.forPath("config/sodium-options.json"));
		assertEquals(MergeFormat.JSON, MergeFormat.forPath("config/yacl.json5"));
		assertEquals(MergeFormat.JSON, MergeFormat.forPath("config/cloth.jsonc"));
		assertEquals(MergeFormat.TOML, MergeFormat.forPath("config/fml.toml"));
		assertNull(MergeFormat.forPath("mods/example.jar"));
		assertNull(MergeFormat.forPath("resourcepacks/pack.zip"));
	}

	@Test
	void optionsTxtResourcePackListMergeRespectsUserRemovalWhenEditableAndRevertsCleanly() throws Exception {
		String initial = "fov:0.5\nresourcePacks:[\"vanilla\",\"file/MyPack.zip\"]\nlang:en_us\n";
		String patch = "resourcePacks:[\"...\",\"file/FreshAnimations.zip\",\"file/ServerUI.zip\"]\n";

		// 1. Initial apply adds both server packs without disturbing MyPack or fov/lang.
		ApplyResult first = ConfigMerger
				.apply(MergeFormat.KEY_VALUE, utf8(initial), List.of(new Layer(utf8(patch), true)), null);
		assertTrue(first.changed());
		assertEquals(
				"fov:0.5\nresourcePacks:[\"vanilla\",\"file/MyPack.zip\",\"file/FreshAnimations.zip\",\"file/ServerUI.zip\"]\nlang:en_us\n",
				str(first.mergedBytes()));

		// 2. Re-applying is idempotent.
		ApplyResult noop = ConfigMerger.apply(
				MergeFormat.KEY_VALUE, first.mergedBytes(), List.of(new Layer(utf8(patch), true)), first.nextReceipt());
		assertFalse(noop.changed());
		assertArrayEquals(first.mergedBytes(), noop.mergedBytes());

		// 3. Player disables FreshAnimations.zip manually: editable merge remembers removal and does not re-enable it.
		String playerDisabled = "fov:0.5\nresourcePacks:[\"vanilla\",\"file/MyPack.zip\",\"file/ServerUI.zip\"]\nlang:en_us\n";
		ApplyResult afterDisable = ConfigMerger.apply(
				MergeFormat.KEY_VALUE, utf8(playerDisabled), List.of(new Layer(utf8(patch), true)),
				first.nextReceipt());
		assertFalse(afterDisable.changed());
		assertEquals(playerDisabled, str(afterDisable.mergedBytes()));

		// 4. Revert removes only what AutoModpack still injected (ServerUI.zip), keeping player's MyPack.zip.
		RevertResult reverted = ConfigMerger
				.revert(MergeFormat.KEY_VALUE, afterDisable.mergedBytes(), afterDisable.nextReceipt());
		assertTrue(reverted.changed());
		assertFalse(reverted.deleteFile());
		assertEquals(initial, str(reverted.revertedBytes()));
	}

	@Test
	void optionsTxtEnforcedResourcePackReappliesAfterManualRemoval() throws Exception {
		String initial = "resourcePacks:[\"vanilla\"]\n";
		String patch = "resourcePacks:[\"...\",\"file/RequiredPack.zip\"]\n";

		ApplyResult first = ConfigMerger
				.apply(MergeFormat.KEY_VALUE, utf8(initial), List.of(new Layer(utf8(patch), false)), null);
		assertEquals("resourcePacks:[\"vanilla\",\"file/RequiredPack.zip\"]\n", str(first.mergedBytes()));

		// Player removes it; enforced (editable = false) puts it back.
		ApplyResult enforced = ConfigMerger.apply(
				MergeFormat.KEY_VALUE, utf8(initial), List.of(new Layer(utf8(patch), false)), first.nextReceipt());
		assertTrue(enforced.changed());
		assertEquals("resourcePacks:[\"vanilla\",\"file/RequiredPack.zip\"]\n", str(enforced.mergedBytes()));
	}

	@Test
	void propertiesPreservesCommentsHandlesThreeWayUpdatesAndRevertsPrePackValues() throws Exception {
		String initial = "# Iris config\nshaderPack=(disabled)\nenableShaders=false\nmaxShadowRenderDistance=16\n";
		String patchV1 = "shaderPack=Complementary.zip\nenableShaders=true\n";
		String patchV2 = "shaderPack=BSL.zip\nenableShaders=true\n";

		ApplyResult v1 = ConfigMerger
				.apply(MergeFormat.KEY_VALUE, utf8(initial), List.of(new Layer(utf8(patchV1), true)), null);
		assertTrue(v1.changed());
		assertEquals(
				"# Iris config\nshaderPack=Complementary.zip\nenableShaders=true\nmaxShadowRenderDistance=16\n",
				str(v1.mergedBytes()));

		// Player turns off enableShaders manually, leaves shaderPack untouched.
		String playerEdited = "# Iris config\nshaderPack=Complementary.zip\nenableShaders=false\nmaxShadowRenderDistance=16\n";
		ApplyResult v2 = ConfigMerger.apply(
				MergeFormat.KEY_VALUE, utf8(playerEdited), List.of(new Layer(utf8(patchV2), true)), v1.nextReceipt());
		assertTrue(v2.changed());
		// shaderPack updates from v1 -> v2; enableShaders stays false (player override wins); comment preserved.
		assertEquals(
				"# Iris config\nshaderPack=BSL.zip\nenableShaders=false\nmaxShadowRenderDistance=16\n",
				str(v2.mergedBytes()));

		// Revert restores shaderPack to pre-pack (disabled) while keeping player's enableShaders=false and comment.
		RevertResult reverted = ConfigMerger.revert(MergeFormat.KEY_VALUE, v2.mergedBytes(), v2.nextReceipt());
		assertTrue(reverted.changed());
		assertEquals(initial, str(reverted.revertedBytes()));
	}

	@Test
	void jsonRecursiveMergeAndRevertLeavesUntouchedKeysIntact() throws Exception {
		String initial = """
				{
				  "quality": {
				    "weather": "FANCY",
				    "clouds": true
				  },
				  "tags": ["player"]
				}
				""";
		String patch = """
				{
				  "quality": {
				    "clouds": false
				  },
				  "tags": ["...", "pack"]
				}
				""";

		ApplyResult applied = ConfigMerger
				.apply(MergeFormat.JSON, utf8(initial), List.of(new Layer(utf8(patch), true)), null);
		assertTrue(applied.changed());
		String merged = str(applied.mergedBytes());
		assertTrue(merged.contains("\"weather\": \"FANCY\""));
		assertTrue(merged.contains("\"clouds\": false"));
		assertTrue(merged.contains("\"player\"") && merged.contains("\"pack\""));

		RevertResult reverted = ConfigMerger.revert(MergeFormat.JSON, applied.mergedBytes(), applied.nextReceipt());
		assertTrue(reverted.changed());
		String back = str(reverted.revertedBytes());
		assertTrue(back.contains("\"clouds\": true"));
		assertTrue(back.contains("\"player\"") && !back.contains("\"pack\""));
	}

	@Test
	void tomlMergePreservesCommentsAddsNestedTableAndRevertsCleanly() throws Exception {
		String initial = "# Forge FML config\nearlyWindowControl = true\n";
		String patch = "[dependencyOverrides]\nsable = [\"...\", \"-littletiles\"]\n";

		ApplyResult applied = ConfigMerger
				.apply(MergeFormat.TOML, utf8(initial), List.of(new Layer(utf8(patch), false)), null);
		assertTrue(applied.changed());
		String merged = str(applied.mergedBytes());
		assertTrue(merged.contains("# Forge FML config"), "comments must be preserved: " + merged);
		assertTrue(merged.contains("earlyWindowControl = true"), merged);
		assertTrue(merged.contains("sable") && merged.contains("-littletiles"), merged);

		// Idempotent re-apply
		ApplyResult noop = ConfigMerger.apply(
				MergeFormat.TOML, applied.mergedBytes(), List.of(new Layer(utf8(patch), false)), applied.nextReceipt());
		assertFalse(noop.changed());

		// Revert removes injected dependencyOverrides and leaves original file intact
		RevertResult reverted = ConfigMerger.revert(MergeFormat.TOML, applied.mergedBytes(), applied.nextReceipt());
		assertTrue(reverted.changed());
		String back = str(reverted.revertedBytes());
		assertTrue(back.contains("# Forge FML config"), back);
		assertTrue(back.contains("earlyWindowControl = true"), back);
		assertFalse(back.contains("littletiles"), back);
	}

	@Test
	void tomlListSpreadPreservesPrependAndAppendOrderWithComments() throws Exception {
		String initial = "# keep this comment\nitems = [\"player1\", \"player2\"]\n";
		String patch = "items = [\"first\", \"second\", \"...\", \"last\"]\n";

		ApplyResult applied = ConfigMerger
				.apply(MergeFormat.TOML, utf8(initial), List.of(new Layer(utf8(patch), true)), null);
		assertTrue(applied.changed());
		String merged = str(applied.mergedBytes());
		assertTrue(merged.contains("# keep this comment"), merged);
		assertTrue(
				merged.indexOf("\"first\"") < merged.indexOf("\"second\"")
						&& merged.indexOf("\"second\"") < merged.indexOf("\"player1\"")
						&& merged.indexOf("\"player1\"") < merged.indexOf("\"player2\"")
						&& merged.indexOf("\"player2\"") < merged.indexOf("\"last\""),
				"expected prepend before player items and append after: " + merged);

		RevertResult reverted = ConfigMerger.revert(MergeFormat.TOML, applied.mergedBytes(), applied.nextReceipt());
		assertTrue(reverted.changed());
		String back = str(reverted.revertedBytes());
		assertTrue(back.contains("# keep this comment"), back);
		assertTrue(back.contains("\"player1\"") && back.contains("\"player2\""), back);
		assertFalse(back.contains("\"first\"") || back.contains("\"second\"") || back.contains("\"last\""), back);
	}

	@Test
	void multiGroupLayersComposeAndDeleteCreatedFileOnRevert() throws Exception {
		Layer groupA = new Layer(utf8("resourcePacks:[\"...\",\"file/PackA.zip\"]\n"), true);
		Layer groupB = new Layer(utf8("resourcePacks:[\"...\",\"file/PackB.zip\"]\n"), false);

		// Target file does not exist yet
		ApplyResult applied = ConfigMerger.apply(MergeFormat.KEY_VALUE, null, List.of(groupA, groupB), null);
		assertTrue(applied.changed());
		assertTrue(applied.nextReceipt().createdFile);
		assertEquals("resourcePacks:[\"file/PackA.zip\",\"file/PackB.zip\"]\n", str(applied.mergedBytes()));

		// Player removes both: PackA (editable) stays removed, PackB (enforced) comes back!
		ApplyResult mixed = ConfigMerger.apply(
				MergeFormat.KEY_VALUE, utf8("resourcePacks:[]\n"), List.of(groupA, groupB), applied.nextReceipt());
		assertTrue(mixed.changed());
		assertEquals("resourcePacks:[\"file/PackB.zip\"]\n", str(mixed.mergedBytes()));

		// Full revert deletes the file since AutoModpack created it and it is now empty
		RevertResult reverted = ConfigMerger.revert(MergeFormat.KEY_VALUE, mixed.mergedBytes(), mixed.nextReceipt());
		assertTrue(reverted.changed());
		assertTrue(reverted.deleteFile());
		assertNull(reverted.revertedBytes());
	}

	@Test
	void listWithoutSpreadReplacesWholeListWhilePreservingRestOfFileAndReverts() throws Exception {
		String initial = "fov:0.5\nresourcePacks:[\"vanilla\",\"file/PlayerPack.zip\"]\nlang:en_us\n";
		String replacePatch = "resourcePacks:[\"file/OnlyServerPack.zip\"]\n";

		ApplyResult applied = ConfigMerger
				.apply(MergeFormat.KEY_VALUE, utf8(initial), List.of(new Layer(utf8(replacePatch), false)), null);
		assertTrue(applied.changed());
		assertEquals("fov:0.5\nresourcePacks:[\"file/OnlyServerPack.zip\"]\nlang:en_us\n", str(applied.mergedBytes()));

		// Revert restores the player's entire original resourcePacks list.
		RevertResult reverted = ConfigMerger
				.revert(MergeFormat.KEY_VALUE, applied.mergedBytes(), applied.nextReceipt());
		assertTrue(reverted.changed());
		assertEquals(initial, str(reverted.revertedBytes()));
	}

	@Test
	void listWithTrailingSpreadPrependsUnderneathPlayerPacks() throws Exception {
		String initial = "resourcePacks:[\"file/PlayerPack.zip\"]\n";
		String prependPatch = "resourcePacks:[\"file/BasePack.zip\",\"...\"]\n";

		ApplyResult applied = ConfigMerger
				.apply(MergeFormat.KEY_VALUE, utf8(initial), List.of(new Layer(utf8(prependPatch), true)), null);
		assertTrue(applied.changed());
		assertEquals("resourcePacks:[\"file/BasePack.zip\",\"file/PlayerPack.zip\"]\n", str(applied.mergedBytes()));

		RevertResult reverted = ConfigMerger
				.revert(MergeFormat.KEY_VALUE, applied.mergedBytes(), applied.nextReceipt());
		assertTrue(reverted.changed());
		assertEquals(initial, str(reverted.revertedBytes()));
	}

	@Test
	void laterGroupSpliceComposesOntoEarlierGroupReplace() throws Exception {
		String initial = "resourcePacks:[\"file/PlayerPack.zip\"]\n";
		Layer mainReplace = new Layer(utf8("resourcePacks:[\"file/MainPack.zip\"]\n"), false);
		Layer extraSplice = new Layer(utf8("resourcePacks:[\"...\",\"file/ExtraPack.zip\"]\n"), true);

		ApplyResult applied = ConfigMerger
				.apply(MergeFormat.KEY_VALUE, utf8(initial), List.of(mainReplace, extraSplice), null);
		assertTrue(applied.changed());
		assertEquals("resourcePacks:[\"file/MainPack.zip\",\"file/ExtraPack.zip\"]\n", str(applied.mergedBytes()));
	}

	@Test
	void jsonMergeDoesNotReformatOrRewriteWhenManagedKeysAlreadyMatch() throws Exception {
		// Mod wrote compact JSON; server's managed key already has the same value.
		String compactLive = "{\"quality\":{\"weather_quality\":\"FAST\",\"clouds\":true}}";
		String patch = "{\"quality\":{\"weather_quality\":\"FAST\"}}";

		ApplyResult first = ConfigMerger
				.apply(MergeFormat.JSON, utf8(compactLive), List.of(new Layer(utf8(patch), false)), null);
		assertFalse(first.changed(), "matching managed keys must not reformat or rewrite compact JSON");
		assertEquals(compactLive, str(first.mergedBytes()));

		// Re-syncing after the mod saves compact JSON again stays a no-op.
		ApplyResult second = ConfigMerger.apply(
				MergeFormat.JSON, utf8(compactLive), List.of(new Layer(utf8(patch), false)), first.nextReceipt());
		assertFalse(second.changed());
		assertEquals(compactLive, str(second.mergedBytes()));

		// Reverting when previous value already matched applied value is also a no-op.
		RevertResult reverted = ConfigMerger.revert(MergeFormat.JSON, utf8(compactLive), second.nextReceipt());
		assertFalse(reverted.changed());
		assertEquals(compactLive, str(reverted.revertedBytes()));
	}

	@Test
	void json5LosslessMergePreservesCommentsUnquotedKeysSingleQuotesAndTrailingCommas() throws Exception {
		String live = """
				{
				  // User's YACL/FTB config
				  enabled: true, // keep inline
				  theme: 'dark',
				  tags: [
				    // player tag
				    'alpha',
				  ],
				}
				""";
		String patch = """
				{
				  enabled: false,
				  tags: ['...', 'server'],
				}
				""";

		ApplyResult applied = ConfigMerger
				.apply(MergeFormat.JSON, utf8(live), List.of(new Layer(utf8(patch), false)), null);
		assertTrue(applied.changed());
		String merged = str(applied.mergedBytes());
		assertTrue(merged.contains("// User's YACL/FTB config"), merged);
		assertTrue(merged.contains("enabled: false, // keep inline"), merged);
		assertTrue(merged.contains("theme: 'dark',"), merged);
		assertTrue(merged.contains("// player tag\n    'alpha',"), merged);
		assertTrue(merged.contains("'server',"), merged);

		RevertResult reverted = ConfigMerger.revert(MergeFormat.JSON, applied.mergedBytes(), applied.nextReceipt());
		assertTrue(reverted.changed());
		String back = str(reverted.revertedBytes());
		assertTrue(back.contains("enabled: true, // keep inline"), back);
		assertFalse(back.contains("'server'"), back);
		assertTrue(back.contains("// player tag\n    'alpha',"), back);
	}

	@Test
	void compactJsonStaysCompactEvenWhenManagedKeyMutates() throws Exception {
		String compactLive = "{\"quality\":{\"weather\":\"FANCY\",\"clouds\":true}}";
		String patch = "{\"quality\":{\"clouds\":false}}";

		ApplyResult applied = ConfigMerger
				.apply(MergeFormat.JSON, utf8(compactLive), List.of(new Layer(utf8(patch), true)), null);
		assertTrue(applied.changed());
		assertEquals("{\"quality\":{\"weather\":\"FANCY\",\"clouds\":false}}", str(applied.mergedBytes()));
	}
}
