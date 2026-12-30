package pl.skidam.automodpack.modpack;

import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.function.ToIntBiFunction;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.context.CommandContext;
/*? if >= 26.4 {*/
import net.minecraft.commands.CommandPermissionLevels;
/*?} elif >= 1.21.11 {*/
/*import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
*//*?}*/
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;

import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack.networking.server.ServerLiveSync;
import pl.skidam.automodpack.networking.server.ServerScreens;
import pl.skidam.automodpack_core.host.HostCommands;
import pl.skidam.automodpack_core.host.ReplySink;

import static net.minecraft.commands.Commands.argument;
/*? if >= 26.4 {*/
import static net.minecraft.commands.Commands.hasPermission;
/*?}*/
import static net.minecraft.commands.Commands.literal;

/** The Brigadier tree, the quoted-argument rule, and forwarding to {@link HostCommands}. */
public class Commands {
	private static final Predicate<CommandSourceStack> OPERATOR =
	/*? if >= 26.4 {*/
	hasPermission(CommandPermissionLevels.LEVEL_ADMINS);
	/*?} elif >= 1.21.11 {*/
	/*source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3)));
	*//*?} else {*/
	/*source -> source.hasPermission(3);
	*//*?}*/

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		var generateIfContentNode = literal("if-content")
				.then(publishTail(argument("guard-token", StringArgument.word()), (context, notes, notice) -> host(context)
						.generateIfContent(arg(context, "guard-token"), notes, notice)));
		var generateRevertNode = literal("revert")
				.then(value("seq", StringArgument.word(), HostCommands::previewRevert)
						.then(publishTail(literal("confirm"), (context, notes, notice) -> host(context)
								.revert(arg(context, "seq"), notes, notice))));
		var generateStorageNode = literal("storage")
				.executes(context -> host(context).storage())
				.then(literal("collect")
						.executes(context -> host(context).storageCollect("1", false))
						.then(literal("confirm").executes(context -> host(context).storageCollect("1", true)))
						.then(argument("keep", StringArgument.word())
								.executes(context -> host(context).storageCollect(arg(context, "keep"), false))
								.then(literal("confirm")
										.executes(context -> host(context).storageCollect(arg(context, "keep"), true)))));
		var generateNode = publishTail(literal("generate").requires(OPERATOR), (context, notes, notice) -> host(context)
				.generate(notes, notice))
				.then(literal("preview")
						.executes(context -> host(context).preview(null))
						.then(literal("notes")
								.then(value("notes", StringArgument.greedyString(), HostCommands::preview))))
				.then(generateIfContentNode)
				.then(generateRevertNode)
				.then(literal("history").executes(context -> host(context).history()))
				.then(literal("replace-notes")
						.executes(context -> host(context).replaceNotes(null))
						.then(value("notes", StringArgument.greedyString(), HostCommands::replaceNotes)))
				.then(generateStorageNode)
				.then(literal("export-http")
						.then(value("directory", StringArgument.greedyString(), (host, directory) -> host.exportHttp(directory, false)))
						.then(literal("documents")
								.then(argument("documents-path", StringArgument.string())
										.then(argument("directory", StringArgument.greedyString())
												.executes(context -> host(context).exportHttp(arg(context, "directory"), arg(context, "documents-path"), false)))))
						.then(literal("all")
								.then(value("directory", StringArgument.greedyString(), (host, directory) -> host.exportHttp(directory, true)))
								.then(literal("documents")
										.then(argument("documents-path", StringArgument.string())
												.then(argument("directory", StringArgument.greedyString())
														.executes(context -> host(context).exportHttp(arg(context, "directory"), arg(context, "documents-path"), true)))))))
				.then(literal("export-packs")
						.executes(context -> host(context).exportPacks(false))
						.then(literal("all").executes(context -> host(context).exportPacks(true))));
		var registeredGenerate = generateNode.build();
		var genAliasNode = literal("gen")
				.requires(OPERATOR)
				.executes(context -> host(context).generate(null, HostCommands.Notice.ONLINE))
				.redirect(registeredGenerate);
		var automodpackNode = dispatcher.register(
				literal("automodpack")
						.executes(Commands::openScreen)
						.then(registeredGenerate)
						.then(genAliasNode)
						.then(literal("update").executes(Commands::playerUpdate))
						.then(literal("invite")
								.requires(OPERATOR)
								.executes(context -> host(context).inviteUsage())
								.then(value("minecraft-address", StringArgument.greedyString(), HostCommands::invite)))
						.then(literal("host")
								.requires(OPERATOR)
								.executes(context -> host(context).hostAbout())
								.then(literal("start").requires(OPERATOR).executes(context -> host(context).hostStart()))
								.then(literal("stop").requires(OPERATOR).executes(context -> host(context).hostStop()))
								.then(literal("restart").requires(OPERATOR).executes(context -> host(context).hostRestart()))
								.then(literal("activity").requires(OPERATOR).executes(context -> host(context).activity()))
								.then(fingerprintNode("fingerprint"))
								.then(fingerprintNode("fp"))
								.then(literal("bootstrap")
										.then(literal("pin")
												.then(argument("origin", StringArgument.string())
														.executes(context -> host(context).bootstrapPin(arg(context, "origin"), null))
														.then(literal("name")
																.then(argument("server-name", StringArgument.greedyString())
																		.executes(context -> host(context).bootstrapPin(arg(context, "origin"), arg(context, "server-name")))))))
										.then(literal("install")
												.then(argument("origin", StringArgument.string())
														.executes(context -> host(context).bootstrapInstall(arg(context, "origin"), null))
														.then(literal("name")
																.then(argument("server-name", StringArgument.greedyString())
																		.executes(context -> host(context).bootstrapInstall(arg(context, "origin"), arg(context, "server-name")))))
														.then(literal("endpoint")
																.then(argument("endpoint", StringArgument.string())
																		.then(argument("connection-mode", StringArgument.word())
																				.executes(context -> host(context).bootstrapInstall(arg(context, "origin"), arg(context, "endpoint"),
																						arg(context, "connection-mode"), null))
																				.then(literal("name")
																						.then(argument("server-name", StringArgument.greedyString())
																								.executes(context -> host(context).bootstrapInstall(arg(context, "origin"),
																										arg(context, "endpoint"), arg(context, "connection-mode"), arg(context, "server-name"))))))))))))
						.then(literal("config")
								.requires(OPERATOR)
								.then(literal("reload")
										.requires(OPERATOR)
										.executes(context -> host(context).reload())))
						.then(literal("groups")
								.requires(OPERATOR)
								.executes(context -> host(context).groups())
								.then(literal("import")
										.executes(context -> host(context).groupsImport(null))
										.then(value("folder", StringArgument.word(), HostCommands::groupsImport)))
								.then(value("group-id", StringArgument.word(), HostCommands::groupDetail))));

