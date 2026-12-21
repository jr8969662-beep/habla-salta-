package ar.hablasalta.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Actualización automática de la app.
 * Cada tanto, y solo con Wi-Fi, revisa el número de versión publicado. Si hay uno más nuevo,
 * baja el APK de GitHub, comprueba que sea de esta misma app y con la misma firma, y lo instala.
 * En Android 12 o más nuevo se instala solo, sin preguntar (si la persona permitió una vez
 * "Instalar apps desconocidas" para Hablá Salta). En teléfonos más viejos queda una notificación
 * para tocar e instalar.
 */
class AppUpdater(private val ctx: Context) {

    enum class Resultado { AL_DIA, INSTALANDO, SIN_PERMISO, ERROR }

    companion object {
        private const val VERSION_URL = "https://jr8969662-beep.github.io/habla-salta-/version.js"
        private const val APK_URL =
            "https://github.com/jr8969662-beep/habla-salta-/releases/download/apk/HablaSalta.apk"
        private const val TRABAJO = "auto-actualizar"
        const val CANAL = "actualizaciones"

        @Volatile var ocupado = false
        @Volatile var ultimoError = ""

        /** Programa la revisión: cada 1 hora, solo con Wi-Fi y con batería suficiente. */
        fun programar(ctx: Context) {
            val condiciones = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true)
                .build()
            val pedido = PeriodicWorkRequestBuilder<UpdateWorker>(1, TimeUnit.HOURS)
                .setConstraints(condiciones)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniquePeriodicWork(TRABAJO, ExistingPeriodicWorkPolicy.KEEP, pedido)
        }

        fun versionInstalada(ctx: Context): Long = try {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
            else @Suppress("DEPRECATION") info.versionCode.toLong()
        } catch (e: Exception) { 0L }

        fun puedeInstalar(ctx: Context): Boolean =
            Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

        fun puedeNotificar(ctx: Context): Boolean =
            Build.VERSION.SDK_INT < 33 ||
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        fun conWifi(ctx: Context): Boolean = try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                 caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        } catch (e: Exception) { false }

        fun notificar(ctx: Context, id: Int, titulo: String, texto: String, accion: PendingIntent?) {
            if (!puedeNotificar(ctx)) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CANAL) == null) {
                nm.createNotificationChannel(NotificationChannel(
                    CANAL, "Actualizaciones de la app", NotificationManager.IMPORTANCE_DEFAULT))
            }
            val b = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(ctx, CANAL)
                    else @Suppress("DEPRECATION") android.app.Notification.Builder(ctx)
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(titulo)
                .setContentText(texto)
                .setStyle(android.app.Notification.BigTextStyle().bigText(texto))
                .setAutoCancel(true)
            if (accion != null) b.setContentIntent(accion)
            try { nm.notify(id, b.build()) } catch (e: Exception) {}
        }
    }

    /** Número publicado en version.js, o null si no se pudo leer. */
    fun versionPublicada(): Long? {
        var c: HttpURLConnection? = null
        return try {
            c = (URL("$VERSION_URL?t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 10000; useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (c.responseCode != 200) return null
            val txt = c.inputStream.bufferedReader().use { it.readText() }
            Regex("APP_VERSION\\s*=\\s*[\"'](\\d+)[\"']").find(txt)?.groupValues?.get(1)?.toLongOrNull()
        } catch (e: Exception) { null } finally { c?.disconnect() }
    }

    /** Revisa y, si hay versión nueva, la baja y la instala. [avance] recibe 0..100. */
    fun revisarEInstalar(avance: ((Int) -> Unit)? = null): Resultado {
        if (ocupado) return Resultado.INSTALANDO
        ocupado = true
        try {
            val instalada = versionInstalada(ctx)
            val publicada = versionPublicada() ?: return error("No se pudo revisar la versión publicada")
            if (publicada <= instalada) return Resultado.AL_DIA
            if (!puedeInstalar(ctx)) return Resultado.SIN_PERMISO

            val apk = File(ctx.cacheDir, "actualizacion.apk")
            if (!(apk.exists() && esValido(apk, instalada))) {
                if (!bajar(apk, avance)) return error("No se pudo descargar la actualización")
                if (!esValido(apk, instalada)) { apk.delete(); return error("El archivo descargado no es válido") }
            }
            avance?.invoke(100)
            instalar(apk)
            return Resultado.INSTALANDO
        } catch (e: Exception) {
            return error(e.message ?: "Error al actualizar")
        } finally {
            ocupado = false
        }
    }

    private fun error(msg: String): Resultado { ultimoError = msg; return Resultado.ERROR }

    private fun bajar(destino: File, avance: ((Int) -> Unit)?): Boolean {
        val tmp = File(destino.path + ".part")
        var c: HttpURLConnection? = null
        return try {
            c = (URL(APK_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = true
            }
            if (c.responseCode != 200) return false
            val total = c.contentLengthLong
            c.inputStream.use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var leido = 0L
                    var ultimo = -1
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        leido += n
                        if (total > 0) {
                            val p = (leido * 99 / total).toInt()
                            if (p != ultimo) { ultimo = p; avance?.invoke(p) }
                        }
                    }
                }
            }
            if (total > 0 && tmp.length() != total) { tmp.delete(); return false }
            destino.delete()
            tmp.renameTo(destino)
        } catch (e: Exception) {
            tmp.delete(); false
        } finally { c?.disconnect() }
    }

    /** El APK tiene que ser de esta app, más nuevo y firmado con la misma clave. */
    @Suppress("DEPRECATION")
    private fun esValido(apk: File, instalada: Long): Boolean {
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                    else PackageManager.GET_SIGNATURES
        val nuevo: PackageInfo = pm.getPackageArchiveInfo(apk.path, flags) ?: return false
        if (nuevo.packageName != ctx.packageName) return false
        val codigo = if (Build.VERSION.SDK_INT >= 28) nuevo.longVersionCode else nuevo.versionCode.toLong()
        if (codigo <= instalada) return false
        val actual = pm.getPackageInfo(ctx.packageName, flags)
        return firmas(nuevo) == firmas(actual) && firmas(actual).isNotEmpty()
    }

    @Suppress("DEPRECATION")
    private fun firmas(p: PackageInfo): Set<String> {
        val lista = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures
        return lista?.map { it.toCharsString() }?.toSet() ?: emptySet()
    }

    private fun instalar(apk: File) {
        val instalador = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        params.setSize(apk.length())
        if (Build.VERSION.SDK_INT >= 31) {
            // Android 12+: una app puede actualizarse a sí misma sin pedir confirmación
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = instalador.createSession(params)
        instalador.openSession(id).use { sesion ->
            apk.inputStream().use { inp ->
                sesion.openWrite("HablaSalta.apk", 0, apk.length()).use { out ->
                    inp.copyTo(out)
                    sesion.fsync(out)
                }
            }
            val aviso = Intent(ctx, InstallReceiver::class.java).setAction(InstallReceiver.ACCION)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            sesion.commit(PendingIntent.getBroadcast(ctx, id, aviso, flags).intentSender)
        }
    }
}

