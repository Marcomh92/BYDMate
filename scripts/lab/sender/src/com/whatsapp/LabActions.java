package com.whatsapp;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** Receives what the phone app does with the notification actions: reply and mark as read. */
public final class LabActions extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String chat = String.valueOf(intent.getStringExtra("chat"));
        if ("read".equals(intent.getAction())) {
            LabChats.remove(context, chat, "marked-read");
            return;
        }
        Bundle results = RemoteInput.getResultsFromIntent(intent);
        CharSequence text = results == null ? null : results.getCharSequence(LabChats.REPLY_KEY);
        LabChats.reply(context, chat, String.valueOf(text));
    }
}
