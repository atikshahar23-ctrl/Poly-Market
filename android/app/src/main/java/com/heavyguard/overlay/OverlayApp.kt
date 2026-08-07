package com.heavyguard.overlay

import android.app.Application
import com.heavyguard.overlay.data.ApiClient
import com.heavyguard.overlay.data.OverlayRepository
import com.heavyguard.overlay.data.Prefs

class OverlayApp : Application() {
    override fun onCreate() {
        super.onCreate()
        OverlayRepository.attach(
            ApiClient(
                baseUrl = { Prefs.apiBase(this) },
                // Wire this to Clerk's session token once sign-in is added;
                // the API accepts the same bearer the web app sends.
                tokenProvider = { null },
            )
        )
    }
}
