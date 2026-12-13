package com.jagrosh.jmusicbot.commands.v2.music;

import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.commands.v2.MusicSlashCommand;
import com.jagrosh.jmusicbot.commands.v2.music.LocalBrowserManager.BrowseSession;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.interactions.InteractionContextType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class PlayLocalCmd extends MusicSlashCommand
{
    private final LocalBrowserManager browserManager;

    public PlayLocalCmd(Bot bot, LocalBrowserManager browserManager)
    {
        super(bot);
        this.browserManager = browserManager;
        this.name = "playlocal";
        this.help = "browses and plays audio files from the configured local folder";
        this.aliases = new String[]{"pl", "local"};
        this.beListening = true;
        this.bePlaying = false;
        this.contexts = new InteractionContextType[]{InteractionContextType.GUILD};
    }

    @Override
    public void doCommand(SlashCommandEvent event)
    {
        Path localFolder = bot.getConfig().getLocalFolder();
        if (localFolder == null || !Files.isDirectory(localFolder))
        {
            event.reply(bot.getConfig().getError() + " Local folder is not configured or does not exist.")
                    .setEphemeral(true)
                    .queue();
            return;
        }

        ensureVoiceConnected(event.getGuild(), event.getMember());

        try
        {
            BrowseSession session = browserManager.createSession(
                    event.getGuild().getIdLong(),
                    event.getUser().getIdLong(),
                    localFolder
            );

            event.replyEmbeds(browserManager.buildEmbed(session, false))
                    .addComponents(browserManager.buildComponents(session))
                    .queue(hook -> hook.retrieveOriginal().queue(
                            msg -> browserManager.attachMessageAndStartTimer(session, msg)
                    ));
        }
        catch (IOException e)
        {
            event.reply(bot.getConfig().getError() + " Failed to open local folder: `" + e.getMessage() + "`")
                    .setEphemeral(true)
                    .queue();
        }
    }

    private void ensureVoiceConnected(Guild guild, Member member)
    {
        if (guild == null || member == null)
            return;

        GuildVoiceState userState = member.getVoiceState();
        if (userState != null && userState.inAudioChannel() && !guild.getAudioManager().isConnected())
        {
            AudioChannelUnion channel = userState.getChannel();
            if (channel != null)
            {
                guild.getAudioManager().openAudioConnection(channel);
            }
        }
    }
}