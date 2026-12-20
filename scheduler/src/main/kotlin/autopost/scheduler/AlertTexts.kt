package autopost.scheduler

/** What the owner is told when a live send needs them (plain words; the bot and the log carry them). */
object AlertTexts {
    fun accountLimited(accountId: Long, detail: String) =
        "Telegram limited account $accountId ($detail). It is paused. Check it with @SpamBot in that account, then resume it in the app."

    fun groupForbidden(title: String, detail: String) =
        "The account can no longer post in \"$title\" ($detail). The group is paused; check it, then resume it in the app."

    fun mediaForbidden(title: String) =
        "\"$title\" does not allow photos. The post is held; decide in the app whether to send the words alone."

    fun sendFailed(title: String, detail: String) = "A post to \"$title\" could not be sent ($detail). It is held for you in the app."

    fun notConnected(title: String) =
        "A live post to \"$title\" is held: the account's Telegram session is not connected. Check the account, then plan it again."

    fun notConfirmed(title: String) =
        "A post to \"$title\" could not be confirmed in the chat. It is held; look in the group before planning it again."

    fun liveOff(title: String) =
        "A live post to \"$title\" is held: this install may not send for real right now. Check Settings, Setup, then plan it again."
}
