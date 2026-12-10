package com.github.damontecres.wholphin.plex

/**
 * Access to the Plex account a Plex server in the app was signed in with
 */
object PlexAccounts {
    /**
     * The plex.tv account token for a server saved in the app, or null if it isn't a Plex server.
     * Servers added before the account token was saved fall back to the server token, which is the same for owned servers.
     */
    fun accountToken(serverUrl: String?): String? {
        val base = PlexUrls.realBaseUrl(serverUrl) ?: return null
        val store = PlexJellyfinShim.instance?.store ?: return null
        return store.accountTokenFor(base) ?: PlexSessionCache.tokens[base] ?: store.tokenFor(base)
    }
}
