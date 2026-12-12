package com.jagrosh.jmusicbot.commands.v2.music;

import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.audio.AudioHandler;
import com.jagrosh.jmusicbot.audio.QueuedTrack;
import com.jagrosh.jmusicbot.audio.RequestMetadata;
import com.sedmelluq.discord.lavaplayer.player.AudioLoadResultHandler;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.AudioPlaylist;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

import java.awt.Color;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

public class LocalBrowserManager extends ListenerAdapter
{
	public static final String ID_PREFIX = "pl:";
	private static final int PAGE_SIZE = 15;
	private static final long TIMEOUT_SECONDS = 30;
	private static final String[] NUMBER_EMOJIS = { "U+0031 U+FE0F U+20E3", // 1️⃣ (:one:)
			"U+0032 U+FE0F U+20E3", // 2️⃣ (:two:)
			"U+0033 U+FE0F U+20E3", // 3️⃣ (:three:)
			"U+0034 U+FE0F U+20E3", // 4️⃣ (:four:)
			"U+0035 U+FE0F U+20E3", // 5️⃣ (:five:)
			"U+0036 U+FE0F U+20E3", // 6️⃣ (:six:)
			"U+0037 U+FE0F U+20E3", // 7️⃣ (:seven:)
			"U+0038 U+FE0F U+20E3", // 8️⃣ (:eight:)
			"U+0039 U+FE0F U+20E3", // 9️⃣ (:nine:)
			"U+1F51F" // 🔟 (:keycap_ten:)
	};

	private static final Set<String> AUDIO_EXTENSIONS = Set.of("mp3", "flac", "wav", "ogg", "opus", "m4a", "mp4",
			"webm", "aac", "m3u", "pls");

