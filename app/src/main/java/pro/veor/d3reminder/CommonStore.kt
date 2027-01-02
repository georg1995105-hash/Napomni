package pro.veor.d3reminder

import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.*
import java.util.UUID

class CommonProvider : FileProvider()

internal data class CommonItem(val id:String, val time:Long, val device:String,
    val text:String, val name:String, val mime:String, val size:Long, val thumb:String="") {
    val media get() = mime.startsWith("image/") || mime.startsWith("video/")
    val video get() = mime.startsWith("video/")
    val isText get() = name.isEmpty()
    fun bytes() = JSONObject().put("id",id).put("time",time).put("device",device)
        .put("text",text).put("name",name).put("mime",mime).put("size",size).put("thumb",thumb).toString().toByteArray()
    companion object {
        fun parse(id:String,bytes:ByteArray):CommonItem {
            val o=JSONObject(String(bytes,Charsets.UTF_8))
            require(o.getString("id")==id && UUID.fromString(id).toString()==id)
            return CommonItem(id,o.getLong("time"),o.getString("device"),o.getString("text"),
                o.getString("name"),o.getString("mime"),o.getLong("size"),o.optString("thumb")).also {
                require(it.name==cleanName(it.name) && it.mime.length<=128 && it.device.length<=100)
                require(it.size>=0 && if(it.isText) it.text.isNotBlank() && it.size==0L else it.text.isEmpty())
            }
        }
    }
}

private fun cleanName(s:String)=s.filterNot { it=='/' || it=='\\' || it.isISOControl() || it=='\u202e' }.trim().trim('.').take(150).trimEnd('.',' ')

/** One bounded buffer for imports and authenticated downloads. Read through EOF
 * even at the boundary, so the final encrypted segment must authenticate. */
internal fun InputStream.copyAttachment(out: OutputStream, limit: Long): Long {
    require(limit >= 0)
    val buffer = ByteArray(65536)
    var total = 0L
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val remaining = limit - total
        val count = read(buffer, 0, if (remaining < buffer.size) remaining.toInt() + 1 else buffer.size)
        if (count < 0) return total
        if (count == 0 || count > remaining) throw IOException("Некорректный размер вложения")
        out.write(buffer, 0, count)
        total += count
    }
}

internal fun InputStream.copyImport(out: OutputStream, available: Long, reported: Long?, descriptor: Long) {
    val size = descriptor.takeIf { it >= 0 }
    if (size != null && reported != null && size != reported)
        throw IOException("Размер вложения изменился")
    val expected = reported ?: size
    if (expected != null && expected > available) throw IOException("Недостаточно места")
    val copied = copyAttachment(out, expected ?: available)
    if (expected != null && copied != expected) throw IOException("Вложение получено не полностью")
}

