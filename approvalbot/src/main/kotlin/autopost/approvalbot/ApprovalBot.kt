package autopost.approvalbot

import autopost.core.data.AccountHealthRepository
import autopost.core.data.AccountRepository
import autopost.core.data.AuditLog
import autopost.core.data.BotPairing
import autopost.core.data.BotPreview
import autopost.core.data.BotRepository
import autopost.core.data.CatalogProduct
import autopost.core.data.DestinationRepository
import autopost.core.data.ProductRepository
import autopost.core.data.ReadyPostRepository
import autopost.core.data.RejectNote
import autopost.core.data.SettingsRepository
import autopost.core.data.TeamRepository
import autopost.core.domain.Action
import autopost.core.domain.BotButton
import autopost.core.domain.BotCommand
import autopost.core.domain.DailySummaryRule
import autopost.core.domain.Outcome
import autopost.core.domain.PairingCodes
import autopost.core.domain.PauseReason
import autopost.core.domain.Person
import autopost.core.domain.ProductState
import autopost.core.domain.ReadyPostState
import autopost.core.domain.Role
import autopost.core.domain.TeamPermissions
import autopost.pipeline.ReadyError
import autopost.pipeline.ReadyPostService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

/** The stores the bot reads and changes. */
class BotStores(
    val bot: BotRepository,
    val team: TeamRepository,
    val posts: ReadyPostRepository,
    val places: BotPlaces,
    val settings: SettingsRepository,
    val audit: AuditLog,
) {
    val destinations: DestinationRepository get() = places.destinations
    val accounts: AccountRepository get() = places.accounts
    val health: AccountHealthRepository get() = places.health
    val products: ProductRepository get() = places.products
}

/** What the bot can pause: every destination and account (Pause all), and a product (the failed-check alert). */
class BotPlaces(
    val destinations: DestinationRepository,
    val accounts: AccountRepository,
    val health: AccountHealthRepository,
    val products: ProductRepository,
)

/** What the Settings screen shows about the bot. */
sealed interface BotStatus {
    data object Off : BotStatus

    data class Running(val username: String) : BotStatus

    /** The token was refused: the bot waits until a new one is saved. */
    data object BadToken : BotStatus

    data class Problem(val kind: String) : BotStatus
}

/**
 * The approval bot (PLAN.md Sprint 9). It answers only paired people, in a private chat; anyone else gets no reply at
 * all. Each press finds the person again and goes through the Sprint 8 permission table and the queue's own checks, so
 * switching a member off or unpairing them stops their buttons at once. Post buttons carry the post's content hash and
 * work only while that exact post still waits. Messages are plain text.
 */
