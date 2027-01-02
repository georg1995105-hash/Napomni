package pro.veor.d3reminder

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.work.*
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.*
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

internal object CommonAccount {
    private const val alias="common-dav-v1"
    private fun prefs(c:Context)=c.getSharedPreferences(alias,Context.MODE_PRIVATE)
    fun active(c:Context)=prefs(c).contains("config")
    private fun key():SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return ks.getKey(alias,null) as? SecretKey ?: KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
    }
    fun randomKey()=Base64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) },Base64.NO_WRAP)
    fun seal(url:String,user:String,password:String,secret:String):String {
        val config=JSONObject().put("url",url.trim()).put("user",user.trim()).put("password",password).put("key",secret.trim())
        Dav(config)
        val enc=Cipher.getInstance("AES/GCM/NoPadding")
        enc.init(Cipher.ENCRYPT_MODE,key())
        val sealed=enc.iv+enc.doFinal(config.toString().toByteArray())
        return Base64.encodeToString(sealed,Base64.NO_WRAP)
    }
    fun save(c:Context,url:String,user:String,password:String,secret:String,pending:Boolean=false) = synchronized(Backup.gate) {
        check(prefs(c).edit().putString(if(pending)"pending" else "config",seal(url,user,password,secret)).commit())
    }
    fun read(c:Context,pending:Boolean=false):JSONObject {
        val raw=Base64.decode(checkNotNull(prefs(c).getString(if(pending)"pending" else "config",null)),Base64.NO_WRAP)
        val dec=Cipher.getInstance("AES/GCM/NoPadding")
        dec.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,raw,0,12))
        return JSONObject(String(dec.doFinal(raw,12,raw.size-12),Charsets.UTF_8))
    }
    fun connect(c:Context,code:String){
        val parts=code.trim().split("|")
        require(parts.size==3 || parts.size==4)
        val url=parts[1]
        require(url.toHttpUrl().encodedPath.endsWith("/nap-feed-v1/"))
        if(parts[0]=="NAP1" && parts.size==3){
            val existing=runCatching {read(c,true)}.getOrNull()
            if(existing==null || existing.getString("url")!=url)save(c,url,"feed",randomKey(),randomKey(),true)
            val cfg=read(c,true)
            val remote=Dav(cfg)
            remote.activate(parts[2])
            remote.list()
            save(c,url,"feed",cfg.getString("password"),cfg.getString("key"))
        }else{
            require(parts[0]=="NAP2" && parts.size==4)
            val cfg=JSONObject().put("url",url).put("user","feed").put("password",parts[2]).put("key",parts[3])
            Dav(cfg).list()
            save(c,url,"feed",parts[2],parts[3])
        }
        prefs(c).edit().remove("pending").apply()
    }
    // A configured device may re-scan its peer, but scanning must never send
    // this feed's files or pending deletions to a different account.
    fun sameFeed(c:Context,code:String):Boolean {
        val scanned=code.trim()
        if(scanned.length !in 1..1024 || !scanned.startsWith("NAP2|") || scanned.count { it=='|' }!=3)return false
        return deviceCode(c)==scanned
    }
    fun deviceCode(c:Context):String{
        val cfg=read(c)
        return listOf("NAP2",cfg.getString("url"),cfg.getString("password"),cfg.getString("key")).joinToString("|")
    }
    fun clear(c:Context) = synchronized(Backup.gate) {
        prefs(c).edit().clear().apply()
        WorkManager.getInstance(c).cancelUniqueWork("common-sync")
    }
    fun lastRequest(c:Context) = prefs(c).getString("requestedWork", null)
    @Synchronized fun schedule(c:Context){
        if(!active(c))return
        val req=OneTimeWorkRequest.Builder(CommonWorker::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build()
        prefs(c).edit().putString("requestedWork", req.id.toString()).apply()
        WorkManager.getInstance(c).enqueueUniqueWork("common-sync",ExistingWorkPolicy.APPEND_OR_REPLACE,req)
    }
}