internal class CommonStore(context:Context, space:String="common") {
    private val app=context.applicationContext
    private val root=File(app.filesDir,space)
    private val metadata=File(root,"entries").apply { mkdirs() }
    private val dir=File(root,"items").apply { mkdirs() }
    private val prefs=app.getSharedPreferences("feed_flags_"+space,Context.MODE_PRIVATE)
    private fun meta(id:String)=File(metadata,"$id.json")
    fun file(row:CommonItem)=File(File(dir,row.id),row.name)
    fun availableBytes() = (root.usableSpace - 16L * 1024 * 1024).coerceAtLeast(0L)
    fun local(row:CommonItem) = row.isText || file(row).let { it.isFile && it.length() == row.size }
    fun uri(row:CommonItem):Uri=FileProvider.getUriForFile(app,app.packageName+".common",file(row))
    fun rows()=synchronized(publication) { metadata.listFiles().orEmpty() }.filter { it.extension=="json" }.mapNotNull { f ->
        runCatching { CommonItem.parse(f.nameWithoutExtension,f.readBytes()) }.getOrNull()
    }.filterNot { removed(it.id) }.sortedByDescending { it.time }
    fun flag(key:String)=prefs.getBoolean(key,false)
    fun mark(key:String,value:Boolean=true) = synchronized(publication) { prefs.edit().putBoolean(key,value).apply() }
    fun contains(id:String)=meta(id).isFile
    fun canShow(row:CommonItem) = contains(row.id) && !removed(row.id)
    fun write(row:CommonItem) {
        val bytes=row.bytes()
        require(bytes.size<=524288)
        atomic(meta(row.id)){it.write(bytes)}
    }
    // Workers and the activity may hold separate CommonStore instances.
    // Keep network IO outside the lock and serialize only the commit with hide.
    private companion object { val publication = Backup.gate }
    fun atomic(target:File,download:CommonItem? = null,body:(OutputStream)->Unit){
        val parent=checkNotNull(target.parentFile)
        parent.mkdirs()
        val tmp=File.createTempFile("part-", ".tmp",parent)
        try {
            tmp.outputStream().use { file ->
                val out = file.buffered()
                body(out)
                out.flush()
                file.fd.sync()
            }
            synchronized(publication) {
                if (download != null) check(canShow(download))
                check(tmp.renameTo(target))
            }
        } finally { tmp.delete() }
    }
    fun text(value:String) {
        val s=value.trim()
        require(s.isNotEmpty() && s.length<=100000)
        write(CommonItem(UUID.randomUUID().toString(),System.currentTimeMillis(),Build.MODEL.take(100),s,"","text/plain",0))
    }
    fun addUri(uri:Uri,external:Boolean=false) {
        require(uri.scheme=="content" && uri.authority!=null)
        val cr=app.contentResolver
        if(external) {
            require(!uri.authority.orEmpty().startsWith(app.packageName))
            require(app.checkUriPermission(uri,android.os.Process.myPid(),android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION)==PackageManager.PERMISSION_GRANTED)
        }
        val info = runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex))
                    cursor.getLong(sizeIndex).takeIf { it >= 0 } else null
                name to size
            }
        }.getOrNull()
        val name = info?.first ?: runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
        val row=CommonItem(UUID.randomUUID().toString(),System.currentTimeMillis(),Build.MODEL.take(100),"",
            cleanName(name.orEmpty()).ifBlank { "Вложение" },cr.getType(uri)?.take(128)?:"application/octet-stream",0)
        val target=file(row)
        try {
            atomic(target) { out ->
                val descriptor = checkNotNull(cr.openAssetFileDescriptor(uri, "r"))
                val input = try { descriptor.createInputStream() }
                    catch (e: Exception) { descriptor.close(); throw e }
                input.use {
                    it.copyImport(out, availableBytes(), info?.second, descriptor.length)
                    descriptor.parcelFileDescriptor.checkError()
                }
            }
            val thumb=if(!row.media)"" else runCatching {
                val bitmap=preview(target,row.video,480) ?: return@runCatching ""
                val bytes=ByteArrayOutputStream()
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,76,bytes)
                if(bytes.size()>180000)"" else android.util.Base64.encodeToString(bytes.toByteArray(),android.util.Base64.NO_WRAP)
            }.getOrDefault("")
            write(row.copy(size=target.length(),thumb=thumb))
        } catch(e:Exception){ target.delete(); throw e }
    }
    private val deletes=File(root,"deleted").apply {mkdirs()}
    fun removed(id:String)=File(deletes,id).isFile
    fun pending()=deletes.listFiles().orEmpty().filter { it.length()>0 && !it.name.endsWith(".tmp") }.map {it.name}
    fun removeEverywhere(row:CommonItem,send:Boolean) = synchronized(publication) {
        atomic(File(deletes,row.id)){if(send)it.write(1)}
        hide(row)
    }
    fun acknowledge(id:String) = synchronized(publication) {
        atomic(File(deletes,id)){}
    }
    fun hide(row:CommonItem) = synchronized(publication) {
        mark("hide"+row.id)
        if(!row.isText)file(row).delete()
        meta(row.id).delete()
        Unit
    }
}
