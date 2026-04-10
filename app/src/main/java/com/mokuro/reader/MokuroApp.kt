package com.mokuro.reader

import android.app.Application
import com.mokuro.reader.data.AppDatabase
import com.mokuro.reader.util.Dictionary

class MokuroApp : Application() {
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }

    override fun onCreate() {
        super.onCreate()
        Dictionary.init()
    }
}
