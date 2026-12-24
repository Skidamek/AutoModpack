package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.GroupSelectionList;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Group;
import pl.skidam.automodpack_core.host.ServerScreenJsons.GroupDetail;
import pl.skidam.automodpack_core.host.ServerScreenJsons.GroupRules;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** The groups the server's pack is made of, laid out like the player's picker but with nothing to choose; opening one shows its rules and files. */
final class ServerGroupsScreen extends WorkspaceScreen {
	private final ServerScreen server;
	private boolean asked;
	private GroupManifest manifest;
	private Map<String, Group> groups;
	private List<String> newFolders;
	private MutableComponent outcome;

	ServerGroupsScreen(ServerScreen server) {
		super(server, null, VersionedText.text("automodpack.server.groups"));
		this.server = server;
	}

	@Override
	protected void init() {
		super.init();
		if (!asked) {
			asked = true;
			beginBusy();
			load();
		}
		List<ActionDefinition> footer = new ArrayList<>();
		footer.add(backAction());
		footer.add(enabled("automodpack.browser.view.allFiles", () -> open(null)));
		boolean imports = server.allows(Action.IMPORT);
		if (imports) footer.add(enabled("automodpack.server.import", () -> importFolders(null)));
		ActionRow[] rail = {actionRow(ActionAreaLayout.RowKind.FOOTER, footer.toArray(ActionDefinition[]::new))};
		if (manifest != null) {
			showList(
					new GroupSelectionList(
							this.minecraft, this.width, this.height, pageWidth(), GroupCards.LIST_TOP,
							railTop(rail) - GroupCards.LIST_FOOTER_GAP, cards(), this::press, item -> open(item.id()),
							item -> {}, item -> {}));
		}
		var buttons = rail(rail);
		if (imports) {
			setTooltip(buttons.get(buttons.size() - 1), VersionedText.text("automodpack.server.importTooltip"));
		}
	}

	private ActionDefinition enabled(String key, Runnable press) {
		return isBusy() || manifest == null ? disabledAction(VersionedText.text(key))
				: optionalAction(VersionedText.text(key), button -> press.run());
	}

	// ------------------------------------------------------------------ cards

	private List<GroupSelectionList.Item> cards() {
		List<String> included = groups.keySet()
				.stream()
				.filter(id -> !manifest.groups().get(id).selection().choosable())
				.toList();
		List<GroupSelectionList.Item> items = new ArrayList<>();
		// First, because a folder waiting here is what the host came to look at.
		if (!newFolders.isEmpty()) {
			items.add(GroupCards.section("automodpack.server.newFolders"));
			for (String folder : newFolders) {
				items.add(
						GroupSelectionList.Item.folder(folder, VersionedText.text("automodpack.server.newFolderAdd")));
			}
		}
		items.addAll(GroupCards.sections(manifest, included, new GroupCards.Cards() {
			@Override
			public GroupSelectionList.Item header(String categoryId, GroupManifest.Category category) {
				return GroupSelectionList.Item.header(
						categoryId, GroupCards.heading(VersionedText.literal(manifest.categoryDisplayName(categoryId))),
						GroupCards.headerSubtitle(category));
			}

			@Override
			public List<GroupSelectionList.Item> choices(
					String categoryId,
					GroupManifest.Category category,
					List<String> groupIds) {
				return groupIds.stream().map(ServerGroupsScreen.this::card).toList();
			}

			@Override
			public GroupSelectionList.Item included(String groupId) {
				return card(groupId);
			}
		}));
		return items;
	}

	private void press(GroupSelectionList.Item item) {
		if (item.kind() == GroupSelectionList.Kind.NEW_FOLDER) importFolders(item.id());
		else open(item.id());
	}

	private GroupSelectionList.Item card(String groupId) {
		Group group = groups.get(groupId);
		Component subtitle = subtitle(group, manifest.groups().get(groupId));
		return GroupSelectionList.Item.viewed(
				groupId, group.category, VersionedText.literal(manifest.displayName(groupId)), subtitle,
				group.files == 0 ? VersionedText.literal("") : GroupCards.metrics(group.files, group.bytes),
				GroupCards.tooltip(GroupCards.facts(manifest, groupId), subtitle, this.font, pageWidth()));
	}

	/** What needs the operator's attention, or else how players get the group and what it is. */
	private static Component subtitle(Group group, GroupManifest.Group settings) {
		String warning = warning(group);
		if (warning != null) return VersionedText.text(warning).withStyle(ChatFormatting.YELLOW);
		String selection = switch (settings.selection()) {
			case REQUIRED -> VersionedText.str("automodpack.selection.required");
			case RECOMMENDED -> VersionedText.str("automodpack.selection.recommended");
			case AUTOMATIC -> VersionedText.str("automodpack.server.groupAutomatic");
			case OPTIONAL -> "";
		};
		if (settings.description().isBlank()) return VersionedText.literal(selection);
		if (selection.isEmpty()) return VersionedText.literal(settings.description());
		return VersionedText.literal(selection + " · " + settings.description());
	}

	private static String warning(Group group) {
		if (group.missingFolder) return "automodpack.server.groupMissing";
		if (!group.published) return "automodpack.server.groupUnpublished";
		return group.files == 0 ? "automodpack.server.groupEmpty" : null;
	}

