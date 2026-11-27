package com.sora.geysermobile

import android.app.Application
import com.sora.geysermobile.data.Store
import com.sora.geysermobile.runtime.RuntimeManager

/**
 * Process-wide singletons. The proxy outlives the activity, so the runtime and the store live here rather than in a
 * ViewModel.
 */
class GeyserApp : Application() {

    lateinit var store: Store
        private set

    lateinit var runtime: RuntimeManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = Store(this)
        runtime = RuntimeManager(this)
    }

    companion object {
        lateinit var instance: GeyserApp
            private set
    }
}
