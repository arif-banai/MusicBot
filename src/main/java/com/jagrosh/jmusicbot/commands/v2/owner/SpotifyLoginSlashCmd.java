/*
 * Copyright 2026 Arif Banai (arif-banai)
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
package com.jagrosh.jmusicbot.commands.v2.owner;

import com.jagrosh.jdautilities.command.SlashCommand;
import com.jagrosh.jdautilities.command.SlashCommandEvent;
import com.jagrosh.jmusicbot.Bot;
import com.jagrosh.jmusicbot.commands.v2.OwnerSlashCommand;
import com.jagrosh.jmusicbot.listener.SpotifyLoginListener;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;

/**
 * {@code /spotify login} (bot owner only): opens the Spotify login popup form. Registered only
 * when Spotify and its login are both on. Discord shows it only to server admins by default
 * ({@link DefaultMemberPermissions#DISABLED}), and the owner is checked again when it runs and
 * when the form is submitted.
 *
 * @author Arif Banai (arif-banai)
 */
public class SpotifyLoginSlashCmd extends OwnerSlashCommand
{
    public SpotifyLoginSlashCmd(Bot bot)
    {
        super(bot);
        this.name = "spotify";
        this.help = "Spotify login commands";
        this.children = new SlashCommand[]{ new Login(bot) };
    }

    @Override
    public CommandData buildCommandData()
    {
        CommandData data = super.buildCommandData();
        data.setDefaultPermissions(DefaultMemberPermissions.DISABLED);
        return data;
    }

    @Override
    public void doOwnerCommand(SlashCommandEvent event)
    {
        // Discord only invokes the subcommand.
    }

    /**
     * {@code /spotify login}: opens the login form.
     */
    public static class Login extends OwnerSlashCommand
    {
        public Login(Bot bot)
        {
            super(bot);
            this.name = "login";
            this.help = "log the bot in to Spotify with an sp_dc cookie";
        }

        @Override
        public void doOwnerCommand(SlashCommandEvent event)
        {
            SpotifyLoginListener.openForm(bot, event);
        }
    }
}
