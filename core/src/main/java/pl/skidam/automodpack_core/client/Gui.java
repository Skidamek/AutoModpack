package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.storage.StoragePaths.GUI_LOG_FILE;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.Toolkit;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Semaphore;

import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextPane;
import javax.swing.ScrollPaneConstants;
import javax.swing.plaf.ColorUIResource;
import javax.swing.text.AbstractDocument;
import javax.swing.text.Element;
import javax.swing.text.LabelView;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import javax.swing.text.StyledEditorKit;
import javax.swing.text.View;
import javax.swing.text.ViewFactory;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LoggerContext;

import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.utils.PlatformUtils;

public class Gui {
	private static final Logger LOGGER = LogManager.getLogger(Gui.class);

	private RestartWindowText text;

	/** Spawns the restart window in its own JVM and returns immediately; falls back to this JVM only when spawning fails. */
	public void open(RestartWindowText text) {
		this.text = Objects.requireNonNull(text, "text");
		try {
			openForked();
		} catch (Exception e) {
			LOGGER.error("Could not open the restart window in a separate process", e);
			if (GraphicsEnvironment.isHeadless() || !hasAwtSupport()) {
				LOGGER.error("AWT is unavailable; cannot show the restart window");
				LOGGER.info("Please restart the game to apply updates!");
				return;
			}
			try {
				window();
			} catch (Exception fallbackFailure) {
				LOGGER.error("Could not show the restart window", fallbackFailure);
				LOGGER.info("Please restart the game to apply updates!");
			}
		}
	}

	private void window() {
		Semaphore windowSemaphore = new Semaphore(0, true);
		JFrame frame = new JFrame();
		frame.setUndecorated(true);
		frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
		frame.setResizable(false);
		Dimension dim = Toolkit.getDefaultToolkit().getScreenSize();
		frame.setContentPane(layout(text, dim, () -> {
			frame.dispose();
			windowSemaphore.release();
		}));
		frame.pack();
		frame.setLocation(dim.width / 2 - frame.getSize().width / 2, dim.height / 2 - frame.getSize().height / 2);
		frame.addWindowListener(new WindowAdapter() {
			@Override
			public void windowClosing(WindowEvent e) {
				windowSemaphore.release();
			}
		});

		BufferedImage icon = null;
		try {
			InputStream inputStream = Gui.class.getClassLoader().getResourceAsStream("icon.png");
			if (inputStream != null) {
				icon = ImageIO.read(inputStream);
				inputStream.close();
			}
		} catch (IOException e) {
			LOGGER.warn("Could not load the restart window icon", e);
		}

		frame.setTitle(text.title());
		frame.setIconImage(icon);
		frame.setAlwaysOnTop(true);
		frame.setVisible(true);

		try {
			windowSemaphore.acquire();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			LOGGER.error("Restart window interrupted", e);
		}
	}

	/** The window's content, kept separate from the frame so its bounds can be measured without opening a window. */
	static JPanel layout(RestartWindowText text, Dimension screen, Runnable confirm) {
		JPanel content = new JPanel(null);
		content.setBackground(new ColorUIResource(22, 27, 34));

		JTextPane heading = wrappingText(text.heading(), new Font("Segoe UI", Font.PLAIN, 24), Color.green);
		int headingHeight = Math.max(32, heightAt(heading, 360));
		heading.setBounds(20, 12, 360, headingHeight);

		JTextPane body = wrappingText(text.message(), new Font("Segoe UI", Font.PLAIN, 14), Color.white);
		int textTop = 12 + headingHeight + 8;
		int textWidth = 380;
		int textHeight = heightAt(body, textWidth);
		int height = Math.max(200, Math.min(textTop + textHeight + 54, screen.height - 40));
		int paneHeight = Math.max(1, height - textTop - 54);
		boolean scrolls = textHeight > paneHeight;

		JScrollPane textScroll = new JScrollPane(body);
		textScroll.setBorder(null);
		textScroll.setOpaque(false);
		textScroll.getViewport().setOpaque(false);
		textScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
		textScroll.setVerticalScrollBarPolicy(
				scrolls ? ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS : ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER);
		textScroll.setBounds(10, textTop, textWidth, paneHeight);

		JButton OKButton = new JButton(text.confirm());
		OKButton.setBackground(new Color(0, 153, 51));
		OKButton.setForeground(Color.white);
		OKButton.setFont(new Font("Segoe UI", Font.BOLD, 14));
		OKButton.setFocusPainted(false);
		int buttonWidth = Math.max(70, OKButton.getPreferredSize().width + 16);
		OKButton.setBounds((400 - buttonWidth) / 2, height - 42, buttonWidth, 28);
		OKButton.addActionListener(e -> confirm.run());

		content.add(textScroll);
		content.add(OKButton);
		content.add(heading);
		content.setPreferredSize(new Dimension(400, height));
		return content;
	}

