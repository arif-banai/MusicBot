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
package com.jagrosh.jmusicbot.testutil.audio;

import com.sedmelluq.discord.lavaplayer.source.AudioSourceManager;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.BaseAudioTrack;
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A real lavaplayer track (user data and clones behave as in production) from a named fake
 * source, such as "youtube". Playing it produces no audio and never ends by itself.
 *
 * @author Arif Banai (arif-banai)
 */
public final class FakeSourceTrack extends BaseAudioTrack
{
    private final AudioSourceManager source;

    public FakeSourceTrack(AudioTrackInfo info, AudioSourceManager source)
    {
        super(info);
        this.source = source;
    }

    /**
     * @return a YouTube-looking track for the video id, from a source named "youtube"
     */
    public static FakeSourceTrack youtube(String videoId, String title, String channel, long lengthMs)
    {
        AudioSourceManager source = mock(AudioSourceManager.class);
        when(source.getSourceName()).thenReturn("youtube");
        return new FakeSourceTrack(new AudioTrackInfo(title, channel, lengthMs, videoId, false,
                "https://www.youtube.com/watch?v=" + videoId), source);
    }

    @Override
    public void process(LocalAudioTrackExecutor executor)
    {
        // no audio
    }

    @Override
    protected AudioTrack makeShallowClone()
    {
        return new FakeSourceTrack(trackInfo, source);
    }

    @Override
    public AudioSourceManager getSourceManager()
    {
        return source;
    }
}
