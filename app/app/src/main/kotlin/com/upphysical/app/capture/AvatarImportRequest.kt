package com.upphysical.app.capture

/** Activity results may arrive before the screen resumes. Start only the successfully saved capture. */
internal class AvatarImportRequest {
    private var foreground = false
    private var waitingId: String? = null

    fun onForeground(active: Boolean): String? {
        foreground = active
        return takeReady()
    }

    fun onPublished(id: String): String? {
        waitingId = id
        return takeReady()
    }

    private fun takeReady(): String? =
        if (foreground) waitingId.also { waitingId = null } else null
}