internal class Dav(config:JSONObject, transport:OkHttpClient=OkHttpClient()) {
    private val base=(config.getString("url").trimEnd('/')+"/").toHttpUrl()
    private val secret=Base64.decode(config.getString("key"),Base64.NO_WRAP)
    private val auth=Credentials.basic(config.getString("user"),config.getString("password"),Charsets.UTF_8)
    private val prefix="nap-"+MessageDigest.getInstance("SHA-256").digest(secret).take(12).joinToString(""){"%02x".format(it)}+"-"
    private val cipher=AesGcmHkdfStreaming(secret,"HmacSHA256",32,65536,0)
    init {
        require(base.isHttps && base.username.isEmpty() && base.password.isEmpty() && base.query==null && base.fragment==null)
        require(secret.size==32 && config.getString("user").isNotBlank() && config.getString("password").isNotEmpty())
    }
    private val client=transport.newBuilder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15,TimeUnit.SECONDS).readTimeout(45,TimeUnit.SECONDS).writeTimeout(45,TimeUnit.SECONDS).build()
    private fun request(name:String="")=Request.Builder().url(if(name.isEmpty())base else base.newBuilder().addPathSegment(prefix+name).build())
        .header("Authorization",auth).header("Cache-Control","no-cache")
    private fun call(req:Request.Builder,accept:(InputStream)->Unit):Int {
        client.newCall(req.build()).execute().use { r ->
            val complete = when (r.request.method) {
                "PROPFIND" -> r.code == 200 || r.code == 207
                "GET" -> r.code == 200
                "PUT" -> r.code == 200 || r.code == 201 || r.code == 204
                // DELETE is confirmed separately against the remote marker.
                else -> r.isSuccessful
            }
            if (!complete) throw IOException("HTTP " + r.code)
            checkNotNull(r.body).byteStream().use(accept)
            return r.code
        }
    }
    private fun read(input:InputStream,max:Int):ByteArray {
        val output=ByteArrayOutputStream()
        val buf=ByteArray(8192)
        while(true){
            val n=input.read(buf)
            if(n<0)break
            require(output.size()+n<=max)
            output.write(buf,0,n)
        }
        return output.toByteArray()
    }
    fun activate(ticket:String) {
        require(ticket.matches(Regex("[A-Za-z0-9_-]{32}")))
        call(request().url(base.newBuilder().addPathSegment("pair").build())
            .header("X-Activation",ticket).post(ByteArray(0).toRequestBody())){}
    }
    private var gone=emptySet<String>()
    fun list():Set<String>{
        val body="""<propfind xmlns="DAV:"><prop><resourcetype/></prop></propfind>"""
        var xml=""
        val code = call(request().header("Depth","1").header("Content-Type","application/xml").method("PROPFIND",body.toRequestBody())) {
            xml=String(read(it,8388608),Charsets.UTF_8)
        }
        // Only a resource href in this collection can represent a deletion.
        // Never act on names inside comments, display names or incomplete XML.
        val entries = mutableSetOf<String>()
        val deleted = mutableSetOf<String>()
        val pattern = Regex(prefix + "([0-9a-f-]{36})[.](entry|gone)")
        val parser = android.util.Xml.newPullParser()
        parser.setInput(StringReader(xml))
        var rootSeen = false
        var rootClosed = false
        var legacyList = false
        var structuredList = false
        var flatAllowed = false
        var inResponse = false
        var inPropstat = false
        // The original feed service sends HTTP 207 with DAV:response/href
        // only. Never infer success for a partial or mixed WebDAV response.
        var compact = false
        var standard = false
        var compactShape = code == 207 && base.encodedPath == "/nap-feed-v1/"
        val feedFile = Regex("nap-[0-9a-f]{24}-([0-9a-f-]{36})[.](entry|gone)")
        var confirmed = false
        var hasHref = false
        val success = Regex("HTTP/[0-9]+([.][0-9]+)? 200( [^\\r\\n]*)?")
        while (true) {
            when (parser.nextToken()) {
                org.xmlpull.v1.XmlPullParser.END_DOCUMENT -> break
                org.xmlpull.v1.XmlPullParser.DOCDECL -> throw IOException("Недопустимый XML")
                org.xmlpull.v1.XmlPullParser.TEXT,
                org.xmlpull.v1.XmlPullParser.CDSECT,
                org.xmlpull.v1.XmlPullParser.ENTITY_REF -> {
                    // href itself is consumed by nextText below. A status or
                    // error as bare text is never a compact acknowledgement.
                    if (!parser.text.isNullOrBlank()) compactShape = false
                }
                org.xmlpull.v1.XmlPullParser.END_TAG -> {
                    if (parser.depth == 3) inPropstat = false
                    if (parser.depth == 2 && inResponse) {
                        require(hasHref)
                        if (confirmed) standard = true else compact = true
                        require(!compact || (compactShape && !standard))
                        inResponse = false
                    }
                    if (parser.depth == 1 && parser.name == "multistatus") rootClosed = true
                }
                org.xmlpull.v1.XmlPullParser.START_TAG -> {
                    if (compactShape) {
                        compactShape = parser.namespace == "DAV:" && parser.attributeCount == 0 &&
                            when (parser.depth) {
                                1 -> parser.name == "multistatus"
                                2 -> parser.name == "response"
                                3 -> inResponse && parser.name == "href"
                                else -> false
                            }
                    }
                    val dav = parser.namespace.isNullOrEmpty() || parser.namespace == "DAV:"
                    if (parser.depth == 1) {
                        require(!rootSeen && dav && parser.name == "multistatus")
                        rootSeen = true
                        flatAllowed = parser.namespace.isNullOrEmpty()
                    }
                    if (parser.depth == 2 && dav && parser.name == "response") {
                        require(!legacyList)
                        structuredList = true
                        inResponse = true
                        confirmed = false
                        hasHref = false
                    }
                    if (parser.depth == 3 && inResponse && dav && parser.name == "propstat")
                        inPropstat = true
                    if (dav && parser.name == "status") {
                        val status = parser.nextText().trim()
                        require(inResponse && (parser.depth == 3 || (parser.depth == 4 && inPropstat)))
                        if (!success.matches(status))
                            throw IOException("Некорректный статус DAV")
                        confirmed = true
                    }
                    if (!dav || parser.name != "href" ||
                        !(parser.depth == 2 || (parser.depth == 3 && inResponse))) continue
                    // A legacy flat list has no response wrapper or status.
                    if (inResponse) {
                        require(!hasHref)
                        hasHref = true
                    } else {
                        require(flatAllowed && !structuredList && parser.namespace.isNullOrEmpty())
                        legacyList = true
                    }
                    val href = parser.nextText().trim()
                    if (compactShape) {
                        val resource = href.removePrefix(base.encodedPath)
                        val match = feedFile.matchEntire(resource)
                        val uuid = match?.groupValues?.get(1)
                        compactShape = href.startsWith(base.encodedPath) && uuid != null &&
                            runCatching { java.util.UUID.fromString(uuid).toString() }.getOrNull() == uuid
                    }
                    val url = base.resolve(href) ?: continue
                    val name = url.pathSegments.last()
                    val match = pattern.matchEntire(name) ?: continue
                    if (url != base.newBuilder().addPathSegment(name).build()) continue
                    val id = match.groupValues[1]
                    if (runCatching { java.util.UUID.fromString(id).toString() }.getOrNull() != id) continue
                    if (match.groupValues[2] == "gone") deleted.add(id) else entries.add(id)
                }
            }
        }
        require(!compact || (compactShape && !standard && !legacyList))
        require(rootSeen && rootClosed && deleted.none { it in entries })
        gone = deleted
        return entries
    }
    fun put(c:Context,name:String,input:InputStream,size:Long){
        require(size >= 0 && size <= (c.cacheDir.usableSpace - 16L * 1024 * 1024).coerceAtLeast(0L))
        val tmp=File.createTempFile("upload-", ".sealed",c.cacheDir)
        try {
            tmp.outputStream().use { out->cipher.newEncryptingStream(out,name.toByteArray()).use { check(input.copyAttachment(it,size)==size) } }
            call(request(name).put(tmp.asRequestBody())){}
        } finally { tmp.delete() }
    }
    fun get(name:String,consume:(InputStream)->Unit){
        call(request(name).get()){ stream->cipher.newDecryptingStream(stream,name.toByteArray()).use(consume) }
    }
    fun fetch(row:CommonItem,store:CommonStore){
        require(!row.isText && row.size <= store.availableBytes())
        require(store.canShow(row))
        store.atomic(store.file(row), row){ destination->
            get(row.id+".data"){ source->check(source.copyAttachment(destination,row.size)==row.size) }
        }
    }
    fun sync(c:Context,store:CommonStore,stopped:()->Boolean) {
        val pending = store.pending()
        var remote = list()
        val unconfirmed = pending.filterNot { it in gone }
        for (id in unconfirmed) {
            if (stopped()) return
            call(request("$id.entry").delete()) {}
        }
        if (unconfirmed.isNotEmpty()) remote = list()
        // 202 or 207 alone cannot prove completion. A lost response must
        // not cause a second deletion once the durable marker is visible.
        for (id in pending) if (id in gone) store.acknowledge(id)
        var incomplete = pending.any { it !in gone }
        for(row in store.rows())if(row.id in gone)store.removeEverywhere(row,false)
        for(id in remote){
            if(stopped())return
            if(id in gone || store.removed(id) || store.contains(id) || store.flag("hide"+id))continue
            get("$id.entry"){ input->
                val row=CommonItem.parse(id,read(input,524288))
                store.mark("received"+id)
                store.write(row)
            }
        }
        for(row in store.rows().sortedBy { it.size }){
            if(stopped())return
            if(row.id in gone || store.removed(row.id) || row.id in remote || store.flag("received"+row.id) || store.flag("hide"+row.id))continue
            if (!store.local(row)) {
                incomplete = true
                continue
            }
            if(!row.isText)store.file(row).inputStream().use { put(c,row.id+".data",it,row.size) }
            if(store.removed(row.id))continue
            val bytes = row.bytes()
            put(c,row.id+".entry",bytes.inputStream(),bytes.size.toLong())
        }
        if (incomplete) throw IOException("Не все изменения подтверждены")
    }
}

