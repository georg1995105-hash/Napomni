package pro.veor.d3reminder

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

class UpdateProvider : FileProvider()

internal const val REPO="georg1995105-hash/Napomni"
private const val CERT="6fc0145d640895a776cde92605bf47354f2c6c142a009689fd1d200abc6b221f"
private const val MAX_BYTES=2_000_000_000L
private const val APK="Napomni.apk"
internal data class Release(val version:String,val bytes:Long,val digest:String) {
    val url get()="https://github.com/$REPO/releases/download/v$version/$APK"
}

internal fun newerVersion(candidate:String,current:String):Boolean {
    fun parts(name:String):List<Int> {
        require(Regex("""(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}""").matches(name))
        return name.split('.').map { it.toInt() }
    }
    val a=parts(candidate)
    val b=parts(current)
    return a.indices.firstOrNull { a[it]!=b[it] }?.let { a[it]>b[it] } ?: false
}

internal fun validAssetUrl(url:URL):Boolean =
    url.protocol=="https" && url.host in setOf("release-assets.githubusercontent.com","objects.githubusercontent.com") &&
        url.port in setOf(-1,443) && url.userInfo==null && url.ref==null

private class UpdateError(val reason:String,val limited:Boolean=false):Exception()
private fun checkUpdate(ok:Boolean,message:String) { if(!ok) throw UpdateError(message) }

private fun <T> readHttps(address:String,asset:Boolean,read:(InputStream)->T):T {
    var url=URL(address)
    repeat(4) {
        val conn=url.openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects=false
            conn.useCaches=false
            conn.connectTimeout=12000
            conn.readTimeout=25000
            conn.setRequestProperty("User-Agent","Napomni-Android")
            conn.setRequestProperty("Accept-Encoding","identity")
            when(val code=conn.responseCode) {
                200 -> return conn.inputStream.use(read)
                301,302,303,307,308 -> {
                    require(asset)
                    val target=URL(conn.getHeaderField("Location") ?: error("No redirect"))
                    require(validAssetUrl(target))
                    url=target
                }
                403,429 -> throw UpdateError("GitHub ограничил доступ. Повторите позже.", limited=true)
                else -> throw UpdateError("GitHub вернул ошибку $code. Повторите позже.")
            }
        } finally { conn.disconnect() }
    }
    error("Too many redirects")
}

private fun ByteArray.hex()=joinToString("") { "%02x".format(it) }

internal fun copyChecked(input:InputStream,out:OutputStream?,size:Long,hash:String,active:()->Unit) {
    require(size in 1..MAX_BYTES && hash.matches(Regex("[0-9a-f]{64}")))
    val sha=MessageDigest.getInstance("SHA-256")
    val buffer=ByteArray(65536)
    var count=0L
    while(true) {
        active()
        val n=input.read(buffer)
        if(n<0) break
        count+=n
        checkUpdate(count<=size,"Размер APK превышает заявленный.")
        sha.update(buffer,0,n)
        out?.write(buffer,0,n)
    }
    checkUpdate(count==size && sha.digest().hex()==hash,"Файл загружен не полностью или повреждён. Повторите загрузку.")
}

// The public redirect can confirm an up-to-date install, never authorize a download.
private fun publicLatestVersion():String {
    val endpoint=URL("https://github.com/$REPO/releases/latest")
    val conn=endpoint.openConnection() as HttpsURLConnection
    try {
        conn.instanceFollowRedirects=false
        conn.useCaches=false
        conn.connectTimeout=12000
        conn.readTimeout=12000
        conn.setRequestProperty("User-Agent","Napomni-Android")
        require(conn.responseCode in setOf(301,302,303,307,308))
        val target=URL(endpoint,requireNotNull(conn.getHeaderField("Location"))).toExternalForm()
        val prefix="https://github.com/$REPO/releases/tag/v"
        require(target.startsWith(prefix))
        return target.removePrefix(prefix)
    } finally { conn.disconnect() }
}

internal fun latest(current:String):Release? {
    try {
        return latestFromApi(current)
    } catch (failure:UpdateError) {
        if(failure.limited && runCatching { !newerVersion(publicLatestVersion(),current) }.getOrDefault(false)) return null
        throw failure
    } catch (failure:java.io.IOException) {
        if(runCatching { !newerVersion(publicLatestVersion(),current) }.getOrDefault(false)) return null
        throw failure
    }
}

private fun latestFromApi(current:String):Release? {
    val json=readHttps("https://api.github.com/repos/$REPO/releases/latest",false) { input ->
        val out=ByteArrayOutputStream()
        val buf=ByteArray(8192)
        while(true) {
            val n=input.read(buf)
            if(n<0) break
            require(out.size()+n<=512*1024)
            out.write(buf,0,n)
        }
        JSONObject(out.toString("UTF-8"))
    }
    require(!json.getBoolean("draft") && !json.getBoolean("prerelease"))
    val tag=json.getString("tag_name")
    require(tag.startsWith("v"))
    val version=tag.drop(1)
    if(!newerVersion(version,current)) return null
    val assets=json.getJSONArray("assets")
    val asset=(0 until assets.length()).map { assets.getJSONObject(it) }.single { it.getString("name")==APK }
    val digest=asset.getString("digest")
    require(digest.matches(Regex("sha256:[0-9a-f]{64}")))
    val release=Release(version,asset.getLong("size"),digest.substringAfter(':'))
    require(release.bytes in 1..MAX_BYTES && asset.getString("browser_download_url")==release.url)
    return release
}

