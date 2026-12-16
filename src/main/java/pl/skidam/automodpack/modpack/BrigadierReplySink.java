package pl.skidam.automodpack.modpack;

import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mojang.brigadier.context.CommandContext;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.host.ReplySink;

/** Renders semantic host-command replies as Minecraft components on the server thread. */
final class BrigadierReplySink implements ReplySink {
	private static final Logger LOGGER = LogManager.getLogger(BrigadierReplySink.class);

	private final CommandContext<CommandSourceStack> context;

	BrigadierReplySink(CommandContext<CommandSourceStack> context) {
		this.context = context;
	}

	@Override
	public void send(List<Segment> message, boolean broadcast) {
		sendOnServerThread(context, () -> {
			MutableComponent rendered = render(message);
			/*? if >=1.20 {*/
			context.getSource().sendSuccess(() -> rendered, broadcast);
			/*?} else {*/
			/*context.getSource().sendSuccess(rendered, broadcast);
			*//*?}*/
		});
	}

	private static MutableComponent render(List<Segment> message) {
		if (message.isEmpty()) return VersionedText.literal("");
		MutableComponent rendered = component(message.get(0));
		for (int i = 1; i < message.size(); i++) rendered.append(component(message.get(i)));
		return rendered;
	}

	private static MutableComponent component(Segment segment) {
		MutableComponent component = segment.copyValue() != null ? copyable(segment.text(), segment.copyValue()) : VersionedText.literal(segment.text());
		if (segment.tone() != Tone.PLAIN) component = component.withStyle(color(segment.tone()));
		if (segment.hover() != null) component = hover(component, segment.hover());
		return component;
	}

	private static ChatFormatting color(Tone tone) {
		return switch (tone) {
			case GREEN -> ChatFormatting.GREEN;
			case YELLOW -> ChatFormatting.YELLOW;
			case RED -> ChatFormatting.RED;
			case WHITE -> ChatFormatting.WHITE;
			case GRAY -> ChatFormatting.GRAY;
			case PLAIN -> ChatFormatting.WHITE;
		};
	}

	/** Shows {@code display}, click-copies {@code value}. */
	private static MutableComponent copyable(String display, String value) {
		return VersionedText.literal(display).withStyle(style -> style
				/*? if >=1.21.5 {*/
				.withHoverEvent(new HoverEvent.ShowText(VersionedText.translatable("chat.copy.click")))
				.withClickEvent(new ClickEvent.CopyToClipboard(value)));
				/*?} else {*/
				/*.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, VersionedText.translatable("chat.copy.click")))
				.withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, value)));
		*//*?}*/
	}

	/** Shows {@code component}, hover-shows the multi-line {@code text}. */
	private static MutableComponent hover(MutableComponent component, String text) {
		return component.withStyle(style -> style
				/*? if >=1.21.5 {*/
				.withHoverEvent(new HoverEvent.ShowText(VersionedText.literal(text))));
				/*?} else {*/
				/*.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, VersionedText.literal(text))));
				*//*?}*/
	}

	/** Command feedback belongs on the server thread; broadcasting from a worker races the player list. */
	private static void sendOnServerThread(CommandContext<CommandSourceStack> context, Runnable feedback) {
		Runnable safeFeedback = () -> {
			try {
				feedback.run();
			} catch (Exception e) {
				LOGGER.error("Failed to send AutoModpack command feedback", e);
			}
		};
		var server = context.getSource().getServer();
		if (server.isSameThread()) {
			safeFeedback.run();
			return;
		}
		try {
			server.execute(safeFeedback);
		} catch (Exception e) {
			LOGGER.error("Failed to schedule AutoModpack command feedback", e);
		}
	}
}
