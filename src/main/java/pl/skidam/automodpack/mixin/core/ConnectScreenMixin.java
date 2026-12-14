package pl.skidam.automodpack.mixin.core;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.Connection;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import pl.skidam.automodpack.networking.ModPackets;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.client.CertificateTrustStore;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;

/*? if >= 1.20.5 {*/
import net.minecraft.client.multiplayer.TransferState;
/*?}*/

@Mixin(ConnectScreen.class)
public abstract class ConnectScreenMixin {
	@Shadow
	@Nullable
	private Connection connection;
	@Unique
	private boolean automodpack$handledDisconnect;
	/*? if >= 1.20.5 {*/
	@WrapMethod(method = "startConnecting")
	private static void onStartConnecting(Screen parent, Minecraft client, ServerAddress address, ServerData info, boolean quickPlay, TransferState transferState,
			Operation<Void> original) {
		if (transferState != null) {
			// A transfer target is its own origin: its own saved trust, never the pin of the server list entry it left.
			var target = AddressHelpers.format(address.getHost(), address.getPort());
			var targetTrust = CertificateTrustStore.get(target);
			ModPackets.setConnectionAttempt(new ModPackets.ConnectionAttempt(target, targetTrust == null ? null : targetTrust.fingerprint,
					CertificateTrustStore.getSigningFingerprint(target)));
			original.call(parent, client, address, info, quickPlay, transferState);
			return;
		}
	/*?} else if > 1.19.3 {*/
	/*@WrapMethod(method = "startConnecting")
	private static void onStartConnecting(Screen parent, Minecraft client, ServerAddress address, ServerData info, boolean quickPlay, Operation<Void> original) {
	*//*?} else {*/
	/*@WrapMethod(method = "startConnecting")
	private static void onStartConnecting(Screen parent, Minecraft client, ServerAddress address, ServerData info, Operation<Void> original) {
	*//*?}*/
		ServerAddressPin.Parsed parsed = ServerAddressPin.parse(info.ip);
		info.ip = parsed.address();
		if (parsed.isMalformed()) {
			// The connect screen belongs to the vanilla join flow; it cannot host a failure return.
			ScreenManager.failure(FailureRequest.of(new IllegalArgumentException(parsed.error()), "automodpack.pin.invalid", FailureCategory.SECURITY,
					FailureDestination.MULTIPLAYER, null));
			return;
		}

		var originAddress = AddressHelpers.format(address.getHost(), address.getPort());
		var savedTrust = CertificateTrustStore.get(originAddress);
		// A pin from the address pins this session only; trust is imported solely by adding the server (or accepting a cert by hand).
		String expectedFingerprint;
		String expectedSigningFingerprint;
		if (parsed.hasPin()) {
			expectedFingerprint = parsed.fingerprint();
			expectedSigningFingerprint = parsed.signingFingerprint();
		} else {
			expectedFingerprint = savedTrust == null ? null : savedTrust.fingerprint;
			expectedSigningFingerprint = CertificateTrustStore.getSigningFingerprint(originAddress);
		}
		ModPackets.setConnectionAttempt(new ModPackets.ConnectionAttempt(originAddress, expectedFingerprint, expectedSigningFingerprint));
	/*? if >= 1.20.5 {*/
		original.call(parent, client, address, info, quickPlay, transferState);
	/*?} else if >1.19.3 {*/
		/*original.call(parent, client, address, info, quickPlay);
	*//*?} else {*/
		/*original.call(parent, client, address, info);
	*//*?}*/
	}

	@WrapMethod(method = "tick")
	private void automodpack$stopTickingDisconnectedLogin(Operation<Void> original) {
		if (this.connection != null && !this.connection.isConnected()) {
			if (this.automodpack$handledDisconnect) return;
			this.automodpack$handledDisconnect = true;
		} else {
			this.automodpack$handledDisconnect = false;
		}
		original.call();
	}
}
