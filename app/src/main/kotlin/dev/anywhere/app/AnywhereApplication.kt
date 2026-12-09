package dev.anywhere.app

import android.app.Application
import dev.anywhere.app.data.AnywhereRepository

class AnywhereApplication : Application() {
    lateinit var repository: AnywhereRepository
        private set

    override fun onCreate() {
        super.onCreate()
        repository = AnywhereRepository(this)
    }
}
