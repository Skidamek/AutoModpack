package pl.skidam.automodpack.mixin.core;

import java.util.function.BooleanSupplier;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import net.minecraft.server.MinecraftServer;

import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack.modpack.GameHelpers;

@Mixin(MinecraftServer.class)
public class MinecraftServerMixin {

	@WrapOperation(method = "runServer", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;initServer()Z"))
	private boolean afterSetupServer(MinecraftServer server, Operation<Boolean> original) {
		boolean initialized = original.call(server);
		Common.server = server;
		Common.afterSetupServer();
		GameHelpers.publishPlayerAccessSnapshot(server);
		return initialized;
	}

	@WrapMethod(method = "tickServer")
	private void publishPlayerAccessSnapshot(BooleanSupplier shouldKeepTicking, Operation<Void> original) {
		original.call(shouldKeepTicking);
		GameHelpers.tickPlayerAccessSnapshot((MinecraftServer) (Object) this);
	}

	@WrapMethod(method = "stopServer")
	private void beforeShutdownServer(Operation<Void> original) {
		GameHelpers.markPlayerAccessUnavailable();
		Common.beforeShutdownServer();
		original.call();
	}
}
