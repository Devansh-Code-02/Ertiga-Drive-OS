package com.ertiga.headunit;

import android.app.Notification;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.content.ComponentName;
import android.content.Context;

import java.util.List;

/**
 * Optional NotificationListenerService that reads active media session metadata
 * (Spotify, YouTube Music, JioSaavn, Gaana, Apple Music, local players).
 * Degrades silently if the user has not enabled Notification Access.
 */
public class MediaListenerService extends NotificationListenerService {

    public static volatile String currentTitle = "";
    public static volatile String currentArtist = "";
    public static volatile String currentAlbum = "";
    public static volatile String currentApp = "";
    public static volatile boolean isPlaying = false;
    public static volatile long durationMs = 0L;
    public static volatile long positionMs = 0L;
    public static volatile MediaListenerCallback callback = null;

    public interface MediaListenerCallback {
        void onMediaChanged();
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        pollActiveMediaSession(this);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        try {
            Notification n = sbn.getNotification();
            if (n != null && n.extras != null) {
                Bundle extras = n.extras;
                String cat = n.category;
                if (Notification.CATEGORY_TRANSPORT.equals(cat) ||
                        extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) {
                    pollActiveMediaSession(this);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        pollActiveMediaSession(this);
    }

    public static void pollActiveMediaSession(Context context) {
        try {
            MediaSessionManager msm = (MediaSessionManager)
                    context.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return;
            ComponentName cn = new ComponentName(context, MediaListenerService.class);
            List<MediaController> controllers = msm.getActiveSessions(cn);
            if (controllers == null || controllers.isEmpty()) {
                return;
            }
            MediaController chosen = controllers.get(0);
            for (MediaController mc : controllers) {
                PlaybackState ps = mc.getPlaybackState();
                if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) {
                    chosen = mc;
                    break;
                }
            }
            MediaMetadata meta = chosen.getMetadata();
            PlaybackState ps = chosen.getPlaybackState();
            if (meta != null) {
                String t = meta.getString(MediaMetadata.METADATA_KEY_TITLE);
                String a = meta.getString(MediaMetadata.METADATA_KEY_ARTIST);
                String al = meta.getString(MediaMetadata.METADATA_KEY_ALBUM);
                if (t != null && !t.isEmpty()) currentTitle = t;
                if (a != null) currentArtist = a;
                if (al != null) currentAlbum = al;
                durationMs = meta.getLong(MediaMetadata.METADATA_KEY_DURATION);
            }
            currentApp = chosen.getPackageName() != null ? chosen.getPackageName() : "";
            if (ps != null) {
                isPlaying = ps.getState() == PlaybackState.STATE_PLAYING;
                positionMs = Math.max(0L, ps.getPosition());
            }
            if (callback != null) {
                callback.onMediaChanged();
            }
        } catch (SecurityException ignored) {
            // Notification listener permission not granted yet — safe no-op
        } catch (Throwable ignored) {
        }
    }
}
