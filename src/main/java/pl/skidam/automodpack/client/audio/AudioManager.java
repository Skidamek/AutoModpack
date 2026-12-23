package pl.skidam.automodpack.client.audio;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.sound.sampled.AudioFormat;

import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.system.JNI;

import net.minecraft.client.sounds.AudioStream;
/*? if <1.21.1 {*/
/*import com.mojang.blaze3d.audio.OggAudioStream;
*//*?} else {*/
import net.minecraft.client.sounds.JOrbisAudioStream;
/*?}*/

import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.sounds.SoundSource;

import pl.skidam.automodpack_core.audio.NoteBlockSynth;
import pl.skidam.automodpack_core.audio.PcmBudget;
import pl.skidam.automodpack_core.client.WaitingMusic;

/**
 * The waiting-music loop, playing the server's custom track or, when none is available, the bundled note block score
 * rendered from vanilla note block samples by {@link NoteBlockSynth}. Custom tracks are decoded with Minecraft's own
 * vorbis decoder while they play and everything plays through OpenAL on a private device and context - the same LWJGL
 * natives and driver path the game's own sound engine uses, so music works wherever the game's music does (a javax
 * sound line was the fragile link: game-bundled JVMs and PipeWire/Pulse Linux stacks left it silent). Deliberately not
 * the vanilla sound engine: playing through it needed FAPI's registry module, and a server-pushed resource pack could
 * override the sound definition or the ogg itself; the bundled score reads its instruments straight from the vanilla
 * pack for the same reason. Each play opens, feeds, and tears down its OpenAL context and device on its own daemon
 * thread because AL contexts are thread-local; the gui thread only starts and stops it, so playMusic() never stutters
 * the frame. In-game only - the decoder classes do not exist during preload.
 */
public class AudioManager {
	private static final Logger LOGGER = LogManager.getLogger(AudioManager.class);

	/** Vanilla note block resources under assets/minecraft, by instrument name. */
	private static final Map<String, String> VANILLA_INSTRUMENT_PATHS = Map.of(
			"bass", "sounds/note/bassattack.ogg",
			"harp", "sounds/note/harp2.ogg",
			"pling", "sounds/note/pling.ogg",
			"bell", "sounds/note/bell.ogg",
			"didgeridoo", "sounds/note/didgeridoo.ogg",
			"bit", "sounds/note/bit.ogg",
			"hat", "sounds/note/hat.ogg",
			"snare", "sounds/note/snare.ogg");
	/** The old sound-engine instance played at a fixed 0.25 gain; the slider scaling keeps that ceiling. */
	private static final float GAIN_SCALE = 0.25f;
	/** The decoded-PCM chunk one AL buffer carries; the bundled 32kHz stereo s16 output is 128000 bytes/s, so one chunk is about 0.5s of audio. */
	private static final int WRITE_CHUNK = 1 << 16;
	/** Buffers kept queued ahead of the source; 4 chunks is about one second of audio, plenty of slack for the 50ms feed cadence. */
	private static final int BUFFER_COUNT = 4;
	/** How often the feed loop wakes to refill buffers and follow the slider. */
	private static final long FEED_INTERVAL_MS = 50;
	/** Decoded PCM that must be in hand before a custom track starts, so a slow first packet does not crack. */
	private static final double PREROLL_SECONDS = 2.5;

	private static final Object LOCK = new Object();
	private static volatile Loop PLAYER;
	/** The rendered bundled note block PCM, reused on every screen open; about 7 MB, so the game may take it back. */
	private static volatile SoftReference<byte[]> CACHED_BUNDLED_PCM = new SoftReference<>(null);
	/** Latest client-thread snapshot of master * music * {@link #GAIN_SCALE}; the audio thread only reads this field. */
	private static volatile float volume = GAIN_SCALE;

	private AudioManager() {}

