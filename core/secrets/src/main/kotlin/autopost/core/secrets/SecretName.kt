package autopost.core.secrets

/** Name of a stored secret. Also its file name, so only safe characters are allowed. */
@JvmInline
value class SecretName(val value: String) {
    init {
        require(PATTERN.matches(value)) { "Secret names use a-z, 0-9, dot, dash and underscore only." }
    }

    override fun toString(): String = value

    companion object {
        private val PATTERN = Regex("[a-z0-9][a-z0-9._-]{0,63}")

        // Every secret the app keeps (CLAUDE.md guardrail 11). Add new ones here.
        val DATABASE_KEY = SecretName("database.key")
        val TELEGRAM_API_ID = SecretName("telegram.api_id")
        val TELEGRAM_API_HASH = SecretName("telegram.api_hash")
        val APPROVAL_BOT_TOKEN = SecretName("approvalbot.token")
        val META_PAGE_TOKEN = SecretName("meta.page_token")
        val BACKUP_PASSWORD = SecretName("backup.password")

        fun tdlibDatabaseKey(accountId: Long): SecretName = SecretName("tdlib.$accountId.db_key")

        fun cloudAiKey(provider: String): SecretName = SecretName("ai.${provider.lowercase()}.key")
    }
}