@Suppress("DEPRECATION")
private fun PackageInfo.code()=if(Build.VERSION.SDK_INT>=28) longVersionCode else versionCode.toLong()

@Suppress("DEPRECATION")
internal fun PackageInfo.trusted():Boolean {
    val signers=if(Build.VERSION.SDK_INT>=28) signingInfo?.apkContentsSigners else signatures
    val signer=signers?.singleOrNull() ?: return false
    return MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).hex()==CERT
}

// Android 9, 10 and early 13 only collect archive certificates when
// the legacy flag is present. Still require the current SigningInfo on 28+.
@Suppress("DEPRECATION")
internal fun archiveFlags(sdk: Int): Int = when {
    sdk < 28 -> PackageManager.GET_SIGNATURES
    sdk == 28 || sdk == 29 || sdk == 33 ->
        PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
    else -> PackageManager.GET_SIGNING_CERTIFICATES
}

@Suppress("DEPRECATION")
private suspend fun download(ctx:Context,r:Release):File {
    val job=currentCoroutineContext()
    val pm=ctx.packageManager
    val flags=if(Build.VERSION.SDK_INT>=28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val installed=pm.getPackageInfo(ctx.packageName,flags)
    checkUpdate(installed.trusted(),"Установленная версия подписана другим ключом. Сохраните приложение и данные.")
    val dir=File(ctx.cacheDir,"updates").apply { mkdirs() }
    val file=File(dir,r.digest+".apk")
    dir.listFiles()?.filter { it.extension=="apk" && it!=file }?.forEach { it.delete() }
    dir.listFiles()?.filter { it.extension=="part" && System.currentTimeMillis()-it.lastModified()>86_400_000L }?.forEach { it.delete() }
    if(!file.exists()) {
        checkUpdate(dir.usableSpace>2*r.bytes+16_777_216L,"Недостаточно места для обновления.")
        val tmp=File.createTempFile("update-",".part",dir)
        try {
            readHttps(r.url,true) { input ->
                tmp.outputStream().use { out -> copyChecked(input,out,r.bytes,r.digest) { job.ensureActive() } }
            }
            job.ensureActive()
            check(tmp.renameTo(file))
        } finally { tmp.delete() }
    }
    try {
        file.inputStream().use { input ->
            copyChecked(input,null,r.bytes,r.digest) { job.ensureActive() }
        }
        val next=pm.getPackageArchiveInfo(file.absolutePath,archiveFlags(Build.VERSION.SDK_INT)) ?: throw UpdateError("Android не распознал APK.")
        checkUpdate(next.packageName==ctx.packageName && next.trusted(),"Пакет или подпись не совпадают. Установка отменена.")
        checkUpdate(next.code()>installed.code() && next.versionName==r.version,"Версия APK не подходит для обновления.")
        return file
    } catch(e:Exception) {
        if(e !is CancellationException) file.delete()
        throw e
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun UpdateDialog(backup:()->Unit,close:()->Unit) {
    val ctx=LocalContext.current
    val current=remember { ctx.packageManager.getPackageInfo(ctx.packageName,0).versionName.orEmpty() }
    val scope=rememberCoroutineScope()
    var available by remember { mutableStateOf<Release?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Проверка через GitHub по вашему запросу. Напоминания остаются на устройстве.") }
    AlertDialog(onDismissRequest=close,title={Text("Обновления")},text={
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Напомни · $current")
            available?.let { Text("Доступна версия "+it.version,color=Blue) }
            Text(status)
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            OutlinedButton(enabled=!busy,shape=ControlShape,border=controlBorder(!busy),modifier=Modifier.fillMaxWidth(),onClick={
                if(!busy) scope.launch {
                    busy=true
                    try {
                        val r=available
                        if(r==null) {
                            status="Проверяем версию…"
                            available=withContext(Dispatchers.IO) {
                                try { latest(current) }
                                catch(first:java.io.IOException) {
                                    android.util.Log.w("UpdateCheck","Retry: "+first.javaClass.simpleName)
                                    delay(1200)
                                    latest(current)
                                }
                            }
                            status=if(available==null) "Новых версий нет." else "Android запросит подтверждение установки."
                        } else {
                            status="Скачиваем и проверяем APK…"
                            val file=withContext(Dispatchers.IO) { download(ctx,r) }
                            if(!ctx.packageManager.canRequestPackageInstalls()) {
                                status="Разрешите установку из «Напомни», затем вернитесь и нажмите «Установить»."
                                ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+ctx.packageName)))
                            } else {
                                val uri=FileProvider.getUriForFile(ctx,ctx.packageName+".updates",file)
                                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                status="APK проверен. Подтвердите установку в Android."
                            }
                        }
                    } catch(e:CancellationException) { throw e }
                    catch(e:UpdateError) { status=e.reason }
                    catch(_:android.content.ActivityNotFoundException) { status="Системный установщик недоступен." }
                    catch(e:Exception) {
                        android.util.Log.w("UpdateCheck","Check failed: "+e.javaClass.simpleName)
                        status="Не удалось проверить обновление. Проверьте интернет и повторите."
                    }
                    finally { busy=false }
                }
            }) { Text(if(available==null) "Проверить обновления" else "Установить") }
            TextButton(enabled=!busy,onClick=backup,modifier=Modifier.fillMaxWidth()) { Text("Резервная копия") }
        }
    },confirmButton={TextButton(onClick=close){Text("Закрыть")}})
}