	private void openForked() throws IOException {
		Path log = GameDirectory.current().resolve(GUI_LOG_FILE).toAbsolutePath().normalize();
		DetachedProcesses.start(
				Gui.class, List.of("-Xmx100M"),
				List.of(
						"--AM.title=" + encode(text.title()), "--AM.heading=" + encode(text.heading()),
						"--AM.confirm=" + encode(text.confirm()), "--AM.message=" + encode(text.message())),
				GameDirectory.current(), log, guiClasspath());
	}

	private static List<Path> guiClasspath() throws IOException {
		List<Path> classpath = new ArrayList<>();
		classpath.add(RuntimeJar.current());
		classpath.add(RuntimeJar.dependency(LogManager.class));
		classpath.add(RuntimeJar.dependency(LoggerContext.class));
		return classpath;
	}

	/** The forked window: the parent resolved every string, so a missing argument is a caller bug, not a fallback. */
	public static void main(String[] args) throws Exception {
		DetachedProcesses.ignoreHangup();
		if (GraphicsEnvironment.isHeadless()) {
			LOGGER.info("Please restart the game to apply updates!");
			System.exit(0);
		}
		Gui gui = new Gui();
		gui.text = new RestartWindowText(
				argument(args, "--AM.title="), argument(args, "--AM.heading="), argument(args, "--AM.confirm="),
				argument(args, "--AM.message="));
		gui.window();
		System.exit(0);
	}

	/** Windows rebuilds a child's arguments from one command line without escaping quotes, so text that may hold error messages and paths travels encoded. */
	private static String encode(String value) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
	}

	private static String argument(String[] args, String prefix) throws IOException {
		for (String arg : args) {
			if (arg.startsWith(prefix)) {
				return new String(
						Base64.getUrlDecoder().decode(arg.substring(prefix.length())), StandardCharsets.UTF_8);
			}
		}
		throw new IOException("The restart window was spawned without " + prefix);
	}

	/** A plain-text pane breaks an over-long token at any character, which an HTML label cannot do. */
	private static JTextPane wrappingText(String value, Font font, Color color) {
		JTextPane pane = new JTextPane();
		pane.setEditorKit(new CharacterWrapKit());
		pane.setEditable(false);
		pane.setFocusable(false);
		pane.setOpaque(false);
		pane.setBorder(null);
		pane.setFont(font);
		pane.setForeground(color);
		pane.setText(value == null ? "" : value);
		StyledDocument document = pane.getStyledDocument();
		SimpleAttributeSet centered = new SimpleAttributeSet();
		StyleConstants.setAlignment(centered, StyleConstants.ALIGN_CENTER);
		document.setParagraphAttributes(0, document.getLength(), centered, false);
		return pane;
	}

	/** Swing breaks a line only at whitespace unless a text run reports no minimum width, which lets a long path wrap anywhere. */
	private static final class CharacterWrapKit extends StyledEditorKit {
		@Override
		public ViewFactory getViewFactory() {
			ViewFactory styled = super.getViewFactory();
			return element -> createView(styled, element);
		}

		private static View createView(ViewFactory styled, Element element) {
			if (AbstractDocument.ContentElementName.equals(element.getName())) {
				return new LabelView(element) {
					@Override
					public float getMinimumSpan(int axis) {
						return axis == View.X_AXIS ? 0 : super.getMinimumSpan(axis);
					}
				};
			}
			return styled.create(element);
		}
	}

	private static int heightAt(JTextPane pane, int width) {
		View root = pane.getUI().getRootView(pane);
		root.setSize(width, Integer.MAX_VALUE);
		int height = (int) Math.ceil(root.getPreferredSpan(View.Y_AXIS));
		pane.setPreferredSize(new Dimension(width, height));
		return height;
	}

	private static boolean hasAwtSupport() {
		if (PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.MACOS) {
			// check for JAVA_STARTED_ON_FIRST_THREAD_<pid> which is set if -XstartOnFirstThread is used
			// -XstartOnFirstThread is incompatible with AWT (force enables embedded mode)
			for (String key : System.getenv().keySet()) {
				if (key.startsWith("JAVA_STARTED_ON_FIRST_THREAD_")) return false;
			}
		}

		return true;
	}
}
