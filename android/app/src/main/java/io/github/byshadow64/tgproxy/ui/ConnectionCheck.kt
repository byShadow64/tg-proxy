package io.github.byshadow64.tgproxy.ui

import io.github.byshadow64.tgproxy.R
import io.github.byshadow64.tgproxy.core.LocalConnectionCheck.Result

enum class ConnectionCheck(val message: Int) {
    RUNNING(R.string.check_running),
    STOPPED(R.string.check_stopped),
    OFFLINE(R.string.check_offline),
    LOCAL(R.string.check_local),
    CHAT_FAILED(R.string.check_chat),
    MEDIA_FAILED(R.string.check_media),
    NO_REPLY(R.string.check_no_reply),
    HELPER(R.string.check_helper),
    HELPER_CONNECT(R.string.check_helper_connect),
    HELPER_TLS(R.string.check_helper_tls),
    HELPER_ACCESS(R.string.check_helper_access),
    PASSED(R.string.check_passed);

    companion object {
        fun result(chat: Result, media: Result, helperOnly: Boolean): ConnectionCheck? = when {
            chat == Result.CANCELLED || media == Result.CANCELLED -> null
            chat == Result.REPLY && media == Result.REPLY -> PASSED
            chat == Result.LOCAL_UNAVAILABLE || media == Result.LOCAL_UNAVAILABLE -> LOCAL
            chat == Result.REPLY -> MEDIA_FAILED
            media == Result.REPLY -> CHAT_FAILED
            helperOnly && chat == media -> when (chat) {
                Result.HELPER_CONNECT -> HELPER_CONNECT
                Result.HELPER_TLS -> HELPER_TLS
                Result.HELPER_ACCESS -> HELPER_ACCESS
                else -> HELPER
            }
            helperOnly -> HELPER
            else -> NO_REPLY
        }
    }
}
