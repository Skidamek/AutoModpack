package pl.skidam.automodpack.init;

import pl.skidam.automodpack_core.loader.VersionRules;

/*? if fabric {*/
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.version.VersionPredicate;
/*?} else {*/
/*import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.apache.maven.artifact.versioning.InvalidVersionSpecificationException;
import org.apache.maven.artifact.versioning.VersionRange;

import pl.skidam.automodpack_core.env.Environment;
*//*?}*/

/** Reads versions and ranges with the classes of the loader this process runs on. */
final class RunningLoaderVersions implements VersionRules {
	/*? if fabric {*/
	@Override
	public boolean satisfies(String modId, String version, String range) {
		try {
			return VersionPredicate.parse(range).test(Version.parse(version));
		} catch (VersionParsingException e) {
			throw new IllegalArgumentException(e.getMessage(), e);
		}
	}
	/*?} else {*/
	/*/^* FML gives a jar without an Implementation-Version this version, and lets it pass every range. ^/
	private static final String NO_JAR_VERSION = "0.0NONE";

	@Override
	public boolean satisfies(String modId, String version, String range) {
		if (version.equals(NO_JAR_VERSION)) return true;
		try {
			VersionRange wanted = VersionRange.createFromVersionSpec(range);
			if (wanted.containsVersion(new DefaultArtifactVersion(version))) return true;
			String neighbour = neighbour(Environment.current().mcVersion() + " " + modId);
			return neighbour != null && wanted.containsVersion(new DefaultArtifactVersion(neighbour));
		} catch (InvalidVersionSpecificationException e) {
			throw new IllegalArgumentException(e.getMessage(), e);
		}
	}

	/^* The older version FML's own VersionSupportMatrix also accepts for the game and for itself. ^/
	private static String neighbour(String gameAndMod) {
		return switch (gameAndMod) {
			case "1.19.2 minecraft" -> "1.19.1";
			case "1.19.2 forge" -> "42.0.9";
			case "1.20.1 forge" -> "47.1.79";
			case "1.21.1 minecraft" -> "1.21";
			case "1.21.1 neoforge" -> "21.0.166";
			case "1.21.8 minecraft" -> "1.21.7";
			case "1.21.8 neoforge" -> "21.7.26-beta";
			default -> null;
		};
	}
	*//*?}*/
}