	// ------------------------------------------------------------------ talking to the server

	private void load() {
		server.ask(ServerScreen.request(Action.GROUPS), reply -> {
			endBusy();
			if (reply.groups != null) {
				manifest = reply.groupManifest();
				newFolders = reply.newFolders;
				groups = new LinkedHashMap<>();
				for (Group group : reply.groups) groups.put(group.id, group);
			} else {
				outcome = ServerScreen.describe(reply, null);
			}
			if (ScreenImpl.currentScreen() == this) rebuild();
		});
	}

	/** Adds one folder as a group, or every new folder for null. */
	private void importFolders(String folder) {
		if (isBusy()) return;
		beginBusy();
		outcome = null;
		Request request = ServerScreen.request(Action.IMPORT);
		request.group = folder;
		server.ask(request, reply -> {
			outcome = imported(reply);
			load();
		});
		rebuild();
	}

	private static MutableComponent imported(Reply reply) {
		if (reply.imported == null) return ServerScreen.describe(reply, null);
		MutableComponent line = reply.imported.isEmpty()
				? VersionedText.text("automodpack.server.importNothing").withStyle(ChatFormatting.YELLOW)
				: VersionedText.text("automodpack.server.imported", String.join(", ", reply.imported))
						.withStyle(ChatFormatting.GREEN);
		return reply.detail == null ? line : line.append(" " + reply.detail);
	}

	/** Opens one group, or every file of the pack for null. */
	private void open(String groupId) {
		if (isBusy()) return;
		beginBusy();
		outcome = null;
		Request request = ServerScreen.request(Action.GROUP);
		request.group = groupId;
		server.ask(request, reply -> {
			endBusy();
			if (ScreenImpl.currentScreen() != this) return;
			if (reply.group != null) ScreenImpl.setScreen(browser(groupId, reply.group));
			else outcome = ServerScreen.describe(reply, null);
		});
	}

	private ChangeBrowserScreen browser(String groupId, GroupDetail detail) {
		String heading = groupId == null ? VersionedText.str("automodpack.browser.view.allFiles")
				: manifest.displayName(groupId);
		String about = groupId == null ? "automodpack.history.allFilesDescription"
				: "automodpack.browser.groupDescription";
		String warning = groupId == null ? null : warning(groups.get(groupId));
		return new ChangeBrowserScreen(
				this, VersionedText.literal(heading),
				ServerPublishScreen.filesDescription(warning == null ? about : warning, detail.hiddenFiles),
				detail.files, detail.groupNames, null, groupId == null ? "" : settings(groupId, detail), 0, "")
				.withoutLocalLookups();
	}

	/** What server.toml says about one group, as Markdown. */
	private String settings(String groupId, GroupDetail detail) {
		String selection = switch (manifest.groups().get(groupId).selection()) {
			case REQUIRED -> "required";
			case RECOMMENDED -> "recommended";
			case OPTIONAL -> "optional";
			case AUTOMATIC -> "automatic";
		};
		List<String> lines = new ArrayList<>();
		lines.add(VersionedText.str("automodpack.server.group." + selection));
		lines.addAll(GroupCards.facts(manifest, groupId));
		GroupRules rules = detail.rules;
		if (rules != null) {
			lines.add("");
			lines.add(
					VersionedText.str(
							rules.leavesOutServerMods ? "automodpack.server.group.serverModsLeftOut"
									: "automodpack.server.group.serverModsIncluded"));
			lines.add(VersionedText.str("automodpack.server.group.fromServer", patterns(rules.fromServer)));
			lines.add(VersionedText.str("automodpack.server.group.exclude", patterns(rules.exclude)));
			lines.add(VersionedText.str("automodpack.server.group.editable", patterns(rules.editable)));
			lines.add(VersionedText.str("automodpack.server.group.merge", patterns(rules.merge)));
			lines.add("");
			lines.add(
					VersionedText.str("automodpack.server.group.changeIn", "`[groups." + groupId + "]` / `[modpack]`"));
		} else if (detail.undeclared) {
			lines.add("");
			lines.add(VersionedText.str("automodpack.server.group.undeclared"));
		}
		return String.join("\n", lines);
	}

	/** As code, because an asterisk means something else in Markdown. */
	private static String patterns(Set<String> patterns) {
		if (patterns.isEmpty()) return VersionedText.str("automodpack.ui.none");
		return patterns.stream().sorted().map(pattern -> "`" + pattern + "`").collect(Collectors.joining(", "));
	}

	// ------------------------------------------------------------------ frame

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawStatusHeader(matrices, VersionedText.text("automodpack.server.groupsDescription"), outcome, mouseX, mouseY);
		if (groups != null) {
			int files = groups.values().stream().mapToInt(group -> group.files).sum();
			long bytes = groups.values().stream().mapToLong(group -> group.bytes).sum();
			MutableComponent total = UiFormat.plural(files, "automodpack.browser.summary", UiFormat.formatSize(bytes));
			drawOutcome(matrices, total.withStyle(ChatFormatting.GRAY), GroupCards.SUMMARY_Y, mouseX, mouseY);
		}
	}
}