/** Trabajo en segundo plano que hace la revisión, aunque la app esté cerrada. */
class UpdateWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result =
        when (AppUpdater(applicationContext).revisarEInstalar()) {
            AppUpdater.Resultado.ERROR -> Result.retry()
            AppUpdater.Resultado.SIN_PERMISO -> {
                AppUpdater.notificar(applicationContext, 41,
                    "Hay una versión nueva de Hablá Salta",
                    "Abrí la app y tocá «Permitir» para que se actualice sola con Wi‑Fi.",
                    abrirApp(applicationContext))
                Result.success()
            }
            else -> Result.success()
        }
}

fun abrirApp(ctx: Context): PendingIntent? {
    val i = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return null
    return PendingIntent.getActivity(ctx, 7, i,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

/** Respuesta del instalador de Android. */
class InstallReceiver : BroadcastReceiver() {
    companion object { const val ACCION = "ar.hablasalta.app.ESTADO_INSTALACION" }

    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // El teléfono pide confirmar (Android 11 o anterior, o falta un permiso)
                val confirmar: Intent = (if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                confirmar.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (MainActivity.enPantalla) {
                    try { ctx.startActivity(confirmar); return } catch (e: Exception) {}
                }
                AppUpdater.notificar(ctx, 42, "Actualización de Hablá Salta lista",
                    "Tocá acá para instalar la versión nueva.",
                    PendingIntent.getActivity(ctx, 8, confirmar,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> {
                AppUpdater.ultimoError = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    ?: "No se pudo instalar"
            }
        }
    }
}

/** Después de actualizarse: aviso y se vuelve a programar la revisión. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        AppUpdater.programar(ctx)
        File(ctx.cacheDir, "actualizacion.apk").delete()
        AppUpdater.notificar(ctx, 43, "Hablá Salta se actualizó",
            "Ya tenés la versión ${AppUpdater.versionInstalada(ctx)}.", abrirApp(ctx))
    }
}
