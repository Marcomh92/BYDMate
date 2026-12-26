package com.whatsapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import java.io.File;

/**
 * Lab control, all extras are strings:
 * cmd=post  chat, sender, text, optional group;
 *           media=photo adds a picture (without text: WhatsApp's placeholder "Photo");
 *           media=voice stores a recording of `seconds` in the voice notes folder first, `files`
 *           times (default 1, 0 for none), and posts WhatsApp's voice message placeholder;
 * cmd=remove chat: the driver read it on the phone;
 * cmd=clear: remove all notifications and recordings.
 */
public final class LabSender extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                run(context.getApplicationContext(), intent);
            } catch (Exception error) {
                Log.e(LabChats.TAG, "LAB failed", error);
            } finally {
                pending.finish();
            }
        }).start();
    }

    private static void run(Context context, Intent intent) throws Exception {
        String chat = text(intent, "chat", "a");
        switch (text(intent, "cmd", "")) {
            case "post":
                post(context, intent, chat);
                break;
            case "remove":
                LabChats.remove(context, chat, "on-phone");
                break;
            case "clear":
                LabChats.clear(context);
                deleteAll(LabRecordings.folder(context));
                // The folder picker opens here, so it must exist.
                LabRecordings.folder(context).mkdirs();
                break;
            default:
                Log.w(LabChats.TAG, "LAB unknown command");
        }
    }

    private static void post(Context context, Intent intent, String chat) throws Exception {
        String media = text(intent, "media", "");
        String text = text(intent, "text", "");
        Uri picture = null;
        if (media.equals("photo")) {
            picture = LabPictures.create(context);
            text = text.isEmpty() ? "\uD83D\uDCF7 Photo" : "\uD83D\uDCF7 " + text;
        }
        if (media.equals("voice")) {
            int seconds = Integer.parseInt(text(intent, "seconds", "3"));
            int files = Integer.parseInt(text(intent, "files", "1"));
            for (int i = 0; i < files; i++) {
                LabRecordings.create(context, seconds);
            }
            text = String.format("\uD83C\uDFA4 Voice message (%d:%02d)", seconds / 60, seconds % 60);
        }
        LabChats.add(context, chat, intent.getStringExtra("group"), text(intent, "sender", "Anna"), text, picture);
    }

    private static String text(Intent intent, String name, String otherwise) {
        String value = intent.getStringExtra(name);
        return value == null ? otherwise : value;
    }

    private static void deleteAll(File folder) {
        File[] files = folder.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            deleteAll(file);
            file.delete();
        }
    }
}
