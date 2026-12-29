package com.eyediatech.eyedeeaphotos.api

/**
 * Lets only one request renew the sign-in when several need it at the same time.
 *
 * The server accepts a refresh token once. A second attempt with the same token is
 * refused, and the app would then sign the user out.
 */
class SingleTokenRefresh(
    private val currentToken: () -> String?,
    private val refresh: () -> Boolean
) {
    /**
     * @param usedToken the access token that expired or was refused
     * @return true when a newer access token is ready to use
     */
    @Synchronized
    fun refreshIfStillCurrent(usedToken: String?): Boolean {
        val current = currentToken()
        if (current != usedToken) {
            // Another request already renewed it, or the user signed out.
            return !current.isNullOrEmpty()
        }
        return refresh()
    }
}
