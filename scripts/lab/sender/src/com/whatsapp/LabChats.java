package com.whatsapp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The unread messages of each made-up chat, shown as MessagingStyle notifications like WhatsApp's. */
final class LabChats {
    static final String TAG = "LabSender";
    static final String REPLY_KEY = "lab_reply";
    private static final String CHANNEL = "messages";
    private static final Map<String, Chat> CHATS = new LinkedHashMap<>();

    private LabChats() {
    }

    static final class Chat {
        final String id;
        final String group;
        final List<Notification.MessagingStyle.Message> messages = new ArrayList<>();

        Chat(String id, String group) {
            this.id = id;
            this.group = group;
        }
    }

    static synchronized void add(Context context, String id, String group, String sender, String text, Uri picture) {
        Chat chat = CHATS.computeIfAbsent(id, key -> new Chat(key, group));
        Person person = new Person.Builder().setName(sender).setKey("lab-" + id + "-" + sender).build();
        Notification.MessagingStyle.Message message =
            new Notification.MessagingStyle.Message(text, System.currentTimeMillis(), person);
        if (picture != null) {
            message.setData("image/jpeg", picture);
        }
        chat.messages.add(message);
        show(context, chat, false);
        Log.i(TAG, "LAB posted chat=" + id + " count=" + chat.messages.size() + " chars=" + text.length());
    }

    /** The driver's reply joins the chat, and the notification is refreshed without a sound. */
    static synchronized void reply(Context context, String id, String text) {
        Log.i(TAG, "LAB reply chat=" + id + " text=" + text);
        Chat chat = CHATS.get(id);
        if (chat == null) {
            return;
        }
        chat.messages.add(new Notification.MessagingStyle.Message(text, System.currentTimeMillis(), (Person) null));
        show(context, chat, true);
    }

    /** The chat was read or removed on the phone. */
    static synchronized void remove(Context context, String id, String why) {
        Log.i(TAG, "LAB removed chat=" + id + " why=" + why);
        CHATS.remove(id);
        manager(context).cancel(id, 1);
    }

    static synchronized void clear(Context context) {
        CHATS.clear();
        manager(context).cancelAll();
        Log.i(TAG, "LAB cleared");
    }

    private static NotificationManager manager(Context context) {
        return context.getSystemService(NotificationManager.class);
    }

    private static void show(Context context, Chat chat, boolean isSilent) {
        manager(context).createNotificationChannel(
            new NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH));
        Notification.MessagingStyle style =
            new Notification.MessagingStyle(new Person.Builder().setName("You").setKey("lab-me").build());
        if (chat.group != null) {
            style.setConversationTitle(chat.group).setGroupConversation(true);
        }
        for (Notification.MessagingStyle.Message message : chat.messages) {
            style.addMessage(message);
        }
        RemoteInput input = new RemoteInput.Builder(REPLY_KEY).setLabel("Reply").build();
        Notification.Action reply = new Notification.Action.Builder(null, "Reply", action(context, chat.id, true))
            .addRemoteInput(input)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .build();
        Notification.Action read = new Notification.Action.Builder(null, "Mark as read", action(context, chat.id, false))
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .build();
        Notification notification = new Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setShortcutId("lab-" + chat.id)
            .setStyle(style)
            .setOnlyAlertOnce(isSilent)
            .addAction(reply)
            .addAction(read)
            .build();
        manager(context).notify(chat.id, 1, notification);
    }

    private static PendingIntent action(Context context, String id, boolean isReply) {
        Intent intent = new Intent(context, LabActions.class)
            .setAction(isReply ? "reply" : "read")
            .setData(Uri.parse("lab:" + id))
            .putExtra("chat", id);
        int mutability = isReply ? PendingIntent.FLAG_MUTABLE : PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | mutability);
    }
}
