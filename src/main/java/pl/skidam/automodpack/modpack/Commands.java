package pl.skidam.automodpack.modpack;

import java.util.function.Predicate;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
/*? if >= 1.21.11 {*/
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
/*?}*/
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.util.Util;

import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack_core.modpack.host.HostCommands;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

/** The Brigadier tree, the quoted-argument rule, and forwarding to {@link HostCommands}. */
public class Commands {
	private static final Predicate<CommandSourceStack> OPERATOR =
	/*? if >= 1.21.11 {*/
	source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(3)));
	/*?} else {*/
	/*source -> source.hasPermission(3);
	*//*?}*/

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		var generateIfContentNode = literal("if-content")
				.then(argument("content-token", StringArgumentType.word())
						.executes(context -> host(context).generateIfContent(arg(context, "content-token"), null))
						.then(literal("notes")
								.then(argument("notes", StringArgumentType.greedyString())
										.executes(context -> host(context).generateIfContent(arg(context, "content-token"), arg(context, "notes"))))));
		var generateRevertNode = literal("revert")
				.then(argument("seq", StringArgumentType.word())
						.executes(context -> host(context).previewRevert(arg(context, "seq")))
						.then(literal("confirm")
								.executes(context -> host(context).revert(arg(context, "seq"), null))
								.then(literal("notes")
										.then(argument("notes", StringArgumentType.greedyString())
												.executes(context -> host(context).revert(arg(context, "seq"), arg(context, "notes")))))));
		var generateStorageNode = literal("storage")
				.executes(context -> host(context).storage())
				.then(literal("collect")
						.then(literal("confirm").executes(context -> host(context).storageCollect())));
		var generateNode = literal("generate")
				.requires(OPERATOR)
				.executes(context -> host(context).generate(null))
				.then(literal("notes")
						.then(argument("notes", StringArgumentType.greedyString())
								.executes(context -> host(context).generate(arg(context, "notes")))))
				.then(literal("preview")
						.executes(context -> host(context).preview(null))
						.then(literal("notes")
								.then(argument("notes", StringArgumentType.greedyString())
										.executes(context -> host(context).preview(arg(context, "notes"))))))
				.then(generateIfContentNode)
				.then(generateRevertNode)
				.then(literal("history").executes(context -> host(context).history()))
				.then(literal("replace-notes")
						.executes(context -> host(context).replaceNotes(null))
						.then(argument("notes", StringArgumentType.greedyString())
								.executes(context -> host(context).replaceNotes(arg(context, "notes")))))
				.then(generateStorageNode)
				.then(literal("export-http")
						.then(argument("directory", StringArgumentType.greedyString())
								.executes(context -> host(context).exportHttp(arg(context, "directory"), false)))
						.then(literal("--all")
								.then(argument("directory", StringArgumentType.greedyString())
										.executes(context -> host(context).exportHttp(arg(context, "directory"), true)))));
		var automodpackNode = dispatcher.register(
				literal("automodpack")
						.executes(context -> host(context).about())
						.then(generateNode)
						.then(literal("invite")
								.requires(OPERATOR)
								.executes(context -> host(context).inviteUsage())
								.then(argument("minecraft-address", StringArgumentType.greedyString())
										.executes(context -> host(context).invite(arg(context, "minecraft-address")))))
						.then(literal("host")
								.requires(OPERATOR)
								.executes(context -> host(context).hostAbout())
								.then(literal("start").requires(OPERATOR).executes(context -> host(context).hostStart()))
								.then(literal("stop").requires(OPERATOR).executes(context -> host(context).hostStop()))
								.then(literal("restart").requires(OPERATOR).executes(context -> host(context).hostRestart()))
								.then(literal("activity").requires(OPERATOR).executes(context -> host(context).activity()))
								.then(literal("fingerprint")
										.requires(OPERATOR)
										.executes(context -> host(context).fingerprint())
										.then(literal("dns")
												.executes(context -> host(context).fingerprintDnsUsage())
												.then(argument("minecraft-hostname", StringArgumentType.word())
														.executes(context -> host(context).fingerprintDns(arg(context, "minecraft-hostname"))))))
								.then(literal("bootstrap")
										.then(literal("pin")
												.then(argument("origin", StringArgumentType.string())
														.executes(context -> host(context).bootstrapPin(arg(context, "origin"), null))
														.then(literal("name")
																.then(argument("server-name", StringArgumentType.greedyString())
																		.executes(context -> host(context).bootstrapPin(arg(context, "origin"), arg(context, "server-name")))))))
										.then(literal("install")
												.then(argument("origin", StringArgumentType.string())
														.executes(context -> host(context).bootstrapInstall(arg(context, "origin"), null))
														.then(literal("name")
																.then(argument("server-name", StringArgumentType.greedyString())
																		.executes(context -> host(context).bootstrapInstall(arg(context, "origin"), arg(context, "server-name")))))
														.then(literal("endpoint")
																.then(argument("endpoint", StringArgumentType.string())
																		.then(argument("connection-mode", StringArgumentType.word())
																				.executes(context -> host(context).bootstrapInstall(arg(context, "origin"), arg(context, "endpoint"),
																						arg(context, "connection-mode"), null))
																				.then(literal("name")
																						.then(argument("server-name", StringArgumentType.greedyString())
																								.executes(context -> host(context).bootstrapInstall(arg(context, "origin"),
																										arg(context, "endpoint"), arg(context, "connection-mode"), arg(context, "server-name")))))))))))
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
										.then(argument("folder", StringArgumentType.word())
												.executes(context -> host(context).groupsImport(arg(context, "folder")))))
								.then(argument("group-id", StringArgumentType.word())
										.executes(context -> host(context).groupDetail(arg(context, "group-id")))))));

		dispatcher.register(
				literal("amp")
						.executes(context -> host(context).about())
						.redirect(automodpackNode));
	}

	private static HostCommands host(CommandContext<CommandSourceStack> context) {
		return new HostCommands(new BrigadierReplySink(context), Common::syncClientHostRole, Commands::commandArgument, CommandHostServices.INSTANCE,
				Util.backgroundExecutor());
	}

	private static String arg(CommandContext<CommandSourceStack> context, String name) {
		return StringArgumentType.getString(context, name);
	}

	private static String commandArgument(String value) {
		for (int i = 0; i < value.length(); i++)
			if (!StringReader.isAllowedInUnquotedString(value.charAt(i))) return '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
		return value;
	}
}
