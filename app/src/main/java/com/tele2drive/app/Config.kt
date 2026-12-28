package com.tele2drive.app

object Config {
    // API_ID / API_HASH come from BuildConfig, filled by CI from https://tele2drive.github.io/api/get
    val API_ID: Int get() = BuildConfig.API_ID
    val API_HASH: String get() = BuildConfig.API_HASH

    const val CHANNEL_TITLE = "T2D"

    /** Telegram's limit is 2 GB per file. Parts are 1.99 GB (decimal). */
    const val PART_BYTES = 1_990_000_000L
    /** Upload chunk size. Smaller parts upload in parallel. Restore joins parts from the index, so old archives still work. */
    const val UPLOAD_PART_BYTES = 16L * 1024 * 1024
    /** Bot mode: Bot API parts are kept under 20 MB. Merged later by the user account. */
    const val BOT_PART_BYTES = 20_000_000L

    const val HINT_TEXT =
        "You can put T2D channel into archive, and pin it there (account is not affected by T2D at all!)."
}
