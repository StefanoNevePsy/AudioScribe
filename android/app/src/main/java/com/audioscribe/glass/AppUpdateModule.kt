package com.audioscribe.glass

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.module.annotations.ReactModule
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Aggiorna l'app dalle Release di GitHub.
 *
 * La CI pubblica accanto all'APK un version.json con numero di build,
 * dimensione e SHA-256. L'APK viene scaricato, verificato e passato al
 * PackageInstaller, che controlla anche che la firma sia la stessa.
 */
@ReactModule(name = AppUpdateModule.NAME)
class AppUpdateModule(reactContext: ReactApplicationContext) :
  ReactContextBaseJavaModule(reactContext) {

  override fun getName() = NAME

  private val worker = Executors.newSingleThreadExecutor()

  @ReactMethod
  fun check(promise: Promise) {
    worker.execute {
      try {
        val conn = open("$RELEASE_URL/version.json")
        val remote = try {
          if (conn.responseCode != 200) throw IllegalStateException("GitHub ha risposto con HTTP ${conn.responseCode}.")
          JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
          conn.disconnect()
        }
        promise.resolve(
          Arguments.createMap().apply {
            putBoolean("available", remote.getInt("versionCode") > BuildConfig.VERSION_CODE)
            putString("current", BuildConfig.VERSION_NAME)
            putString("version", remote.getString("versionName"))
            putDouble("size", remote.getLong("size").toDouble())
            putString("sha256", remote.getString("sha256"))
            putString("notes", remote.optString("notes"))
          },
        )
      } catch (e: Exception) {
        promise.reject("E_UPDATE_CHECK", e.message ?: "Impossibile controllare gli aggiornamenti.", e)
      }
    }
  }

  @ReactMethod
  fun install(sha256: String, size: Double, promise: Promise) {
    val context = reactApplicationContext
    if (!context.packageManager.canRequestPackageInstalls()) {
      context.startActivity(
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
      )
      promise.reject("E_PERMISSION", "Consenti ad AudioScribe di installare app, poi riprova.")
      return
    }
    worker.execute {
      val apk = File(context.cacheDir, "update.apk")
      try {
        download(apk, sha256, size.toLong())
        pending = promise
        commit(apk)
      } catch (e: Exception) {
        pending = null
        promise.reject("E_UPDATE", e.message ?: "Aggiornamento non riuscito.", e)
      } finally {
        apk.delete()
      }
    }
  }

  // Richiesti da NativeEventEmitter lato JS.
  @ReactMethod fun addListener(eventName: String) {}
  @ReactMethod fun removeListeners(count: Double) {}

  private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
    connectTimeout = 15_000
    readTimeout = 60_000
    useCaches = false
  }

  private fun download(target: File, sha256: String, size: Long) {
    val digest = MessageDigest.getInstance("SHA-256")
    val conn = open("$RELEASE_URL/AudioScribeGlass.apk")
    try {
      if (conn.responseCode != 200) throw IllegalStateException("Download non riuscito (HTTP ${conn.responseCode}).")
      conn.inputStream.use { input ->
        target.outputStream().use { out ->
          val buf = ByteArray(128 * 1024)
          var received = 0L
          var lastEmit = 0L
          while (true) {
            val n = input.read(buf)
            if (n == -1) break
            out.write(buf, 0, n)
            digest.update(buf, 0, n)
            received += n
            if (received - lastEmit > 500_000) {
              lastEmit = received
              reactApplicationContext.emitDeviceEvent(
                EVENT_PROGRESS,
                Arguments.createMap().apply {
                  putDouble("received", received.toDouble())
                  putDouble("total", size.toDouble())
                },
              )
            }
          }
        }
      }
    } finally {
      conn.disconnect()
    }
    val actual = digest.digest().joinToString("") { "%02x".format(it) }
    if (!actual.equals(sha256, ignoreCase = true)) {
      throw IllegalStateException("Il file scaricato non corrisponde alla versione pubblicata. Riprova tra un minuto.")
    }
  }

  private fun commit(apk: File) {
    val context = reactApplicationContext
    val installer = context.packageManager.packageInstaller
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
      setAppPackageName(context.packageName)
      // Da Android 12 un'app puo aggiornare se stessa senza conferma.
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
      }
    }
    val id = installer.createSession(params)
    installer.openSession(id).use { session ->
      session.openWrite("update", 0, apk.length()).use { out ->
        apk.inputStream().use { it.copyTo(out) }
        session.fsync(out)
      }
      val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
      val status = PendingIntent.getBroadcast(
        context, id, Intent(context, UpdateStatusReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or mutable,
      )
      session.commit(status.intentSender)
    }
  }

  companion object {
    const val NAME = "AppUpdate"
    private const val EVENT_PROGRESS = "AppUpdateProgress"
    private const val RELEASE_URL =
      "https://github.com/StefanoNevePsy/AudioScribe/releases/latest/download"

    @Volatile internal var pending: Promise? = null
  }
}

/** Esito del PackageInstaller. Se l'aggiornamento riesce, Android chiude l'app. */
class UpdateStatusReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
      @Suppress("DEPRECATION")
      val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
      context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      return
    }
    val promise = AppUpdateModule.pending
    AppUpdateModule.pending = null
    when (status) {
      PackageInstaller.STATUS_SUCCESS -> promise?.resolve(true)
      PackageInstaller.STATUS_FAILURE_ABORTED -> promise?.reject("E_CANCELLED", "Aggiornamento annullato.")
      else -> promise?.reject(
        "E_UPDATE",
        intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Installazione non riuscita.",
      )
    }
  }
}
