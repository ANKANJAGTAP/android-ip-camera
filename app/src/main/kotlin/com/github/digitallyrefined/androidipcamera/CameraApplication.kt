package com.github.digitallyrefined.androidipcamera

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Used only by the boot build. It sends the app-wide context's settings and files to
 * device-protected storage, so every `applicationContext` reads the same settings, logins and
 * tunnel identity before and after the first unlock.
 *
 * The base context itself stays credential-protected: WorkManager (FTP uploads) refuses to
 * start on a device-protected application context, and it only starts after unlock anyway.
 */
class CameraApplication : Application() {
    private lateinit var deviceStorage: Context

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        deviceStorage = PreUnlockCamera.storage(base)
    }

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        deviceStorage.getSharedPreferences(name, mode)

    override fun deleteSharedPreferences(name: String?): Boolean =
        deviceStorage.deleteSharedPreferences(name)

    override fun getDataDir(): File = deviceStorage.dataDir
    override fun getFilesDir(): File = deviceStorage.filesDir
    override fun getNoBackupFilesDir(): File = deviceStorage.noBackupFilesDir
    override fun getCacheDir(): File = deviceStorage.cacheDir
    override fun getDir(name: String?, mode: Int): File = deviceStorage.getDir(name, mode)
    override fun getFileStreamPath(name: String?): File = deviceStorage.getFileStreamPath(name)
    override fun openFileInput(name: String?): FileInputStream = deviceStorage.openFileInput(name)
    override fun openFileOutput(name: String?, mode: Int): FileOutputStream =
        deviceStorage.openFileOutput(name, mode)
    override fun deleteFile(name: String?): Boolean = deviceStorage.deleteFile(name)
    override fun fileList(): Array<String> = deviceStorage.fileList()

    override fun getDatabasePath(name: String?): File = deviceStorage.getDatabasePath(name)
    override fun databaseList(): Array<String> = deviceStorage.databaseList()
    override fun deleteDatabase(name: String?): Boolean = deviceStorage.deleteDatabase(name)
    override fun openOrCreateDatabase(
        name: String?,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
    ): SQLiteDatabase = deviceStorage.openOrCreateDatabase(name, mode, factory)
    override fun openOrCreateDatabase(
        name: String?,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
        errorHandler: DatabaseErrorHandler?,
    ): SQLiteDatabase = deviceStorage.openOrCreateDatabase(name, mode, factory, errorHandler)
}
