/*
 * Copyright 2016 John Grosh (jagrosh).
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jagrosh.jmusicbot;

import com.jagrosh.jdautilities.command.CommandClient;
import com.jagrosh.jdautilities.commons.waiter.EventWaiter;
import com.jagrosh.jmusicbot.audio.VoiceConnectionMonitor;
import com.jagrosh.jmusicbot.commands.v1.CommandFactory;
import com.jagrosh.jmusicbot.entities.Prompt;
import com.jagrosh.jmusicbot.entities.UserInteraction;
import com.jagrosh.jmusicbot.gui.MainFrame;
import com.jagrosh.jmusicbot.gui.theme.ThemeManager;
import com.jagrosh.jmusicbot.settings.SettingsManager;
import com.jagrosh.jmusicbot.utils.ConsoleUtil;
import com.jagrosh.jmusicbot.utils.InstanceLock;
import com.jagrosh.jmusicbot.utils.InteractionPayloadLogFilter;
import com.jagrosh.jmusicbot.utils.OtherUtil;
import com.jagrosh.jmusicbot.utils.TeeOutputStream;

import java.io.PrintStream;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.GatewayIntent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 *
 * @author John Grosh (jagrosh)
 */
public class JMusicBot 
{
    public final static Logger LOG = LoggerFactory.getLogger(JMusicBot.class);
    public final static Permission[] RECOMMENDED_PERMS = {
            Permission.VIEW_CHANNEL,
            Permission.MESSAGE_SEND,
            Permission.MESSAGE_HISTORY,
            Permission.MESSAGE_ADD_REACTION,
            Permission.MESSAGE_EMBED_LINKS,
            Permission.MESSAGE_ATTACH_FILES,
            Permission.MESSAGE_MANAGE,
            Permission.MESSAGE_EXT_EMOJI,
            Permission.VOICE_CONNECT,
            Permission.VOICE_SPEAK,
            Permission.NICKNAME_CHANGE
    };
    public final static GatewayIntent[] INTENTS = {
            GatewayIntent.DIRECT_MESSAGES,
            GatewayIntent.GUILD_MESSAGES,
            GatewayIntent.GUILD_MESSAGE_REACTIONS,
            GatewayIntent.GUILD_VOICE_STATES,
            GatewayIntent.MESSAGE_CONTENT
    };
    
    /**
     * @param args the command line arguments
     */
    public static void main(String[] args)
    {
        if(args.length > 0) {
            if (args[0].equalsIgnoreCase("generate-config")) {
                // Use headless prompt for config generation (nogui=true, noprompt=true)
                UserInteraction userInteraction = new Prompt(null, null, true, true);
                BotConfig.writeDefaultConfig(userInteraction);
                return;
            }
        }
        startBot();
    }

    /**
     * Sets the root log level ({@code logging.level}; INFO if unrecognised) and keeps interaction
     * payloads, which can hold the owner's Spotify cookie, out of the log at any level.
     */
    public static void applyLogLevel(String level)
    {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(
                ch.qos.logback.classic.Level.toLevel(level, ch.qos.logback.classic.Level.INFO));
        if (LoggerFactory.getILoggerFactory() instanceof ch.qos.logback.classic.LoggerContext context)
            InteractionPayloadLogFilter.install(context);
    }