		dispatcher.register(
				literal("amp")
						.executes(Commands::openScreen)
						.redirect(automodpackNode));
	}

	/** One text argument handed to a host command. */
	private static RequiredArgumentBuilder<CommandSourceStack, String> value(
			String name,
			ArgumentType<String> type,
			ToIntBiFunction<HostCommands, String> command) {
		return argument(name, type).executes(context -> command.applyAsInt(host(context), arg(context, name)));
	}

	private static LiteralArgumentBuilder<CommandSourceStack> fingerprintNode(String name) {
		return literal(name)
				.requires(OPERATOR)
				.executes(context -> host(context).fingerprint())
				.then(literal("dns")
						.executes(context -> host(context).fingerprintDnsUsage())
						.then(value("minecraft-hostname", StringArgument.word(), HostCommands::fingerprintDns)));
	}

	/** The chat line's Update button: a forced notice to this player alone, so its client takes the update stage now. */
	private static int playerUpdate(CommandContext<CommandSourceStack> context) {
		if (!(context.getSource().getEntity() instanceof ServerPlayer player)) {
			new BrigadierReplySink(context.getSource()).line("Only players can run /automodpack update.", ReplySink.Tone.YELLOW, false);
			return 0;
		}
		if (ServerLiveSync.notifyPlayers(List.of(player), ServerLiveSync.currentContentToken(), true) == 0) {
			new BrigadierReplySink(context.getSource()).line("Your game has no AutoModpack connected to this server.", ReplySink.Tone.YELLOW, false);
			return 0;
		}
		return 1;
	}

	/** A publish command's {@code [quiet|force] [notes <text>]} tail; plain publishes tell the online players. */
	@FunctionalInterface
	private interface Publish {
		int run(CommandContext<CommandSourceStack> context, String notes, HostCommands.Notice notice);
	}

	private static <T extends ArgumentBuilder<CommandSourceStack, T>> T publishTail(T node, Publish publish) {
		node.executes(context -> publish.run(context, null, HostCommands.Notice.ONLINE))
				.then(notes(publish, HostCommands.Notice.ONLINE));
		for (HostCommands.Notice notice : List.of(HostCommands.Notice.QUIET, HostCommands.Notice.FORCE)) {
			node.then(literal(notice.name().toLowerCase(Locale.ROOT))
					.executes(context -> publish.run(context, null, notice))
					.then(notes(publish, notice)));
		}
		return node;
	}

	private static LiteralArgumentBuilder<CommandSourceStack> notes(Publish publish, HostCommands.Notice notice) {
		return literal("notes").then(argument("notes", StringArgument.greedyString())
				.executes(context -> publish.run(context, arg(context, "notes"), notice)));
	}

	/** Operators, and in a singleplayer or LAN world its owner, whose host it is even with cheats off. */
	public static boolean mayManage(ServerPlayer player) {
		return OPERATOR.test(player.createCommandSourceStack()) || GameHelpers.ownsWorld(player);
	}

	/** The Server screen for a player who may manage this server with a client that has it, else the command list. */
	private static int openScreen(CommandContext<CommandSourceStack> context) {
		if (context.getSource().getEntity() instanceof ServerPlayer player && ServerScreens.open(player)) return 1;
		return host(context).about();
	}

	private static HostCommands host(CommandContext<CommandSourceStack> context) {
		return host(context.getSource(), new BrigadierReplySink(context.getSource()));
	}

	/** The host commands as {@code player} runs them from the Server screen: chat gets only what every operator gets. */
	public static HostCommands forScreen(ServerPlayer player) {
		CommandSourceStack source = player.createCommandSourceStack();
		ReplySink chat = new BrigadierReplySink(source);
		return host(source, (message, broadcast) -> {
			if (broadcast) chat.send(message, true);
		});
	}

	private static HostCommands host(CommandSourceStack source, ReplySink sink) {
		return new HostCommands(
				sink, Common::syncClientHostRole, Commands::commandArgument,
				CommandHostServices.INSTANCE, Util.backgroundExecutor(),
				(token, force) -> ServerLiveSync.onPublished(source.getServer(), token, force));
	}

	private static String arg(CommandContext<CommandSourceStack> context, String name) {
		return StringArgument.getString(context, name);
	}

	private static String commandArgument(String value) {
		for (int i = 0; i < value.length(); i++) {
			if (!StringReader.isAllowedInUnquotedString(value.charAt(i))) return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
		}
		return value;
	}
}
