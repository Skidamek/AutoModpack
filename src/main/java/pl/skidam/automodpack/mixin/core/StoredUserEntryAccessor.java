package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import net.minecraft.server.players.StoredUserEntry;

@Mixin(StoredUserEntry.class)
public interface StoredUserEntryAccessor {
	@Accessor("user")
	Object automodpack$getUser();

	@Invoker("hasExpired")
	boolean automodpack$hasExpired();
}