	public static void playMusic() {
		synchronized (LOCK) {
			if (PLAYER != null) return;
			updateVolume();
			// Menu music may already be in flight from before this screen; the tracker mixin only blocks
			// new vanilla tracks from starting, so an already-playing one gets stopped here, music source
			// only - every other sound stays untouched.
			Minecraft.getInstance().getSoundManager().stop(null, SoundSource.MUSIC);
			Loop loop = new Loop();
			PLAYER = loop;
			Thread thread = new Thread(loop, "AutoModpack waiting music");
			thread.setDaemon(true);
			thread.start();
		}
	}

	public static void stopMusic() {
		Loop loop;
		synchronized (LOCK) {
			loop = PLAYER;
			if (loop == null) return;
			PLAYER = null;
		}
		loop.stop();
	}

	/** Snapshots the client's sound sliders on the client thread; the audio thread never reads Minecraft options. */
	public static void updateVolume() {
		var options = Minecraft.getInstance().options;
		volume = options.getSoundSourceVolume(SoundSource.MASTER)
				* options.getSoundSourceVolume(SoundSource.MUSIC) * GAIN_SCALE;
	}

	public static boolean isMusicPlaying() {
		return PLAYER != null;
	}

	/** One playMusic() session: opens a private OpenAL device and context, streams the custom or bundled track through a ring of AL buffers looping forever, and tears the context and device back down on exit. */
	private static final class Loop implements Runnable {
		private volatile boolean stopped = false;
		private volatile Thread thread;
		private AudioFormat format;
		/** Decoded PCM still waiting to be copied into an AL buffer; JOrbis may return more than one WRITE_CHUNK. */
		private ByteBuffer decodedRemainder;

