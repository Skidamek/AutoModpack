package pl.skidam.automodpack.client.ui.screen;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack_core.client.InstalledPacks;

/** How the pack manager shows what an installed pack is doing: a badge, the card's accent, the name's color and its server. */
record PackStatus(MutableComponent badge, int accent, ChatFormatting nameColor, String origin) {
	static PackStatus of(InstalledPacks.Pack pack, boolean trusted) {
		String key = "badgeInactive";
		int accent = ListChrome.ACCENT_INACTIVE;
		ChatFormatting color = ChatFormatting.GRAY;
		if (pack.active() && !pack.detached()) {
			key = "badgeActive";
			accent = ListChrome.ACCENT_ACTIVE;
			color = ChatFormatting.GREEN;
		} else if (pack.active() || pack.pending()) {
			key = pack.active() ? "badgeSyncOff" : "badgePending";
			accent = pack.active() ? ListChrome.ACCENT_ATTENTION : ListChrome.ACCENT_PENDING;
			color = ChatFormatting.YELLOW;
		}
		MutableComponent badge = VersionedText.text("automodpack.packManager." + key).withStyle(color);
		if (trusted) {
			badge.append(
					VersionedText.literal(" · " + VersionedText.str("automodpack.packManager.badgeTrusted"))
							.withStyle(ChatFormatting.YELLOW));
		}
		String origin = pack.connectionAvailable() && pack.connectionOrigin() != null ? pack.connectionOrigin() : "";
		return new PackStatus(
				badge, accent, color == ChatFormatting.GRAY ? ChatFormatting.WHITE : color,
				origin.isBlank() ? "" : origin);
	}
}