	private final Bot bot;
	private final Map<String, BrowseSession> sessions = new ConcurrentHashMap<>();
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "PlayLocal-BrowserTimeout");
		t.setDaemon(true);
		return t;
	});

	public LocalBrowserManager(Bot bot)
	{
		this.bot = bot;
	}

	public static final class BrowseSession
	{
		final String sessionId;
		final long guildId;
		final long ownerUserId;
		final Path rootDir;
		Path currentDir;
		List<Path> entries;
		int page;
		Message message;
		ScheduledFuture<?> timeoutTask;

		BrowseSession(String sessionId, long guildId, long ownerUserId, Path rootDir, Path currentDir,
				List<Path> entries)
		{
			this.sessionId = sessionId;
			this.guildId = guildId;
			this.ownerUserId = ownerUserId;
			this.rootDir = rootDir;
			this.currentDir = currentDir;
			this.entries = entries;
			this.page = 0;
		}
	}

	public BrowseSession createSession(long guildId, long ownerUserId, Path rootDir) throws IOException
	{
		Path normalizedRoot = rootDir.toAbsolutePath().normalize();
		List<Path> entries = listDirectory(normalizedRoot, normalizedRoot);
		String sessionId = UUID.randomUUID().toString().substring(0, 8);
		BrowseSession session = new BrowseSession(sessionId, guildId, ownerUserId, normalizedRoot, normalizedRoot,
				entries);
		sessions.put(sessionId, session);
		return session;
	}

	public void attachMessageAndStartTimer(BrowseSession session, Message message)
	{
		session.message = message;
		resetTimer(session);
	}

	private synchronized void resetTimer(BrowseSession session)
	{
		if (session.timeoutTask != null && !session.timeoutTask.isDone())
		{
			session.timeoutTask.cancel(false);
		}
		session.timeoutTask = scheduler.schedule(() -> expireSession(session.sessionId), TIMEOUT_SECONDS,
				TimeUnit.SECONDS);
	}

	private void expireSession(String sessionId)
	{
		BrowseSession session = sessions.remove(sessionId);
		if (session == null || session.message == null)
			return;

		MessageEmbed expiredEmbed = buildEmbed(session, true);
		List<ActionRow> disabledRows = buildComponents(session).stream().map(ActionRow::asDisabled).toList();

		session.message.editMessageEmbeds(expiredEmbed).setComponents(disabledRows).queue(null, ignored -> {
		});
	}

	@Override
	public void onButtonInteraction(ButtonInteractionEvent event)
	{
		String customId = event.getComponentId();
		if (!customId.startsWith(ID_PREFIX))
			return;

		String[] parts = customId.split(":");
		if (parts.length < 3)
			return;

		String sessionId = parts[1];
		String action = parts[2];

		BrowseSession session = sessions.get(sessionId);
		if (session == null)
		{
			event.reply("This folder browser has expired. Run `/playlocal` again.").setEphemeral(true).queue();
			return;
		}

		if (event.getUser().getIdLong() != session.ownerUserId)
		{
			event.reply("Only the user who opened this browser can control it.").setEphemeral(true).queue();
			return;
		}

		resetTimer(session);

		try
		{
			switch (action) {
			case "item" -> handleItemClick(event, session, Integer.parseInt(parts[3]));
			case "back" -> handleNavigateUp(event, session);
			case "prev" -> handlePageChange(event, session, -1);
			case "next" -> handlePageChange(event, session, 1);
			case "all" -> handlePlayFolder(event, session);
			case "close" -> handleClose(event, session);
			default -> event.deferEdit().queue();
			}
		} catch (Exception e)
		{
			event.reply("Failed to read directory: `" + e.getMessage() + "`").setEphemeral(true).queue();
		}
	}

	private void handleItemClick(ButtonInteractionEvent event, BrowseSession session, int index) throws IOException
	{
		if (index < 0 || index >= session.entries.size())
		{
			event.deferEdit().queue();
			return;
		}

		Path selected = session.entries.get(index).toAbsolutePath().normalize();
		if (!selected.startsWith(session.rootDir))
		{
			event.reply("Access denied: path outside configured local folder.").setEphemeral(true).queue();
			return;
		}

		if (Files.isDirectory(selected))
		{
			session.currentDir = selected;
			session.entries = listDirectory(session.rootDir, selected);
			session.page = 0;
			event.editMessageEmbeds(buildEmbed(session, false)).setComponents(buildComponents(session)).queue();
		} else if (Files.isRegularFile(selected))
		{
			queueSingleTrack(event.getGuild(), event.getUser(), event.getChannel().getIdLong(), selected);
			event.reply("Queued **" + escapeMarkdown(selected.getFileName().toString()) + "**").setEphemeral(true)
					.queue();
		}
	}

	private void handleNavigateUp(ButtonInteractionEvent event, BrowseSession session) throws IOException
	{
		if (session.currentDir.equals(session.rootDir))
		{
			event.deferEdit().queue();
			return;
		}

		Path parent = session.currentDir.getParent();
		if (parent == null || !parent.startsWith(session.rootDir))
		{
			parent = session.rootDir;
		}

		session.currentDir = parent;
		session.entries = listDirectory(session.rootDir, parent);
		session.page = 0;

		event.editMessageEmbeds(buildEmbed(session, false)).setComponents(buildComponents(session)).queue();
	}

	private void handlePageChange(ButtonInteractionEvent event, BrowseSession session, int delta)
	{
		int totalPages = getTotalPages(session);
		int nextPage = Math.max(0, Math.min(totalPages - 1, session.page + delta));
		session.page = nextPage;

		event.editMessageEmbeds(buildEmbed(session, false)).setComponents(buildComponents(session)).queue();
	}

	private void handlePlayFolder(ButtonInteractionEvent event, BrowseSession session)
	{
		List<Path> audioFiles = session.entries.stream().filter(Files::isRegularFile).toList();

		if (audioFiles.isEmpty())
		{
			event.reply("There are no audio files directly inside this folder.").setEphemeral(true).queue();
			return;
		}

		for (Path file : audioFiles)
		{
			queueSingleTrack(event.getGuild(), event.getUser(), event.getChannel().getIdLong(), file);
		}

		event.reply("Queued **" + audioFiles.size() + "** " + (audioFiles.size() == 1 ? "track" : "tracks")
				+ " from this folder.").setEphemeral(true).queue();
	}

	private void handleClose(ButtonInteractionEvent event, BrowseSession session)
	{
		sessions.remove(session.sessionId);
		if (session.timeoutTask != null)
		{
			session.timeoutTask.cancel(false);
		}

		event.deferEdit().queue(hook -> hook.deleteOriginal().queue(null, ignored -> hook
				.editOriginalEmbeds(buildEmbed(session, true)).setComponents(Collections.emptyList()).queue()));
	}

	private void queueSingleTrack(Guild guild, User requester, long channelId, Path file)
	{
		if (guild == null)
			return;

		AudioHandler handler = (AudioHandler) guild.getAudioManager().getSendingHandler();
		if (handler == null)
			return;

		String identifier = file.toAbsolutePath().toString();
		String fileName = file.getFileName().toString();

		bot.getPlayerManager().loadItemOrdered(guild, identifier, new AudioLoadResultHandler() {
			@Override
			public void trackLoaded(AudioTrack track)
			{
				RequestMetadata rm = new RequestMetadata(requester,
						new RequestMetadata.RequestInfo(fileName, track.getInfo().uri), channelId);
				handler.addTrack(new QueuedTrack(track, rm));
			}

			@Override
			public void playlistLoaded(AudioPlaylist playlist)
			{
				for (AudioTrack track : playlist.getTracks())
				{
					RequestMetadata rm = new RequestMetadata(requester,
							new RequestMetadata.RequestInfo(fileName, track.getInfo().uri), channelId);
					handler.addTrack(new QueuedTrack(track, rm));
				}
			}

			@Override
			public void noMatches()
			{
				// Ignored for individual file
			}

			@Override
			public void loadFailed(FriendlyException throwable)
			{
				// Ignored for individual file
			}
		});
	}

	public MessageEmbed buildEmbed(BrowseSession session, boolean expired)
	{
		Guild guild = bot.getJDA().getGuildById(session.guildId);
		Color color = (guild != null) ? guild.getSelfMember().getColors().getPrimary() : null;

		String relativePath = "/" + session.rootDir.relativize(session.currentDir).toString().replace("\\", "/");
		if (!relativePath.endsWith("/"))
			relativePath += "/";

		EmbedBuilder eb = new EmbedBuilder().setTitle(":open_file_folder: " + relativePath).setColor(color);

		if (session.entries.isEmpty())
		{
			eb.setDescription("*This folder is empty.*");
		} else
		{
			int start = session.page * PAGE_SIZE;
			int end = Math.min(start + PAGE_SIZE, session.entries.size());

			StringBuilder sb = new StringBuilder();
			for (int i = start; i < end; i++)
			{
				Path entry = session.entries.get(i);
				int displayNum = (i - start) + 1;
				boolean isDir = Files.isDirectory(entry);
				String icon = isDir ? ":open_file_folder:" : "🎵";
				String name = escapeMarkdown(entry.getFileName().toString());

				sb.append("`").append(displayNum).append(".` ").append(icon).append(" ")
						.append(isDir ? "**" + name + "/**" : name).append("\n");
			}
			eb.setDescription(sb.toString());
		}

		int totalPages = getTotalPages(session);
		String footer = expired ? "Session expired after 30s of inactivity."
				: "Page " + (session.page + 1) + "/" + totalPages + " • Closes after 30s of inactivity";
		eb.setFooter(footer);

		return eb.build();
	}

	public List<ActionRow> buildComponents(BrowseSession session)
	{
		List<ActionRow> rows = new ArrayList<>();

		int start = session.page * PAGE_SIZE;
		int end = Math.min(start + PAGE_SIZE, session.entries.size());

		List<Button> currentRow = new ArrayList<>();
		for (int i = start; i < end; i++)
		{
			Path entry = session.entries.get(i);
			int displayNum = (i - start) + 1;
			String id = ID_PREFIX + session.sessionId + ":item:" + i;

			Button btn;
			if (displayNum >= 1 && displayNum <= NUMBER_EMOJIS.length)
			{
				Emoji numEmoji = Emoji.fromUnicode(NUMBER_EMOJIS[displayNum - 1]);
				btn = Files.isDirectory(entry) ? Button.primary(id, numEmoji) : Button.secondary(id, numEmoji);
			} else
			{
				btn = Files.isDirectory(entry) ? Button.primary(id, String.valueOf(displayNum))
						: Button.secondary(id, String.valueOf(displayNum));
			}

			currentRow.add(btn);
			if (currentRow.size() == 5)
			{
				rows.add(ActionRow.of(currentRow));
				currentRow = new ArrayList<>();
			}
		}
		if (!currentRow.isEmpty())
		{
			rows.add(ActionRow.of(currentRow));
		}

		boolean atRoot = session.currentDir.equals(session.rootDir);
		int totalPages = getTotalPages(session);
		boolean hasAudioFiles = session.entries.stream().anyMatch(Files::isRegularFile);

		Button upBtn = Button.secondary(ID_PREFIX + session.sessionId + ":back", "Back")
				.withEmoji(Emoji.fromUnicode("U+2B06 U+FE0F")).withDisabled(atRoot);
		Button prevBtn = Button.secondary(ID_PREFIX + session.sessionId + ":prev", Emoji.fromUnicode("U+2B05 U+FE0F"))
				.withDisabled(session.page <= 0);
		Button nextBtn = Button.secondary(ID_PREFIX + session.sessionId + ":next", Emoji.fromUnicode("U+27A1 U+FE0F"))
				.withDisabled(session.page >= totalPages - 1);
		Button playAllBtn = Button.success(ID_PREFIX + session.sessionId + ":all", "Play Folder")
				.withEmoji(Emoji.fromUnicode("U+25B6 U+FE0F")).withDisabled(!hasAudioFiles);
		Button closeBtn = Button.danger(ID_PREFIX + session.sessionId + ":close", "✖️");

		rows.add(ActionRow.of(upBtn, prevBtn, nextBtn, playAllBtn, closeBtn));
		return rows;
	}

	private List<Path> listDirectory(Path root, Path dir) throws IOException
	{
		Path normalized = dir.toAbsolutePath().normalize();
		if (!normalized.startsWith(root))
			throw new SecurityException("Path traversal blocked.");

		try (Stream<Path> stream = Files.list(normalized))
		{
			return stream.filter(p -> !p.getFileName().toString().startsWith("."))
					.filter(p -> Files.isDirectory(p) || isAudioFile(p))
					.sorted(Comparator.comparing((Path p) -> !Files.isDirectory(p)) // Folders first
							.thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
					.toList();
		}
	}

	private boolean isAudioFile(Path path)
	{
		if (!Files.isRegularFile(path))
			return false;
		String name = path.getFileName().toString();
		int dot = name.lastIndexOf('.');
		if (dot < 0 || dot == name.length() - 1)
			return false;
		String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
		return AUDIO_EXTENSIONS.contains(ext);
	}

	private int getTotalPages(BrowseSession session)
	{
		return Math.max(1, (int) Math.ceil((double) session.entries.size() / PAGE_SIZE));
	}

	private String escapeMarkdown(String text)
	{
		return text.replace("*", "\\*").replace("_", "\\_").replace("`", "\\`").replace("[", "\\[").replace("]", "\\]");
	}

	public void shutdown()
	{
		scheduler.shutdownNow();
	}
}