@Suppress("TooManyFunctions") // One function per command, button and alert.
class ApprovalBot(
    rawApi: BotApi,
    private val stores: BotStores,
    private val queue: ReadyPostService,
    private val codes: PairingCodes,
    private val clock: Clock,
    private val log: (String) -> Unit = {},
) {
    /** Every call goes through one pace: after Telegram asks for a wait, nothing is sent until it is over (guardrail 3). */
    private val api = PacedBotApi(rawApi, clock)
    private val bot = stores.bot
    private val team = stores.team
    private val _status = MutableStateFlow<BotStatus>(BotStatus.Off)
    val status: StateFlow<BotStatus> = _status.asStateFlow()

    /** An edit in progress: the person sends the new words, then the same words in English. */
    private data class PendingEdit(val postId: Long, val hash: String, val words: String?, val until: Instant)

    private val edits = ConcurrentHashMap<Long, PendingEdit>()

    /** A code for [personId] to send to the bot within 10 minutes. Only the owner makes codes (Settings). */
    fun pairingCode(personId: String): String = codes.issue(personId, clock.instant())

    /** Forgets anything in progress for a Telegram user, for example when the owner unpairs them in Settings. */
    fun forget(telegramUserId: Long) {
        edits.remove(telegramUserId)
    }

    /**
     * Polls, handles each update and runs the alerts once a minute, until the coroutine is cancelled. Messages that
     * arrived before the bot started are skipped (old pairing tries must not count against new codes); button presses
     * from then are still handled, and each is checked as usual.
     */
    suspend fun run() {
        var offset = 0L
        var started = false
        var lastRound = Instant.EPOCH
        while (currentCoroutineContext().isActive) {
            offset = guarded(offset) { pollOnce(offset, backlog = !started) }
            started = true
            if (Duration.between(lastRound, clock.instant()) >= ROUND) {
                lastRound = clock.instant()
                guarded(Unit) { round() }
            }
        }
    }

    /**
     * One step of the loop. Nothing it throws stops the bot: the error is logged by kind only (never its message, which
     * could hold an address with the token), shown as a problem in Settings, and the bot waits and goes on.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> guarded(fallback: T, step: suspend () -> T): T = try {
        step()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Bot step failed: ${e::class.simpleName}")
        _status.value = BotStatus.Problem(e::class.simpleName.orEmpty())
        delay(PROBLEM_WAIT_MS)
        fallback
    }

    /** One long poll; returns the next offset. */
    private suspend fun pollOnce(offset: Long, backlog: Boolean): Long {
        var next = offset
        when (val r = api.updates(offset, if (backlog) 0 else POLL_SECONDS)) {
            is Outcome.Ok -> {
                if (_status.value !is BotStatus.Running) (api.me() as? Outcome.Ok)?.let { _status.value = BotStatus.Running(it.value) }
                for (u in r.value) {
                    next = maxOf(next, u.updateId + 1)
                    if (!backlog || u.message == null) handleSafely(u)
                }
            }
            is Outcome.Err -> waitAfter(r.error)
        }
        return next
    }

    /** One round of alerts: new previews, old buttons taken away, the failed-check alert and the owner's summary. */
    suspend fun round() {
        clearDecided()
        sendWaitingPreviews()
        sendFailedCheckAlerts()
        sendDailySummaryIfDue()
    }

    @Suppress("TooGenericExceptionCaught") // One bad update must not stop the bot; it is logged and the next one runs.
    private suspend fun handleSafely(update: BotUpdate) {
        try {
            handle(update)
        } catch (e: Exception) {
            log("Bot update not handled: ${e::class.simpleName}")
        }
    }

    private suspend fun waitAfter(error: BotError) {
        when (error) {
            is BotError.TooFast -> delay(maxOf(1, error.retryAfterSeconds) * MS) // Telegram's wait, in full (guardrail 3).
            BotError.Unauthorized, BotError.NoToken -> {
                _status.value = BotStatus.BadToken
                delay(BAD_TOKEN_WAIT_MS)
            }
            else -> {
                _status.value = BotStatus.Problem(kindOf(error))
                delay(PROBLEM_WAIT_MS)
            }
        }
    }

    suspend fun handle(update: BotUpdate) {
        update.message?.let { handleMessage(it) }
        update.press?.let { handlePress(it) }
    }

    // ---- people

    /** The paired, active person behind a Telegram user, or null: then the bot says nothing at all. */
    private fun personOf(userId: Long): Pair<BotPairing, Person>? {
        val pairing = bot.byUser(userId) ?: return null
        return person(pairing.personId)?.let { pairing to it }
    }

    private fun person(personId: String): Person? = if (personId == Person.OWNER_ID) {
        Person.owner()
    } else {
        personId.removePrefix("member:").toLongOrNull()?.let { team.member(it) }?.takeIf { it.active }?.asPerson()
    }

    private fun can(person: Person, action: Action) = TeamPermissions.allows(person, action, team.overrides())

    // ---- messages

    private suspend fun handleMessage(m: BotMessage) {
        val from = m.from ?: return
        if (!m.privateChat || from.isBot) return
        val text = m.text ?: return
        val command = BotCommand.parse(text)
        val paired = personOf(from.id)
        if (paired == null) {
            // Unpaired: only a good code gets an answer. Anything else, including a wrong code, gets none.
            if (command is BotCommand.Pair) pairWith(command.code, from.id, m.chatId)
            return
        }
        val (pairing, person) = paired
        val pending = edits[from.id]?.takeIf { it.until > clock.instant() }
        when {
            command is BotCommand.Words && pending != null -> continueEdit(pairing, person, pending, command.text)
            command is BotCommand.Words -> reply(pairing, BotStrings["help"])
            else -> runCommand(command, pairing, person)
        }
    }

    private suspend fun pairWith(code: String, userId: Long, chatId: Long) {
        val personId = codes.redeem(code, userId, clock.instant()) ?: return
        val person = person(personId) ?: return
        bot.pair(personId, userId, chatId, actor = personId)
        api.sendText(chatId, BotStrings.format("paired", person.name))
        log("Bot paired with $personId")
    }

    private suspend fun runCommand(command: BotCommand, pairing: BotPairing, person: Person) {
        when (command) {
            is BotCommand.Pair -> reply(pairing, BotStrings["alreadyPaired"])
            BotCommand.Queue -> {
                // Previews already sent are not sent again; the answer is about the queue, not about this send.
                if (queue.queue(
                        person,
                    ).isEmpty()
                ) {
                    reply(pairing, BotStrings["queue.empty"])
                } else {
                    sendWaitingPreviews(only = pairing, force = true)
                }
            }
            BotCommand.PauseAll -> pauseAll(pairing, person)
            BotCommand.Summary -> if (person.role == Role.OWNER) sendSummary(pairing) else reply(pairing, BotStrings["ownerOnly"])
            BotCommand.Unpair -> {
                bot.unpair(pairing.personId, person.id)
                edits.remove(pairing.telegramUserId)
                api.sendText(pairing.chatId, BotStrings["unpaired"])
            }
            BotCommand.Cancel -> {
                edits.remove(pairing.telegramUserId)
                reply(pairing, BotStrings["cancelled"])
            }
            BotCommand.Help, is BotCommand.Words -> reply(pairing, BotStrings["help"])
        }
    }

    /** Pause all: every destination and every account, as an owner pause. Resuming is done in the app, one by one. */
    private suspend fun pauseAll(pairing: BotPairing, person: Person) {
        if (!can(person, Action.PAUSE)) {
            reply(pairing, BotStrings["notAllowed"])
            return
        }
        val destinations = stores.destinations.list().filter { it.pause == null }
        destinations.forEach { stores.destinations.pause(it.id, person.id) }
        val accounts = stores.accounts.all()
        accounts.forEach { stores.health.pause(it.id, PauseReason.OWNER, person.id) }
        reply(pairing, BotStrings.format("pausedAll", destinations.size, accounts.size))
    }

    private suspend fun continueEdit(pairing: BotPairing, person: Person, pending: PendingEdit, text: String) {
        val userId = pairing.telegramUserId
        if (pending.words == null) {
            edits[userId] = pending.copy(words = text)
            reply(pairing, BotStrings["edit.askEnglish"])
            return
        }
        edits.remove(userId)
        val post = stores.posts.byId(pending.postId)
        if (post == null || post.state != ReadyPostState.WAITING || BotButton.hashOf(post.contentHash) != pending.hash) {
            reply(pairing, BotStrings["stale"])
            return
        }
        reply(pairing, describe(queue.edit(post.id, person, pending.words, text)))
    }

    // ---- presses

    private suspend fun handlePress(p: BotPress) {
        if (p.from.isBot) return
        val (pairing, person) = personOf(p.from.id) ?: return
        // Buttons work only in the person's own chat with the bot, never in a group.
        if (p.chatId != pairing.chatId) return
        when (val button = p.data?.let(BotButton::parse)) {
            null -> api.answer(p.id, BotStrings["unknownButton"])
            is BotButton.Approve -> onPost(p, button.postId, button.hash) { api.answer(p.id, describe(queue.approve(it, person))) }
            is BotButton.Reject -> onPost(p, button.postId, button.hash) { postId ->
                if (can(person, Action.REJECT)) {
                    api.answer(p.id)
                    api.sendText(pairing.chatId, BotStrings["reject.why"], BotKeys.reasons(postId, button.hash))
                } else {
                    api.answer(p.id, BotStrings["notAllowed"])
                }
            }
            is BotButton.RejectBecause -> onPost(p, button.postId, button.hash) {
                api.answer(p.id, describe(queue.reject(it, person, RejectNote(button.reason))))
                clearKeys(p)
            }
            is BotButton.Edit -> onPost(p, button.postId, button.hash) { postId ->
                if (can(person, Action.EDIT)) {
                    edits[pairing.telegramUserId] = PendingEdit(postId, button.hash, null, clock.instant().plus(EDIT_TIME))
                    api.answer(p.id)
                    reply(pairing, BotStrings["edit.askWords"])
                } else {
                    api.answer(p.id, BotStrings["notAllowed"])
                }
            }
            is BotButton.KeepPosting, is BotButton.PauseProduct, is BotButton.ArchiveProduct -> handleProductButton(p, person, button)
        }
    }

    private suspend fun handleProductButton(p: BotPress, person: Person, button: BotButton) {
        when (button) {
            is BotButton.KeepPosting -> onProduct(p, person, ProductPress(button.productId, button.day, Action.PAUSE)) {
                stores.audit.append(person.id, "product.kept_posting", "product:$it")
                BotStrings["product.kept"]
            }
            is BotButton.PauseProduct -> onProduct(p, person, ProductPress(button.productId, button.day, Action.PAUSE)) {
                stores.products.pausePosting(it, person.id)
                // Its waiting and approved posts go at once, not at the next refresh.
                queue.refreshProduct(it, person.id)
                BotStrings["product.paused"]
            }
            is BotButton.ArchiveProduct -> onProduct(p, person, ProductPress(button.productId, button.day, Action.MANAGE_PRODUCTS)) {
                val archived = stores.products.archive(it, person.id)
                if (archived) queue.refreshProduct(it, person.id)
                if (archived) BotStrings["product.archived"] else BotStrings["stale"]
            }
            else -> Unit
        }
    }

    /** A post button works only while that exact post waits; otherwise its buttons go and nothing is decided. */
    private suspend fun onPost(p: BotPress, postId: Long, hash: String, act: suspend (Long) -> Unit) {
        val post = stores.posts.byId(postId)
        if (post == null || post.state != ReadyPostState.WAITING || BotButton.hashOf(post.contentHash) != hash) {
            api.answer(p.id, BotStrings["stale"])
            clearKeys(p)
            return
        }
        act(postId)
        clearDecided()
    }

    private class ProductPress(val productId: Long, val day: Long, val action: Action)

    /** A product button works for those allowed, within their product types, and only for a few days after the alert. */
    private suspend fun onProduct(p: BotPress, person: Person, press: ProductPress, act: (Long) -> String) {
        val product = stores.products.product(press.productId)
        val today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
        when {
            product == null || today - press.day > BotButton.PRODUCT_BUTTON_DAYS || press.day > today -> {
                api.answer(p.id, BotStrings["stale"])
                clearKeys(p)
            }
            !can(person, press.action) -> api.answer(p.id, BotStrings["notAllowed"])
            !person.scope.coversProduct(product.productType) -> api.answer(p.id, BotStrings["refusal.OUT_OF_SCOPE"])
            else -> {
                api.answer(p.id, act(press.productId))
                clearKeys(p)
            }
        }
    }

    private suspend fun clearKeys(p: BotPress) {
        val chat = p.chatId ?: return
        val message = p.messageId ?: return
        api.setKeys(chat, message, emptyList())
    }

    // ---- previews and alerts

    /**
     * Sends a preview of each waiting post to each paired person who may see it and has alerts on, once per post. Returns
     * how many were sent. [force] sends to [only] even with alerts off (the /queue command).
     */
    suspend fun sendWaitingPreviews(only: BotPairing? = null, force: Boolean = false): Int {
        var sent = 0
        val pairings = (only?.let { listOf(it) } ?: bot.pairings()).filter { it.alerts || force }
        for ((pairing, person) in pairings.mapNotNull { p -> person(p.personId)?.let { p to it } }) {
            val waiting = queue.queue(person).filter { bot.preview(it.post.id, pairing.telegramUserId) == null }.take(PREVIEWS_PER_ROUND)
            val delivered = waiting.takeWhile { sendPreview(pairing, person, it.post.id) }.size
            sent += delivered
            // Telegram asked for a wait, or the token is bad: stop this round.
            if (delivered < waiting.size) break
        }
        return sent
    }

    /**
     * The post as it would go out (the real photo with its caption, or the text), with the buttons, then the details. The
     * preview is recorded as soon as the first message is sent, so a failure on the details never sends the post twice.
     */
    private suspend fun sendPreview(pairing: BotPairing, person: Person, postId: Long): Boolean {
        val preview = (queue.preview(postId, person) as? Outcome.Ok)?.value ?: return true
        val telegram = BotTexts.telegramText(preview)
        val keys = BotKeys.forPost(
            preview.post.id,
            BotButton.hashOf(preview.post.contentHash),
            can(person, Action.APPROVE),
            can(person, Action.REJECT),
            can(person, Action.EDIT),
        )
        val image = preview.image?.takeIf { it.toFile().isFile }
        val first =
            image?.let { api.sendPhoto(pairing.chatId, it, BotTexts.caption(telegram), keys) }
                ?: api.sendText(pairing.chatId, telegram, keys)
        return when (first) {
            is Outcome.Err -> keepGoing(first.error)
            is Outcome.Ok -> {
                bot.addPreview(BotPreview(postId, pairing.telegramUserId, pairing.chatId, first.value))
                // The details are a help; if they fail the post and its buttons are already there.
                api.sendText(pairing.chatId, BotTexts.details(preview))
                true
            }
        }
    }

    /** Takes the buttons off every preview whose post was decided or replaced. */
    suspend fun clearDecided() {
        val decided = bot.previews().filter { p -> stores.posts.byId(p.readyPostId)?.state != ReadyPostState.WAITING }
        for (p in decided) {
            val done = when (val r = api.setKeys(p.chatId, p.messageId, emptyList())) {
                is Outcome.Ok -> true
                // A message deleted or a person who blocked the bot: nothing more can be done for it.
                is Outcome.Err -> keepGoing(r.error).also { goOn -> if (!goOn) return }
            }
            // The record stays until the buttons are really gone, so the next round tries again.
            if (done) bot.removePreview(p.readyPostId, p.telegramUserId)
        }
    }

    /**
     * Once a day per product: checks failed for 24 hours. Keep posting, Pause or Archive, for those allowed and whose
     * product types cover it. A product counts as alerted only once someone got the alert.
     */
    suspend fun sendFailedCheckAlerts() {
        val due = stores.products.dueForFailedCheckAlert()
        if (due.isEmpty()) return
        val receivers = bot.pairings().filter { it.alerts }
            .mapNotNull { p -> person(p.personId)?.takeIf { can(it, Action.PAUSE) }?.let { p to it } }
        val today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
        for (product in due) {
            val delivered = alertProduct(product, receivers.filter { it.second.scope.coversProduct(product.productType) }, today)
                ?: return // Telegram asked for a wait, or the bot cannot reach it: the rest wait for the next round.
            if (delivered) stores.products.markAlerted(product.id)
        }
    }

    /** Sends one product's alert to each receiver: true if someone got it, false if nobody did, null to stop the round. */
    private suspend fun alertProduct(product: CatalogProduct, receivers: List<Pair<BotPairing, Person>>, today: Long): Boolean? {
        var delivered = false
        for ((pairing, person) in receivers) {
            val sent = api.sendText(
                pairing.chatId,
                BotStrings.format("product.failed", product.title, BotStrings["productState.${product.state.name}"]),
                BotKeys.forProduct(product.id, today, archive = can(person, Action.MANAGE_PRODUCTS)),
            )
            when (sent) {
                is Outcome.Ok -> delivered = true
                is Outcome.Err -> if (!keepGoing(sent.error)) return null
            }
        }
        return delivered
    }

    /** Tells the owner, if paired, about something that needs them now (a limited account, a held send). */
    suspend fun alertOwner(text: String): Boolean {
        val owner = bot.byPerson(Person.OWNER_ID) ?: return false
        return api.sendText(owner.chatId, text) is Outcome.Ok
    }

    suspend fun sendDailySummaryIfDue() {
        val owner = bot.byPerson(Person.OWNER_ID) ?: return
        val zone = stores.settings.get(ZONE_SETTING)?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC
        val last = stores.settings.get(SUMMARY_SETTING)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        if (!DailySummaryRule.isDue(last, clock.instant(), zone)) return
        if (sendSummary(owner)) stores.settings.set(SUMMARY_SETTING, clock.instant().atZone(zone).toLocalDate().toString(), "approval-bot")
    }

    private suspend fun sendSummary(owner: BotPairing): Boolean {
        val destinations = stores.destinations.list()
        val text = BotStrings.format(
            "summary",
            stores.posts.waiting().size,
            destinations.count { it.pause != null },
            destinations.size,
            stores.health.cards().count { it.pause != null },
            stores.products.products().count { it.state != ProductState.ACTIVE && it.state != ProductState.ARCHIVED },
        )
        return api.sendText(owner.chatId, text) is Outcome.Ok
    }

    private suspend fun reply(pairing: BotPairing, text: String) {
        api.sendText(pairing.chatId, text)
    }

    /** False stops the round: Telegram asked for a wait, or the token is bad. A person who blocked the bot is skipped. */
    private fun keepGoing(error: BotError): Boolean = when (error) {
        BotError.Blocked -> true
        is BotError.Api -> true
        else -> false
    }

    private fun describe(result: Outcome<*, ReadyError>): String = when (result) {
        is Outcome.Ok -> BotStrings["done"]
        is Outcome.Err -> when (val e = result.error) {
            is ReadyError.Refused -> BotStrings["refusal.${e.refusal.name}"]
            is ReadyError.AlreadyDecided -> BotStrings["stale"]
            ReadyError.OutOfDate, ReadyError.NotFound -> BotStrings["stale"]
            is ReadyError.Blocked -> BotStrings.format("blocked", e.warnings.joinToString("; ") { BotStrings["warning.${it.name}"] })
            ReadyError.RedraftNeedsWordsReason -> BotStrings["stale"]
            is ReadyError.Words -> BotStrings["edit.badWords"]
            ReadyError.ProductNotPostable -> BotStrings["notPostable"]
        }
    }

    private fun kindOf(error: BotError): String = when (error) {
        is BotError.Network -> "network"
        is BotError.Api -> "telegram ${error.code}"
        else -> error::class.simpleName.orEmpty()
    }

    companion object {
        const val POLL_SECONDS: Int = 25
        const val PREVIEWS_PER_ROUND: Int = 10
        val ROUND: Duration = Duration.ofMinutes(1)
        val EDIT_TIME: Duration = Duration.ofMinutes(15)
        const val ZONE_SETTING: String = "defaults.time_zone"
        const val SUMMARY_SETTING: String = "bot.summary_last_date"
        private const val MS = 1_000L
        private const val BAD_TOKEN_WAIT_MS = 60_000L
        private const val PROBLEM_WAIT_MS = 10_000L
    }
}