class CommonWorker(c:Context,p:WorkerParameters):Worker(c,p){
    override fun doWork():Result {
        val c=applicationContext
        return try{
            Backup.recover(c)
            if(!CommonAccount.active(c))return Result.failure()
            Dav(CommonAccount.read(c)).sync(c,CommonStore(c)){isStopped}
            if (isStopped) Result.failure() else Result.success()
        }catch(e:Exception){
            if(runAttemptCount<3)Result.retry() else Result.failure()
        }
    }
}

internal fun syncStatus(deleting: Boolean, activeAttempt: Int?, latest: WorkInfo.State?) = when {
    deleting -> "Ожидает удаления с сервера"
    latest == WorkInfo.State.RUNNING -> "Синхронизация…"
    latest == WorkInfo.State.FAILED -> "Ошибка синхронизации"
    latest == WorkInfo.State.ENQUEUED && (activeAttempt ?: 0) > 0 -> "Сбой обмена · повторим позже"
    latest == WorkInfo.State.ENQUEUED -> "Ожидает запуска или сети"
    latest == WorkInfo.State.BLOCKED -> "Ожидает завершения обмена"
    latest == WorkInfo.State.SUCCEEDED && activeAttempt == null -> "Синхронизировано"
    else -> "Синхронизация не подтверждена"
}
