package ru.sadok.app

import android.app.Application

/** Приложение «Садок»: единый движок на процесс (UI + фоновый сервер). */
class SadokApp : Application() {
    lateinit var engine: Engine
        private set

    override fun onCreate() {
        super.onCreate()
        engine = Engine(this)
    }
}
