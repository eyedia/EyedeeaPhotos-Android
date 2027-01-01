package com.eyediatech.eyedeeaphotos

import android.content.Context
import android.util.AttributeSet
import androidx.mediarouter.app.MediaRouteButton

/** Cast button that lets the screen ask for local network access before the device list opens. */
class LocalNetworkCastButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : MediaRouteButton(context, attrs) {

    /** Returns true when the device list may open now. */
    var canShowDevices: () -> Boolean = { true }

    override fun showDialog(): Boolean = if (canShowDevices()) super.showDialog() else true
}
