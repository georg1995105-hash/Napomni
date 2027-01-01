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
    fun save(c:Context,url:String,user:String,password:String,secret:String,pending:Boolean=false){
        val config=JSONObject().put("url",url.trim()).put("user",user.trim()).put("password",password).put("key",secret.trim())
        Dav(config)
        val enc=Cipher.getInstance("AES/GCM/NoPadding")
        enc.init(Cipher.ENCRYPT_MODE,key())
        val sealed=enc.iv+enc.doFinal(config.toString().toByteArray())
        check(prefs(c).edit().putString(if(pending)"pending" else "config",Base64.encodeToString(sealed,Base64.NO_WRAP)).commit())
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
    fun deviceCode(c:Context):String{
        val cfg=read(c)
        return listOf("NAP2",cfg.getString("url"),cfg.getString("password"),cfg.getString("key")).joinToString("|")
    }
    fun clear(c:Context){
        prefs(c).edit().clear().apply()
        WorkManager.getInstance(c).cancelUniqueWork("common-sync")
    }
    fun schedule(c:Context){
        if(!active(c))return
        val req=OneTimeWorkRequest.Builder(CommonWorker::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).build()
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
    private fun call(req:Request.Builder,accept:(InputStream)->Unit){
        client.newCall(req.build()).execute().use { r ->
            if(!r.isSuccessful)throw IOException("HTTP "+r.code)
            checkNotNull(r.body).byteStream().use(accept)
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
        call(request().header("Depth","1").header("Content-Type","application/xml").method("PROPFIND",body.toRequestBody())) {
            xml=String(read(it,8388608),Charsets.UTF_8)
        }
        require(xml.contains("multistatus",true))
        gone=Regex(prefix+"([0-9a-f-]{36})[.]gone").findAll(xml).map {it.groupValues[1]}
            .filter { runCatching { java.util.UUID.fromString(it).toString()==it }.getOrDefault(false) }.toSet()
        return Regex(prefix+"([0-9a-f-]{36})[.]entry").findAll(xml).map { it.groupValues[1] }
            .filter { runCatching { java.util.UUID.fromString(it).toString()==it }.getOrDefault(false) }.toSet()
    }
    fun put(c:Context,name:String,input:InputStream){
        val tmp=File.createTempFile("upload-", ".sealed",c.cacheDir)
        try {
            tmp.outputStream().use { out->cipher.newEncryptingStream(out,name.toByteArray()).use { input.copyTo(it,65536) } }
            call(request(name).put(tmp.asRequestBody())){}
        } finally { tmp.delete() }
    }
    fun get(name:String,consume:(InputStream)->Unit){
        call(request(name).get()){ stream->cipher.newDecryptingStream(stream,name.toByteArray()).use(consume) }
    }
    fun fetch(row:CommonItem,store:CommonStore){
        store.atomic(store.file(row)){ destination->
            get(row.id+".data"){ source->check(source.copyTo(destination,65536)==row.size) }
        }
    }
    fun sync(c:Context,store:CommonStore,stopped:()->Boolean) {
        for(id in store.pending()){
            if(stopped())return
            call(request("$id.entry").delete()){}
            store.acknowledge(id)
        }
        val remote=list()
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
            if(!row.isText)store.file(row).inputStream().use { put(c,row.id+".data",it) }
            if(store.removed(row.id))continue
            put(c,row.id+".entry",row.bytes().inputStream())
        }
    }
}

class CommonWorker(c:Context,p:WorkerParameters):Worker(c,p){
    override fun doWork():Result {
        val c=applicationContext
        if(!CommonAccount.active(c))return Result.success()
        return try{
            Dav(CommonAccount.read(c)).sync(c,CommonStore(c)){isStopped}
            Result.success()
        }catch(e:Exception){
            if(runAttemptCount<3)Result.retry() else Result.failure()
        }
    }
}
