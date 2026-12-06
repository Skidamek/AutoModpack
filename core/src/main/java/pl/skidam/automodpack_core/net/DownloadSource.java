package pl.skidam.automodpack_core.net;

public record DownloadSource(String url, Provider provider) {
	public enum Provider {
		MODRINTH, CURSEFORGE
	}
}
