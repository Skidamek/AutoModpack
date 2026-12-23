package pl.skidam.automodpack.mixin.core;

import java.net.InetSocketAddress;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ConfirmClick;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.client.OriginTrustStore;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;

/*? if >= 1.21.10 {*/
import net.minecraft.client.gui.screens.ManageServerScreen;
/*?} else {*/
/*import net.minecraft.client.gui.screens.EditServerScreen;
*//*?}*/

/*? if >= 1.21.10 {*/
@Mixin(ManageServerScreen.class)
/*?} else {*/
/*@Mixin(EditServerScreen.class)
*//*?}*/
public abstract class EditServerScreenMixin extends Screen {
	@Shadow
	private ServerData serverData;

	@Shadow
	private EditBox ipEdit;

	@Unique
	private Button automodpack$pinButton;

	@Unique
	private final ConfirmClick automodpack$pinRemoval = new ConfirmClick(
			"automodpack.pin.active", "automodpack.pin.removeConfirm", this::automodpack$labelPinButton);

	protected EditServerScreenMixin(Component title) {
		super(title);
	}

	@WrapMethod(method = "init")
	private void automodpack$addPinStatus(Operation<Void> original) {
		original.call();
		var origin = toOrigin(serverData.ip);
		var trust = OriginTrustStore.get(origin);
		if (trust == null && OriginTrustStore.getSigningFingerprint(origin) == null) return;

		automodpack$pinButton = VersionedScreen.buttonWidget(width / 2 - 100, height / 2 + 105, 200, 20,
				automodpack$pinRemoval.label(), pressed -> {
					if (!automodpack$pinRemoval.click()) return;
					OriginTrustStore.remove(origin);
					pressed.setMessage(VersionedText.text("automodpack.pin.removed"));
					pressed.active = false;
				});
		addRenderableWidget(automodpack$pinButton);
	}

	/** Once the pin is gone the button says so for good. */
	@Unique
	private void automodpack$labelPinButton() {
		if (automodpack$pinButton.active) automodpack$pinButton.setMessage(automodpack$pinRemoval.label());
	}

	@WrapMethod(method = "onAdd")
	private void automodpack$rejectMalformedPin(Operation<Void> original) {
		ServerAddressPin.Parsed parsed = ServerAddressPin.parse(ipEdit.getValue());
		if (parsed.isMalformed()) {
			ScreenManager.failure(FailureRequest.of(new IllegalArgumentException(parsed.error()), "automodpack.pin.invalid", FailureCategory.SECURITY,
					FailureDestination.CURRENT_SCREEN, null));
			return;
		}
		original.call();
	}

	@ModifyExpressionValue(method = "onAdd", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/components/EditBox;getValue()Ljava/lang/String;", ordinal = 1))
	private String automodpack$importPin(String address) {
		ServerAddressPin.Parsed parsed = ServerAddressPin.parse(address);
		if (parsed.fingerprint() != null || parsed.signingFingerprint() != null) {
			OriginTrustStore.replace(
					toOrigin(parsed.address()), parsed.fingerprint(), parsed.signingFingerprint(),
					ConnectionJsons.Reason.ADDRESS_PIN);
		}
		return parsed.address();
	}

	@Unique
	private static InetSocketAddress toOrigin(String address) {
		int metadata = address.indexOf('#');
		ServerAddress parsed = ServerAddress.parseString(metadata < 0 ? address : address.substring(0, metadata));
		return AddressHelpers.format(parsed.getHost(), parsed.getPort());
	}
}
