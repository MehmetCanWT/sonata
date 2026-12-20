package dev.sonata.android

import android.app.Application
import androidx.annotation.MainThread
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore

/**
 * An activity and a trusted car browser can arrive in either order. Each holds one
 * lifecycle-bound reference so both use the same queue and playback callbacks.
 */
internal class SonataSessionOwner(application: Application) : AndroidViewModel(application) {
    val model = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(application))
        .get(SonataViewModel::class.java)

    init {
        owners++
    }

    @MainThread
    override fun onCleared() {
        if (--owners == 0) store.clear()
    }

    private companion object {
        val store = ViewModelStore()
        var owners = 0
    }
}
