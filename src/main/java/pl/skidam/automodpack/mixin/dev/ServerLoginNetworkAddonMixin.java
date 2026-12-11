package pl.skidam.automodpack.mixin.dev;

import org.spongepowered.asm.mixin.Mixin;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;

import pl.skidam.automodpack.networking.LoginChannel;
import pl.skidam.automodpack.networking.server.ServerLoginNetworkAddon;

/**
 * Lets an autotest server stand in for a future AutoModpack release: {@code -Dautomodpack.autotest.wireContract=N} and
 * {@code -Dautomodpack.autotest.amVersion=X} rewrite the frozen header fields of the CONNECT query. No release build has a newer contract to test against.
 */
@Mixin(value = ServerLoginNetworkAddon.class, remap = false)
public class ServerLoginNetworkAddonMixin {
	@WrapMethod(method = "sendQuery", remap = false)
	private void impersonateFutureServer(LoginChannel channel, FriendlyByteBuf buf, Operation<Void> original) {
		String contract = System.getProperty("automodpack.autotest.wireContract");
		if (contract == null || channel != LoginChannel.CONNECT) {
			original.call(channel, buf);
			return;
		}
		JsonObject json = JsonParser.parseString(buf.readUtf(Short.MAX_VALUE)).getAsJsonObject();
		json.addProperty("contract", Integer.parseInt(contract));
		String amVersion = System.getProperty("automodpack.autotest.amVersion");
		if (amVersion != null) json.addProperty("version", amVersion);
		FriendlyByteBuf rewritten = new FriendlyByteBuf(Unpooled.buffer());
		rewritten.writeUtf(json.toString(), Short.MAX_VALUE);
		original.call(channel, rewritten);
	}
}
