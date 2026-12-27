// Copyright (c) 2026 William Mongan
// SPDX-License-Identifier: MIT
package dev.lodestone.companion.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import dev.lodestone.companion.MainActivity
import dev.lodestone.companion.protocol.AprsMessage

/**
 * Android notifications for inbound APRS messages. Tapping one opens the app; the Reply action takes
 * typed text and sends it through the same message path as the Messages screen (see [replyHandler]).
 */
class MessageNotifications(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(NotificationManager::class.java)

    fun post(m: AprsMessage) {
        // Android 13+ drops a post when the user refused the permission; say so here instead of relying on that.
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Radio messages", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // RemoteInput needs a mutable PendingIntent so Android can add the typed text.
        val replyIntent = PendingIntent.getBroadcast(
            app, m.peer.hashCode(), Intent(app, ReplyReceiver::class.java).putExtra(EXTRA_PEER, m.peer),
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
        )
        val reply = NotificationCompat.Action.Builder(android.R.drawable.ic_menu_send, "Reply", replyIntent)
            .addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Reply to ${m.peer}").build())
            .setAllowGeneratedReplies(false)
            .build()
        val n = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle(m.peer)
            .setContentText(m.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(m.text))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(reply)
            .build()
        manager.notify(m.peer, ID, n)
    }

    fun clear(peer: String) = manager.cancel(peer, ID)

    companion object {
        const val CHANNEL = "radio-messages"
        const val ID = 1001
        const val KEY_REPLY = "reply"
        const val EXTRA_PEER = "peer"

        /** Set by the view model while a session exists: sends [text] to [peer] like the Messages screen does. */
        @Volatile var replyHandler: ((peer: String, text: String) -> Unit)? = null
    }
}

/** Receives the quick-reply text from a message notification. Not exported: only our own PendingIntent reaches it. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val peer = intent.getStringExtra(MessageNotifications.EXTRA_PEER) ?: return
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(MessageNotifications.KEY_REPLY)?.toString()?.trim()
        if (text.isNullOrEmpty()) return
        // No live session (the app was closed): leave the notification so the user can open the app instead.
        val handler = MessageNotifications.replyHandler ?: return
        handler(peer, text)
        MessageNotifications(context).clear(peer)
    }
}
