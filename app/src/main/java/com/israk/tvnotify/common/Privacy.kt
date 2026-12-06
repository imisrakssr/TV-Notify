package com.israk.tvnotify.common

/** Content & privacy rules, applied on the phone (so hidden data never leaves it) and again on the TV. */
object Privacy {
    private val KEYWORDS = Regex(
        "(?i)(otp|one[- ]?time|code|verif|passcode|password|\\bpin\\b|2fa|authenticat|login|sign[- ]?in|" +
            "কোড|ওটিপি|পাসওয়ার্ড|পিন)"
    )
    private val CODE = Regex("(?<![\\w])(\\d{4,8}|\\d{3}[- ]\\d{3})(?![\\w])")

    fun looksLikeOtp(s: String): Boolean = KEYWORDS.containsMatchIn(s) && CODE.containsMatchIn(s)

    fun maskCodes(s: String): String = CODE.replace(s) { m -> m.value.map { if (it.isDigit()) '•' else it }.joinToString("") }

    fun apply(n: Notif, content: Int, hideOtp: Boolean): Notif {
        var title = n.title
        var text = n.text
        if (hideOtp && !n.call && looksLikeOtp("$title $text")) {
            title = maskCodes(title)
            text = maskCodes(text)
        }
        when (content) {
            Proto.CONTENT_TITLE -> text = ""
            Proto.CONTENT_APP -> { title = if (n.call) "Incoming call" else n.app; text = "" }
        }
        return if (content == Proto.CONTENT_FULL && title == n.title && text == n.text) n
        else n.copy(title = title, text = text, avatar = if (content == Proto.CONTENT_APP) null else n.avatar)
    }
}
