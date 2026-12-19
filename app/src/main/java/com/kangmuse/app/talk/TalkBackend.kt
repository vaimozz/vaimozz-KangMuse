package com.kangmuse.app.talk

/** A Muse Talk room server: Supabase ([TalkClient]) or a Telegram group ([TelegramTalkClient]). */
interface TalkBackend {
    val config: TalkClient.Config

    /** Joins the room and returns it. */
    suspend fun connect(): TalkClient.Room

    suspend fun refresh(): TalkClient.Room

    suspend fun send(text: String, replyTo: Long?, memberNames: List<String>): TalkClient.Room

    suspend fun toggleReaction(messageKey: String, emoji: String, currentlyMine: Boolean): TalkClient.Room

    suspend fun rename(name: String): TalkClient.Room

    /** Presence heartbeat. Best effort: never throws. */
    suspend fun touchLastSeen(room: TalkClient.Room)
}
