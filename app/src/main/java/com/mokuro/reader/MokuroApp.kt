package com.mokuro.reader

import android.app.Application
import androidx.lifecycle.MutableLiveData
import com.mokuro.reader.data.AppDatabase
import com.mokuro.reader.util.BugLogger
import com.mokuro.reader.util.Dictionary

class MokuroApp : Application() {
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }

    /** Updated after the background JMdict load completes. 0 = mini-dict only. */
    val dictEntryCount = MutableLiveData(0)

    override fun onCreate() {
        super.onCreate()
        BugLogger.install(this)
        // mini-dict is available immediately (Dictionary.index initialised at class load).
        // Restore the full JMdict from the last session in a background thread.
        val ctx = applicationContext
        Thread {
            val count = Dictionary.loadFromFile(ctx)
            if (count > 0) dictEntryCount.postValue(count)
        }.start()
    }
}