    private static void startBot()
    {
        // Create user interaction handler for startup
        UserInteraction userInteraction = new Prompt("JMusicBot");
        
        // Buffer early output when GUI might be used.
        // We don't know if config has gui.enabled=true yet, so buffer when -Dnogui is not set.
        // If GUI ends up disabled by config, we restore original streams; otherwise we replay buffer into GUI.
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        TeeOutputStream teeOut = null;
        TeeOutputStream teeErr = null;
        
        if (!userInteraction.isNoGUI())
        {
            teeOut = new TeeOutputStream(originalOut);
            teeErr = new TeeOutputStream(originalErr);
            System.setOut(new PrintStream(teeOut, true));
            System.setErr(new PrintStream(teeErr, true));
        }
        
        // Check for another running instance
        if (!InstanceLock.tryAcquire()) {
            userInteraction.alert(UserInteraction.Level.ERROR, "JMusicBot",
                    "Another instance of JMusicBot is already running.\n" +
                    "Running multiple instances with the same configuration causes duplicate responses to commands.\n" +
                    "Please close the other instance first.");
            System.exit(1);
        }
        
        // Startup checks
        OtherUtil.checkVersion(userInteraction);
        OtherUtil.checkJavaVersion(userInteraction);
        
        // Load config
        BotConfig config = new BotConfig(userInteraction);
        config.load();
        if (!config.isValid())
        {
            // Restore original streams before exiting
            if (teeOut != null)
            {
                System.setOut(originalOut);
                System.setErr(originalErr);
            }
            return;
        }
        LOG.info("Loaded config from {}", config.getConfigLocation());

        // Set log level from config
        applyLogLevel(config.getLogLevel());

        // Single source of truth for GUI: combines -Dnogui and config gui.enabled.
        // This matches the logic in Bot.isNoGUI().
        boolean guiEnabled = !userInteraction.isNoGUI() && config.getGuiEnabled();
        
        // Get buffered early output before we change streams again
        String earlyOutput = null;
        if (teeOut != null)
        {
            earlyOutput = teeOut.getBufferedContent();
            teeOut.clearBuffer();
            if (teeErr != null)
            {
                teeErr.clearBuffer();
            }
        }
        
        if (guiEnabled)
        {
            // Initialize theme before creating any Swing components
            try
            {
                ThemeManager.initialize(config.getGuiTheme(), config.getGuiFontSize());
            }
            catch (Exception e)
            {
                LOG.warn("Could not apply theme from config: {}", e.getMessage());
            }
            
            // Redirect streams to GUI console, replaying buffered early output
            try
            {
                ConsoleUtil.redirectSystemStreamsWithReplay(earlyOutput);
            }
            catch (Exception e)
            {
                LOG.warn("Could not redirect console streams to GUI. Logs may not appear in GUI console.");
                // Restore original streams on failure
                System.setOut(originalOut);
                System.setErr(originalErr);
            }
        }
        else
        {
            // GUI disabled: restore original streams (discard buffer)
            if (teeOut != null)
            {
                System.setOut(originalOut);
                System.setErr(originalErr);
            }
        }
        
        // Set up the listener
        EventWaiter waiter = new EventWaiter();
        SettingsManager settings = new SettingsManager();
        Bot bot = new Bot(waiter, config, settings, userInteraction);

        // TrackLoadingMonitor is configured via Bot.getAudioLoadWrapper() (DI pattern).
        VoiceConnectionMonitor.setEnabled(guiEnabled);

        if (guiEnabled)
        {
            try
            {
                MainFrame mainFrame = new MainFrame(bot);
                bot.setGUI(mainFrame);
                mainFrame.init();
            }
            catch (Exception e)
            {
                LOG.error("Could not start GUI. Use -Dnogui=true for server environments.", e);
                userInteraction.alert(UserInteraction.Level.ERROR, "JMusicBot",
                        "Could not start GUI.\nUse -Dnogui=true for server environments.");
            }
        }
        
        CommandClient client = CommandFactory.createCommandClient(config, settings, bot);
        bot.setCommandClient(client);

        // Now that GUI/Logging is ready, initialize the player manager
        bot.getPlayerManager().init();

        // attempt to log in and start
        try
        {
            JDA jda = DiscordService.createJDA(config, bot, waiter, client, userInteraction);
            bot.setJDA(jda);

            // Web dashboard (off unless web.enabled and a password are set)
            com.jagrosh.jmusicbot.web.WebDashboard.startIfEnabled(bot);
            // Tell a staged-update launcher that this jar started fine, so it doesn't roll back
            Thread boot = new Thread(() ->
            {
                try
                {
                    jda.awaitReady();
                    com.jagrosh.jmusicbot.web.UpdateService.confirmBoot();
                }
                catch (InterruptedException ignored) { }
            }, "update-boot-confirm");
            boot.setDaemon(true);
            boot.start();
        }
        catch(IllegalArgumentException ex)
        {
            userInteraction.alert(UserInteraction.Level.ERROR, "JMusicBot",
                    "Invalid configuration. Check your token.\nConfig Location: " + config.getConfigLocation());
            System.exit(1);
        }
        catch(ErrorResponseException ex)
        {
            userInteraction.alert(UserInteraction.Level.ERROR, "JMusicBot", "Invalid response from Discord. Check your internet connection.");
            System.exit(1);
        }
        catch(Exception ex)
        {
            LOG.error("An unexpected error occurred during startup", ex);
            System.exit(1);
        }
    }
}