		void stop() {
			stopped = true;
			Thread thread = this.thread;
			if (thread != null && thread != Thread.currentThread()) {
				// No interrupt: see WaitingMusic.Session#kind. Every wait in this loop polls the flag within 100 ms.
				try {
					thread.join(1000);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
		}

		@Override
		public void run() {
			this.thread = Thread.currentThread();
			try {
				playSession();
			} catch (Exception e) {
				LOGGER.error("The waiting music loop crashed", e);
			} finally {
				if (PLAYER == this) PLAYER = null;
			}
		}

		private void playSession() {
			WaitingMusic.Session session = WaitingMusic.current();
			WaitingMusic.Kind kind;
			try {
				kind = session == null ? WaitingMusic.Kind.BUNDLED : session.kind(() -> stopped);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
			if (kind == null || stopped) return;
			Path custom = kind == WaitingMusic.Kind.LOOP ? session.loopFile() : null;
			boolean playedCustom = false;
			if (kind == WaitingMusic.Kind.STREAM) {
				try (AudioStream stream = openStream(session.audio(() -> stopped))) {
					PcmBudget.ValidatedFormat validated = validateFormat(stream);
					byte[] preroll = readPreroll(stream::read, validated);
					if (preroll.length == 0) throw new IOException("The custom waiting music decoded to no audio");
					playedCustom = true;
					playLive(stream::read, preroll);
				} catch (Exception e) {
					if (stopped) return;
					custom = session.loopFile();
					if (playedCustom && custom == null) {
						LOGGER.error("The server's custom waiting music stream failed after playback started", e);
						return;
					}
					LOGGER.error("The server's custom waiting music stream failed; falling back to the stored track or the bundled track", e);
				}
				if (stopped) return;
				if (custom == null) custom = session.loopFile();
				if (custom == null && playedCustom) return;
			}
			if (custom != null && playStored(custom)) return;
			if (stopped) return;
			byte[] pcm = decodeBundled();
			if (pcm == null || stopped) return;
			int format = openAlFormat(this.format);
			if (format == AL10.AL_NONE) return;
			Output output = Output.open();
			if (output == null) return;
			try (output) {
				streamLoop(pcm, format, output);
			}
		}

		/** Streams a stored custom track through the buffer ring, looping by reopening the file at EOF; false means its first pass produced no usable audio. */
		private boolean playStored(Path custom) {
			try (LoopedFile source = new LoopedFile(custom)) {
				byte[] preroll = readPreroll(source, source.validated());
				if (preroll.length == 0) throw new IOException("The custom waiting music decoded to no audio");
				try {
					playLive(source, preroll);
				} catch (Exception e) {
					if (!stopped) LOGGER.error("The custom waiting music {} failed during playback", custom, e);
				}
				return true;
			} catch (Exception e) {
				if (stopped) return true;
				LOGGER.error("Failed to decode the custom waiting music {}; falling back to the bundled track", custom, e);
				return false;
			}
		}

		/** Decodes until {@link #PREROLL_SECONDS} of PCM exist, or the source ends (a track shorter than the preroll). */
		private byte[] readPreroll(PcmReader reader, PcmBudget.ValidatedFormat validated) throws IOException {
			int limit = PcmBudget.clampedPrerollBytes(validated, PREROLL_SECONDS);
			ByteArrayOutputStream pcm = new ByteArrayOutputStream(Math.max(limit, WRITE_CHUNK));
			while (pcm.size() < limit) {
				if (stopped) break;
				ByteBuffer chunk = reader.read(WRITE_CHUNK);
				if (chunk == null || !chunk.hasRemaining()) break;
				byte[] bytes = new byte[chunk.remaining()];
				chunk.get(bytes);
				pcm.write(bytes);
			}
			return pcm.toByteArray();
		}

		private PcmBudget.ValidatedFormat validateFormat(AudioStream stream) throws IOException {
			this.format = stream.getFormat();
			return PcmBudget.validate(this.format);
		}

		/** Plays a PCM source through the buffer ring: preroll first, then chunks as they arrive, EOF drains then ends. */
		private void playLive(PcmReader reader, byte[] preroll) throws Exception {
			decodedRemainder = null;
			int format = openAlFormat(this.format);
			if (format == AL10.AL_NONE) return;
			Output output = Output.open();
			if (output == null) return;
			try (output) {
				ByteBuffer staging = ByteBuffer.allocateDirect(WRITE_CHUNK);
				int[] position = {0};
				int queued = 0;
				for (int i = 0; i < output.buffers().length && !stopped; i++) {
					if (!fillNext(format, output.buffers()[i], staging, preroll, position, reader)) break;
					output.queue(output.buffers()[i]);
					queued++;
				}
				if (queued == 0) return;
				output.play();
				while (!stopped) {
					int[] processed = output.takeProcessed();
					for (int buffer : processed) {
						if (!fillNext(format, buffer, staging, preroll, position, reader)) {
							drain(output);
							return;
						}
						output.queue(buffer);
					}
					if (processed.length > 0 && output.stoppedByStarvation()) output.play();
					output.applyVolume();
					sleepWhile();
				}
				output.stopSource();
			}
		}

		/** Fills one AL buffer from remaining preroll PCM, then from the source; false means the source ended. */
		private boolean fillNext(int format, int buffer, ByteBuffer staging, byte[] preroll, int[] position, PcmReader reader) throws IOException {
			if (position[0] < preroll.length) {
				position[0] = fillOnce(preroll, format, buffer, staging, position[0]);
				return true;
			}
			return fillSource(format, buffer, staging, reader);
		}

		/** Copies one WRITE_CHUNK of PCM without wrapping; returns the position after this fill. */
		private int fillOnce(byte[] pcm, int format, int buffer, ByteBuffer staging, int position) {
			int size = Math.min(WRITE_CHUNK, pcm.length - position);
			staging.clear().put(pcm, position, size).flip();
			AL10.alBufferData(buffer, format, staging, (int) this.format.getSampleRate());
			return position + size;
		}

		private void drain(Output output) throws InterruptedException {
			long deadline = System.currentTimeMillis() + 5000;
			while (System.currentTimeMillis() < deadline && !stopped && output.takeProcessed().length < output.buffers().length) sleepWhile();
			output.stopSource();
		}

		/** Reads decoded PCM into one AL buffer; JOrbis packets can exceed WRITE_CHUNK, so leftovers wait for the next fill. False means the source ended. */
		private boolean fillSource(int format, int buffer, ByteBuffer staging, PcmReader reader) throws IOException {
			staging.clear();
			while (staging.hasRemaining()) {
				if (decodedRemainder == null || !decodedRemainder.hasRemaining()) {
					decodedRemainder = reader.read(WRITE_CHUNK);
					if (decodedRemainder == null || !decodedRemainder.hasRemaining()) break;
				}
				int copy = Math.min(staging.remaining(), decodedRemainder.remaining());
				int limit = decodedRemainder.limit();
				decodedRemainder.limit(decodedRemainder.position() + copy);
				staging.put(decodedRemainder);
				decodedRemainder.limit(limit);
			}
			if (staging.position() == 0) return false;
			staging.flip();
			AL10.alBufferData(buffer, format, staging, (int) this.format.getSampleRate());
			return true;
		}

		/** Feeds the source's buffer ring until stopped: refill processed buffers from the PCM, wrapping at its end; a source that starved to AL_STOPPED just gets replayed. */
		private void streamLoop(byte[] pcm, int format, Output output) {
			// alBufferData reads straight from the buffer's native address, so the staging buffer must be direct - a heap
			// ByteBuffer.wrap carries address 0 and the driver copies from null.
			ByteBuffer staging = ByteBuffer.allocateDirect(WRITE_CHUNK);
			int position = 0;
			for (int buffer : output.buffers()) {
				position = fill(pcm, format, buffer, staging, position);
				output.queue(buffer);
			}
			output.play();
			while (!stopped) {
				for (int buffer : output.takeProcessed()) {
					position = fill(pcm, format, buffer, staging, position);
					output.queue(buffer);
				}
				if (output.stoppedByStarvation()) output.play();
				output.applyVolume();
				sleepWhile();
			}
			output.stopSource();
		}

		/** Copies one WRITE_CHUNK through the direct staging buffer, wrapping to the top when the loop point passes. */
		private int fill(byte[] pcm, int format, int buffer, ByteBuffer staging, int position) {
			return fillOnce(pcm, format, buffer, staging, position >= pcm.length ? 0 : position);
		}

		private void sleepWhile() {
			try {
				Thread.sleep(FEED_INTERVAL_MS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				stopped = true;
			}
		}

		/** Maps the decoded format onto OpenAL's s16 constants; the bundled output is 32kHz stereo s16 little-endian, which AL takes natively. */
		private int openAlFormat(AudioFormat format) {
			if (format == null) return AL10.AL_NONE;
			if (format.getSampleSizeInBits() != 16 || (format.getChannels() != 1 && format.getChannels() != 2)) {
				LOGGER.error("Unsupported waiting music format ({} bits, {} channels); skipping it", format.getSampleSizeInBits(), format.getChannels());
				return AL10.AL_NONE;
			}
			return format.getChannels() == 1 ? AL10.AL_FORMAT_MONO16 : AL10.AL_FORMAT_STEREO16;
		}

		/** Renders the bundled note block score from the vanilla samples once, caching the PCM so later opens are instant. */
		private byte[] decodeBundled() {
			byte[] cached = CACHED_BUNDLED_PCM.get();
			if (cached != null) {
				this.format = bundledFormat();
				return cached;
			}
			try {
				Map<String, NoteBlockSynth.Sample> samples = new LinkedHashMap<>();
				for (String instrument : NoteBlockSynth.REQUIRED_INSTRUMENTS) {
					if (stopped) return null;
					String path = VANILLA_INSTRUMENT_PATHS.get(instrument);
					if (path == null) throw new IOException("No vanilla note block asset for instrument " + instrument);
					NoteBlockSynth.Sample sample = decodeVanillaSample(instrument, path);
					if (sample == null) return null;
					samples.put(instrument, sample);
				}
				byte[] pcm = NoteBlockSynth.renderDefault(samples, () -> stopped);
				if (pcm == null) return null;
				if (pcm.length == 0) throw new IOException("The bundled note block score rendered to no audio");
				this.format = bundledFormat();
				CACHED_BUNDLED_PCM = new SoftReference<>(pcm);
				return pcm;
			} catch (Exception e) {
				if (stopped) return null;
				LOGGER.warn("Failed to render the bundled note block waiting music; skipping it", e);
				return null;
			}
		}

		private static AudioFormat bundledFormat() {
			return new AudioFormat(NoteBlockSynth.OUTPUT_SAMPLE_RATE, 16, 2, true, false);
		}

		/** Decodes one vanilla note block ogg through Minecraft's vorbis decoder into mono float samples in [-1, 1]. */
		private NoteBlockSynth.Sample decodeVanillaSample(String instrument, String path) throws Exception {
			InputStream input = openVanillaSample(path);
			if (input == null) throw new IOException("Vanilla note block instrument " + instrument + " is missing (" + path + ")");
			try (InputStream in = input; AudioStream stream = openStream(in)) {
				AudioFormat format = stream.getFormat();
				int channels = format.getChannels();
				if (format.getSampleSizeInBits() != 16 || channels < 1) {
					throw new IOException("Unsupported vanilla note block audio format for " + instrument + ": " + format);
				}
				ByteArrayOutputStream pcm = new ByteArrayOutputStream();
				while (!stopped) {
					ByteBuffer chunk = stream.read(WRITE_CHUNK);
					if (chunk == null || !chunk.hasRemaining()) break;
					byte[] bytes = new byte[chunk.remaining()];
					chunk.get(bytes);
					pcm.write(bytes);
				}
				if (stopped) return null;
				byte[] bytes = pcm.toByteArray();
				int frameSize = channels * 2;
				int frames = bytes.length / frameSize;
				if (frames == 0) throw new IOException("Vanilla note block instrument " + instrument + " decoded to no audio");
				float[] samples = new float[frames];
				boolean bigEndian = format.isBigEndian();
				for (int frame = 0; frame < frames; frame++) {
					float sum = 0.0f;
					int base = frame * frameSize;
					for (int channel = 0; channel < channels; channel++) {
						int offset = base + channel * 2;
						int low = bytes[offset] & 0xFF;
						int high = bytes[offset + 1] & 0xFF;
						short value = bigEndian ? (short) ((low << 8) | high) : (short) (low | (high << 8));
						sum += value / 32768.0f;
					}
					samples[frame] = sum / channels;
				}
				return new NoteBlockSynth.Sample(samples, (int) format.getSampleRate());
			}
		}

		/** Opens one vanilla note block sample, preferring the vanilla pack so server resource packs cannot override it. */
		private static InputStream openVanillaSample(String path) throws IOException {
			Identifier id = sampleId(path);
			/*? if >=1.20.1 {*/
			InputStream fromVanilla = openFromVanillaPack(id);
			if (fromVanilla != null) return fromVanilla;
			/*?}*/
			return openFromResourceManager(id);
		}

		/*? if >=26.3 {*/
		private static InputStream openFromVanillaPack(Identifier id) throws IOException {
			var vanilla = Minecraft.getInstance().getVanillaPackResources();
			if (vanilla == null) return null;
			var supplier = vanilla.fullResources().getResource(PackType.CLIENT_RESOURCES, id);
			return supplier == null ? null : supplier.get();
		}
		/*?} else if >=1.20.1 {*/
		/*private static InputStream openFromVanillaPack(Identifier id) throws IOException {
			var vanilla = Minecraft.getInstance().getVanillaPackResources();
			if (vanilla == null) return null;
			var supplier = vanilla.getResource(PackType.CLIENT_RESOURCES, id);
			return supplier == null ? null : supplier.get();
		}
		*//*?}*/

		/*? if >=1.19.2 {*/
		private static InputStream openFromResourceManager(Identifier id) throws IOException {
			try {
				return Minecraft.getInstance().getResourceManager().open(id);
			} catch (FileNotFoundException e) {
				return null;
			}
		}
		/*?} else {*/
		/*private static InputStream openFromResourceManager(Identifier id) throws IOException {
			var resource = Minecraft.getInstance().getResourceManager().getResource(id);
			return resource == null ? null : resource.getInputStream();
		}
		*//*?}*/

		@SuppressWarnings("removal")
		private static Identifier sampleId(String path) throws IOException {
			/*? if >=1.19.2 {*/
			Identifier id = Identifier.tryBuild("minecraft", path);
			/*?} else {*/
			/*Identifier id = new Identifier("minecraft", path);
			*//*?}*/
			if (id == null) throw new IOException("Invalid vanilla note block resource location: minecraft:" + path);
			return id;
		}

		/** Pulls the next decoded PCM bytes; null or empty means the source has ended. */
		@FunctionalInterface
		private interface PcmReader {
			ByteBuffer read(int size) throws IOException;
		}

		/** Streams one stored custom track: EOF closes the decoder and reopens the same file to continue the loop without draining. */
		private final class LoopedFile implements PcmReader, AutoCloseable {
			private final Path file;
			private AudioStream stream;
			private PcmBudget.ValidatedFormat validated;
			private boolean firstPass = true;
			private boolean passHadAudio;
			private boolean stoppedLooping;

			LoopedFile(Path file) throws IOException {
				this.file = file;
				this.stream = open(file);
			}

			PcmBudget.ValidatedFormat validated() {
				return validated;
			}

			@Override
			public ByteBuffer read(int size) throws IOException {
				while (!stoppedLooping) {
					ByteBuffer chunk = stream.read(size);
					if (chunk != null && chunk.hasRemaining()) {
						passHadAudio = true;
						return chunk;
					}
					if (!passHadAudio) {
						if (!firstPass) {
							LOGGER.error("The custom waiting music {} decoded to no audio on a reopen; stopping the loop", file);
							stoppedLooping = true;
						}
						return null;
					}
					closeStream();
					stream = open(file);
					firstPass = false;
					passHadAudio = false;
				}
				return null;
			}

			private AudioStream open(Path file) throws IOException {
				InputStream input = Files.newInputStream(file);
				AudioStream opened = null;
				try {
					opened = openStream(input);
					validated = validateFormat(opened);
					return opened;
				} catch (Exception e) {
					IOException failure = e instanceof IOException io ? io : new IOException("Could not open the custom waiting music " + file, e);
					try {
						if (opened != null) {
							opened.close();
						} else {
							input.close();
						}
					} catch (Exception closeFailure) {
						failure.addSuppressed(closeFailure);
					}
					throw failure;
				}
			}

			private void closeStream() {
				AudioStream current = stream;
				stream = null;
				if (current == null) return;
				try {
					current.close();
				} catch (Exception e) {
					LOGGER.warn("Failed to close the custom waiting music {}", file, e);
				}
			}

			@Override
			public void close() {
				closeStream();
			}
		}

		private AudioStream openStream(InputStream input) throws Exception {
			/*? if <1.21.1 {*/
			/*return new OggAudioStream(input);
			*//*?} else {*/
			return new JOrbisAudioStream(input);
			/*?}*/
		}

		/** Our private OpenAL stack: device, context current on the music thread only, one source and its buffer ring. */
		private record Output(long device, long context, int source, int[] buffers) implements AutoCloseable {

				/** Mirrors Minecraft's blaze3d Library init on the default output device; null means the machine has no usable audio output and the music is skipped. */
			static Output open() {
				long device = 0;
				long context = 0;
				ALCCapabilities alc = null;
				boolean contextBound = false;
				boolean opened = false;
				try {
					device = ALC10.alcOpenDevice((ByteBuffer) null);
					if (device == 0) {
						LOGGER.error("No OpenAL device for the waiting music; skipping it");
						return null;
					}
					alc = ALC.createCapabilities(device);
					if (!alc.ALC_EXT_thread_local_context) {
						// Without the thread-local extension the only way to make a context current is the
						// process-global slot, which would steal it from the game's own sound engine.
						LOGGER.error("OpenAL on this machine lacks ALC_EXT_thread_local_context; skipping the waiting music");
						return null;
					}
					context = ALC10.alcCreateContext(device, (IntBuffer) null);
					if (context == 0 || !threadLocalContext(alc, context)) {
						LOGGER.error("No OpenAL context for the waiting music; skipping it");
						return null;
					}
					contextBound = true;
					int source = AL10.alGenSources();
					int[] buffers = new int[BUFFER_COUNT];
					boolean voiced = source != 0;
					for (int i = 0; i < BUFFER_COUNT; i++) {
						buffers[i] = AL10.alGenBuffers();
						voiced &= buffers[i] != 0;
					}
					if (!voiced) {
						LOGGER.error("OpenAL gave no voice for the waiting music (source {}, buffers {}); skipping it", source, buffers);
						AL10.alDeleteSources(source);
						AL10.alDeleteBuffers(buffers);
						return null;
					}
					opened = true;
					return new Output(device, context, source, buffers);
				} catch (Exception e) {
					// A machine with no audio output must not take the mod down with it; the music is optional by nature.
					LOGGER.error("Failed to open OpenAL for the waiting music", e);
					return null;
				} finally {
					// Whatever failed above, this thread owns device and context: release the parts already built.
					if (!opened) {
						if (contextBound && alc != null) threadLocalContext(alc, 0);
						if (context != 0) ALC10.alcDestroyContext(context);
						if (device != 0) ALC10.alcCloseDevice(device);
					}
				}
			}

			void play() {
				AL10.alSourcePlay(this.source);
			}

			void stopSource() {
				AL10.alSourceStop(this.source);
			}

			/** The buffers whose audio the source finished with, ready to be refilled. */
			int[] takeProcessed() {
				int processed = AL10.alGetSourcei(this.source, AL10.AL_BUFFERS_PROCESSED);
				if (processed <= 0) return new int[0];
				int[] recycled = new int[processed];
				AL10.alSourceUnqueueBuffers(this.source, recycled);
				return recycled;
			}

			void queue(int buffer) {
				AL10.alSourceQueueBuffers(this.source, new int[]{buffer});
			}

			boolean stoppedByStarvation() {
				return AL10.alGetSourcei(this.source, AL10.AL_SOURCE_STATE) == AL10.AL_STOPPED;
			}

			/** ALC_EXT_thread_local_context's alcSetThreadContext, reached through its raw function pointer because LWJGL does not wrap it; a zero context clears this thread's slot. The process-global context the game uses is never touched. */
			private static boolean threadLocalContext(ALCCapabilities alc, long context) {
				return JNI.invokePI(context, alc.alcSetThreadContext) != 0;
			}

			/** Applies the client-thread gain snapshot; the audio thread never touches Minecraft options. */
			void applyVolume() {
				AL10.alSourcef(this.source, AL10.AL_GAIN, volume);
			}

			/** The thread that owns the context tears it down, so stopMusic() only joins the thread; deleting the source and buffers first keeps the driver quiet about live objects. */
			@Override
			public void close() {
				try {
					AL10.alSourceStop(this.source);
					AL10.alDeleteSources(this.source);
					AL10.alDeleteBuffers(this.buffers);
				} catch (Exception e) {
					LOGGER.warn("Failed to release the waiting music's OpenAL objects", e);
				}
				// The context is current on this thread only through the thread-local slot; clear it or
				// alcDestroyContext refuses, and the process-global context the game owns is never ours.
				threadLocalContext(ALC.createCapabilities(this.device), 0);
				ALC10.alcDestroyContext(this.context);
				ALC10.alcCloseDevice(this.device);
			}
		}
	}
}
