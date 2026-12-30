package com.alexqem.chr

import android.app.Application
import com.alexqem.chr.core.common.LocaleHelper
import com.alexqem.chr.core.database.ChrDatabase
import com.alexqem.chr.core.model.VehicleProfileRegistry
import com.alexqem.chr.core.sensors.Sensors
import com.alexqem.chr.core.tweaks.EcuTweaks
import java.util.Locale

class ChrApp : Application() {
    val database: ChrDatabase by lazy { ChrDatabase.getDatabase(this) }

    override fun onCreate() {
        super.onCreate()
        val lang = LocaleHelper.readSavedLang(this)
        Sensors.loadFromAssets(this)
        VehicleProfileRegistry.loadFromAssets(this)
        EcuTweaks.loadFromAssets(this, Locale.forLanguageTag(lang))
    }
}
