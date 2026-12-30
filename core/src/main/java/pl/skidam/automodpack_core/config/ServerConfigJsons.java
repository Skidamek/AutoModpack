package pl.skidam.automodpack_core.config;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

public class ServerConfigJsons {

	public static class ServerConfigFieldsV3 {
		public boolean modpackHost = true;
		public boolean generateModpackOnStart = true;
		public ModpackFields modpack = ModpackFields.withMainGroup();
		public boolean requireAutoModpack = true;
		public boolean nagUnModdedClients = true;
		public String nagMessage = "Install the AutoModpack mod to get this server's modpack!";
		public String nagClickableMessage = "Click here to get the AutoModpack!";
		public String nagClickableLink = "https://modrinth.com/mod/automodpack";
		public String bindAddress = "";
		public int bindPort = -1;
		public String advertisedEndpointHost = "";
		public int advertisedEndpointPort = -1;
		public String advertisedEndpointPath = "";
		public String advertisedDocumentsPath = "";
		public boolean disableInternalTLS = false;
		public boolean acceptProxyProtocol = false;
		public ModpackConnectionMode connectionMode = ModpackConnectionMode.HOLEPUNCH;
		public int bandwidthLimit = 0;
		public boolean fallbackDownloads = true;
		public boolean validateSecrets = true;
		public long secretLifetime = 336;
		public String exportHttpDirectory = "";
		public boolean exportHttpIncludeAll = false;
		public boolean selfUpdater = false;
		public boolean advertiseVersionsToSync = true;
		/** Keep in sync with the client's keys of the same name: both sides prune history by one rule. */
		public boolean autoPruneStorage = true;
		public int autoPruneDays = 30;
		/** Hidden: a forced update rejoins instead of using the configuration phase; documented, never written by default. */
		public boolean forceUpdateByRejoin = false;
	}

	/**
	 * Defaults for a fresh standalone host config: no game handshake exists to provision secrets, no game versions exist to advertise, and nothing is synced from the host directory unless the admin adds rules. Values land in the file once and are the
	 * admin's to change.
	 */
	public static ServerConfigFieldsV3 standalone() {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		config.validateSecrets = false;
		config.advertiseVersionsToSync = false;
		config.modpack = ModpackFields.withStandaloneMain();
		return config;
	}

	static final List<String> FACTORY_FROM_SERVER = List.of("mods/*.jar", "kubejs/**", "emotes/*");
	static final List<String> FACTORY_JUNK_EXCLUDE = List.of("**/.*", "**/.*/**", "**/*.{tmp,disabled,bak}");
	static final List<String> FACTORY_EXCLUDE = List
			.of("**/.*", "**/.*/**", "**/*.{tmp,disabled,bak}", "kubejs/server_scripts/**");
	static final List<String> FACTORY_EDITABLE = List.of("options.txt", "config/**");

	private static GroupDeclaration mainGroupDeclaration() {
		GroupDeclaration declaration = new GroupDeclaration();
		declaration.selection = GroupSelectionMode.REQUIRED;
		declaration.fromServer = new LinkedHashSet<>(FACTORY_FROM_SERVER);
		return declaration;
	}

	/**
	 * The field initializers are the single table of defaults: every read starts here and overlays only what the document declares, so an omitted key takes its documented default. Only the bootstrap writes that a
	 * fresh config needs add the {@code main} group via {@link #withMainGroup()}; a document without groups stays without groups and generation refuses it.
	 */
	public static class ModpackFields {
		public String name = "";
		public ServerSideModExclusion autoExcludeServerSideMods = ServerSideModExclusion.METADATA;
		public Set<String> exclude = new LinkedHashSet<>(FACTORY_EXCLUDE);
		public Set<String> editable = new LinkedHashSet<>(FACTORY_EDITABLE);
		public Set<String> merge = new LinkedHashSet<>();
		public Map<String, ModpackJsons.CompleteModpackContentFields.CategoryFields> categories = new LinkedHashMap<>();
		public Map<String, GroupDeclaration> groups = new LinkedHashMap<>();

		/** The fresh host bootstrap: defaults plus the {@code main} group. Never a parse default. */
		public static ModpackFields withMainGroup() {
			ModpackFields fields = new ModpackFields();
			fields.groups = new LinkedHashMap<>(Map.of("main", mainGroupDeclaration()));
			return fields;
		}

		public static ModpackFields withStandaloneMain() {
			ModpackFields fields = withMainGroup();
			fields.groups.get("main").fromServer = Set.of();
			return fields;
		}
	}

	public static class GroupDeclaration {
		public String name = "";
		public String description = "";
		public String category = "";
		public GroupSelectionMode selection = GroupSelectionMode.OPTIONAL;
		public ServerSideModExclusion autoExcludeServerSideMods;
		public Set<String> requires = Set.of();
		public Set<String> conflicts = Set.of();
		public Set<String> compatiblePlatforms = Set.of();
		public Set<String> fromServer = Set.of();
		public Set<String> exclude = Set.of();
		public Set<String> editable = Set.of();
		public Set<String> merge = Set.of();
	}
}
