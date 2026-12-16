package com.bugchecking.app

import android.app.Application
import android.os.UserManager
import android.util.Log
import androidx.work.Configuration
import androidx.work.WorkManager

class BeenApplication : Application(), Configuration.Provider {
    override fun onCreate() {
        Log.i(BootCaptureRecovery.LOG_TAG, "application_enter")
        super.onCreate()
        // Normal starts retain eager initialization. After a Direct Boot start,
        // the first unlocked recovery request initializes WorkManager.
        if (!getSystemService(UserManager::class.java).isUserUnlocked) {
            Log.i(BootCaptureRecovery.LOG_TAG, "application_direct_boot")
            return
        }
        Log.i(BootCaptureRecovery.LOG_TAG, "application_workmanager_initialize")
        WorkManager.getInstance(this)
        Log.i(BootCaptureRecovery.LOG_TAG, "application_workmanager_ready")
        LifeTrackingCoordinator.registerOsPowerObserver(this)
        CaptureRecovery.schedule(this, "process_start")
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()
}
