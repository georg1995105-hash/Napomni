package pro.veor.d3reminder

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject

class CommonTest {
    @Test fun localRoundTrip() {
        val c:Context=InstrumentationRegistry.getInstrumentation().targetContext
        val s=CommonStore(c)
        val text="https://example.org/"+UUID.randomUUID()
        s.text(text)
        val row=CommonStore(c).rows().single { it.text==text }
        assertEquals(row,CommonItem.parse(row.id,row.bytes()))
        s.hide(row)
        assertFalse(s.contains(row.id))
        val f=row.copy(id=UUID.randomUUID().toString(),text="",name="test.bin",mime="application/octet-stream",size=4L)
        val content=byteArrayOf(1,2,3,4)
        s.atomic(s.file(f)){it.write(content)}
        s.write(f)
        assertArrayEquals(content,c.contentResolver.openInputStream(s.uri(f))!!.use {it.readBytes()})
        try { s.atomic(s.file(f)){it.write(0);throw IOException()} }catch(_:IOException){}
        assertArrayEquals(content,s.file(f).readBytes())
        assertTrue(runCatching { CommonItem.parse(f.id,f.copy(name="../test.bin").bytes()) }.isFailure)
        s.hide(f)
    }

    @Test fun importPreviewAndExport(){
        val c:Context=InstrumentationRegistry.getInstrumentation().targetContext
        val s=CommonStore(c)
        val f=CommonItem(UUID.randomUUID().toString(),1L,"qa","","camera.png","image/png",0L)
        val image=android.graphics.Bitmap.createBitmap(320,180,android.graphics.Bitmap.Config.ARGB_8888)
        image.eraseColor(android.graphics.Color.BLUE)
        s.atomic(s.file(f)){image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
        s.addUri(s.uri(f))
        val row=s.rows().first {it.name=="camera.png"}
        assertTrue(row.media)
        assertTrue(row.thumb.isNotEmpty())
        assertArrayEquals(s.file(f).readBytes(),s.file(row).readBytes())
        s.hide(row)
        s.hide(f)
    }

    @Test fun boundedCopyAndConfirmedProgress() {
        val out = java.io.ByteArrayOutputStream()
        val input = java.io.ByteArrayInputStream(ByteArray(200000))
        assertTrue(runCatching { input.copyAttachment(out, 5) }.exceptionOrNull() is IOException)
        assertEquals(199994, input.available())
        assertEquals(0, out.size())
        assertEquals(0L, byteArrayOf().inputStream().copyAttachment(out, 0))
        assertEquals(65536L, ByteArray(65536).inputStream().copyAttachment(out, 65536))
        for ((reported, descriptor) in listOf(5L to -1L, 3L to 5L, 2L to -1L, null to 5L)) {
            assertTrue(runCatching {
                ByteArray(3).inputStream().copyImport(out, 10, reported, descriptor)
            }.exceptionOrNull() is IOException)
        }
        ByteArray(3).inputStream().copyImport(out, 3, 3, 3)
        ByteArray(3).inputStream().copyImport(out, 3, null, -1)
        val success = androidx.work.WorkInfo.State.SUCCEEDED
        assertEquals("Синхронизировано", syncStatus(false, null, success))
        assertNotEquals("Синхронизировано", syncStatus(false, null, null))
        assertNotEquals("Синхронизировано", syncStatus(false, null, androidx.work.WorkInfo.State.CANCELLED))
        assertNotEquals("Синхронизировано", syncStatus(false, 1, success))
        assertNotEquals("Синхронизировано", syncStatus(true, null, success))
        assertEquals("Синхронизация…", syncStatus(false, 1, androidx.work.WorkInfo.State.RUNNING))
        for (state in listOf(androidx.work.WorkInfo.State.ENQUEUED, androidx.work.WorkInfo.State.BLOCKED)) {
            assertNotEquals("Синхронизация…", syncStatus(false, 0, state))
            assertNotEquals("Синхронизировано", syncStatus(false, 1, state))
        }
    }

    @Test fun encryptedTwoDevicesAndReconnect(){
        val c:Context=InstrumentationRegistry.getInstrumentation().targetContext
        val cloud=mutableMapOf<String,ByteArray>()
        var listing: String? = null
        var listCode = 207
        var putCode = 201
        var deleteCode = 200
        var deletes = 0
        val client=OkHttpClient.Builder().addInterceptor { chain->
            val req=chain.request()
            val path=req.url.encodedPath
            val out=when(req.method){
                "PROPFIND"->(listing ?: "<multistatus>"+cloud.keys.joinToString(""){"<href>$it</href>"}+"</multistatus>").toByteArray()
                "PUT"->{
                    val buffer=okio.Buffer()
                    checkNotNull(req.body).writeTo(buffer)
                    cloud[path]=buffer.readByteArray()
                    byteArrayOf()
                }
                "DELETE"->{
                    deletes++
                    val key=path.removeSuffix(".entry")
                    if (deleteCode == 200) {
                        cloud.remove(key+".entry")
                        cloud.remove(key+".data")
                        cloud[key+".gone"]=byteArrayOf(1)
                    }
                    byteArrayOf()
                }
                "GET"->checkNotNull(cloud[path])
                else->throw IOException()
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(when (req.method) {
                "PROPFIND" -> listCode
                "PUT" -> if (path.endsWith(".data")) putCode else 201
                "DELETE" -> deleteCode
                else -> 200
            }).message("OK").body(out.toResponseBody()).build()
        }.build()
        val cfg=JSONObject().put("url","https://example.invalid/feed/").put("user","qa")
            .put("password","synthetic").put("key",CommonAccount.randomKey())
        val service = Dav(JSONObject(cfg.toString()).put("url","https://example.invalid/nap-feed-v1/"),client)
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(android.util.Base64.decode(cfg.getString("key"), android.util.Base64.NO_WRAP))
            .take(12).joinToString("") { "%02x".format(it) }
        val testId = UUID.randomUUID().toString()
        val entry = "/nap-feed-v1/nap-$hash-$testId.entry"
        val compact = """<multistatus xmlns="DAV:"><response><href>$entry</href></response></multistatus>"""
        listing = compact
        assertEquals(setOf(testId), service.list())
        listCode = 200
        assertTrue(runCatching { service.list() }.isFailure)
        listCode = 207
        for (bad in listOf(
            compact.replace("/nap-feed-v1/", "/other/"),
            compact.replace("</response>", "<propstat/></response>"),
            compact.replace("</response>", "<status>HTTP/1.1 403 Forbidden</status></response>"),
            compact.replace("</multistatus>", "<response><href>$entry</href><status>HTTP/1.1 200 OK</status></response></multistatus>"),
            compact.replace("</href>", "</href><href>$entry</href>"),
            compact.dropLast(4)
        )) {
            listing = bad
            assertTrue(runCatching { service.list() }.isFailure)
        }
        val intact = CommonStore(c, UUID.randomUUID().toString())
        val original = CommonItem(testId, 10L, "qa", "", "retain.bin", "application/octet-stream", 3)
        intact.atomic(intact.file(original)) { it.write(byteArrayOf(1,2,3)) }
        intact.write(original)
        for (error in listOf("HTTP/1.1 403 Forbidden", "<![CDATA[Denied]]>")) {
            listing = compact.replace(".entry", ".gone").replace("</response>", error + "</response>")
            assertTrue(runCatching { service.sync(c, intact) { false } }.isFailure)
            assertTrue(intact.canShow(original))
            assertArrayEquals(byteArrayOf(1,2,3), intact.file(original).readBytes())
        }
        listing = null
        val phone=CommonStore(c,UUID.randomUUID().toString())
        val tablet=CommonStore(c,UUID.randomUUID().toString())
        val dav=Dav(cfg,client)
        phone.text("Synthetic private item")
        val item=CommonItem(UUID.randomUUID().toString(),10L,"qa","","media.bin","application/octet-stream",150000)
        val bin=ByteArray(150000){(it%251).toByte()}
        phone.atomic(phone.file(item)){it.write(bin)}
        phone.write(item)
        for (code in listOf(202, 207)) {
            putCode = code
            assertTrue(runCatching { dav.sync(c,phone){false} }.isFailure)
            assertTrue(cloud.keys.any { it.endsWith(item.id + ".data") })
            assertFalse(cloud.keys.any { it.endsWith(item.id + ".entry") })
            cloud.clear()
        }
        putCode = 201
        dav.sync(c,phone){false}
        assertEquals(3,cloud.size)
        assertFalse(cloud.values.any {String(it).contains("Synthetic private item")})
        dav.sync(c,tablet){false}
        assertEquals(2,tablet.rows().size)
        assertFalse(tablet.file(item).exists())
        assertTrue(tablet.canShow(item))
        assertFalse(tablet.local(item))
        dav.fetch(item,tablet)
        assertArrayEquals(bin,tablet.file(item).readBytes())
        for (size in listOf(0L, item.size-1, item.size+1)) {
            assertTrue(runCatching { dav.fetch(item.copy(size=size),tablet) }.isFailure)
            assertArrayEquals(bin,tablet.file(item).readBytes())
        }
        assertFalse(tablet.local(item.copy(size=item.size+1)))
        val path = cloud.keys.single { it.endsWith(item.id + ".entry") }
        val gone = path.removeSuffix(".entry") + ".gone"
        listing = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>$path</D:href>
            <D:displayname>$gone</D:displayname>
            <D:propstat><D:prop/><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
            <D:response><D:href>/other/${gone.substringAfterLast('/')}</D:href>
            <D:status>HTTP/1.1 200 OK</D:status></D:response></D:multistatus>"""
        dav.sync(c,tablet){false}
        assertArrayEquals(bin, tablet.file(item).readBytes())
        listing = "<multistatus><href>$gone</href><href>$path</href></multistatus>"
        assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
        listing = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>$gone</D:href>
            <D:status>HTTP/1.1 404 Not Found</D:status></D:response></D:multistatus>"""
        assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
        assertArrayEquals(bin, tablet.file(item).readBytes())
        listing = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/feed/</D:href>
            <D:status>HTTP/1.1 200 OK</D:status></D:response>
            <D:response><D:href>$gone</D:href></D:response></D:multistatus>"""
        assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
        assertArrayEquals(bin, tablet.file(item).readBytes())
        val validResponse = "<response><href>/feed/</href><status>HTTP/1.1 200 OK</status></response>"
        val marker = "<href>$gone</href>"
        for (mixed in listOf(marker + validResponse, validResponse + marker)) {
            listing = "<multistatus>$mixed</multistatus>"
            assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
            assertArrayEquals(bin, tablet.file(item).readBytes())
        }
        listing = """<D:multistatus xmlns:D="DAV:">$marker</D:multistatus>"""
        assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
        assertArrayEquals(bin, tablet.file(item).readBytes())
        for (status in listOf("x 200", "HTTP/1.1 202 Accepted", "HTTP/1.1 207 Multi-Status")) {
            listing = "<multistatus><response><href>$gone</href><status>$status</status></response></multistatus>"
            assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
            assertArrayEquals(bin, tablet.file(item).readBytes())
        }
        listCode = 202
        listing = "<multistatus><href>$gone</href></multistatus>"
        assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
        assertArrayEquals(bin, tablet.file(item).readBytes())
        listCode = 200
        listing = "<multistatus><href>$gone</href>"
        assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
        assertArrayEquals(bin, tablet.file(item).readBytes())
        listing = null
        tablet.text("reply")
        dav.sync(c,tablet){false}
        dav.sync(c,phone){false}
        dav.sync(c,phone){false}
        assertEquals(3,phone.rows().size)
        assertTrue(phone.rows().any {it.text=="reply"})
        assertEquals(4,cloud.size)
        tablet.removeEverywhere(item,true)
        assertFalse(tablet.canShow(item))
        assertFalse(tablet.file(item).exists())
        assertEquals(listOf(item.id),tablet.pending())
        for (code in listOf(202, 207)) {
            deleteCode = code
            assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
            assertEquals(listOf(item.id), tablet.pending())
            assertTrue(cloud.containsKey(path))
        }
        deleteCode = 200
        dav.sync(c,tablet){false}
        tablet.removeEverywhere(item, true)
        dav.sync(c,tablet){false}
        assertEquals(3, deletes)
        assertTrue(tablet.pending().isEmpty())
        assertFalse(cloud.keys.any { it.contains(item.id) && !it.endsWith(".gone") })
        dav.sync(c,phone){false}
        assertFalse(phone.file(item).exists())
        assertFalse(phone.contains(item.id))
        assertEquals(2,phone.rows().size)
        dav.sync(c,tablet){false}
        assertEquals(2,tablet.rows().size)

        val space = UUID.randomUUID().toString()
        val reader = CommonStore(c,space)
        val remover = CommonStore(c,space)
        reader.write(item)
        assertTrue(runCatching {
            reader.atomic(reader.file(item), item) { out ->
                out.write(bin)
                remover.removeEverywhere(item, false)
            }
        }.isFailure)
        assertFalse(reader.canShow(item))
        assertFalse(reader.file(item).exists())
        assertFalse(reader.contains(item.id))
        assertTrue(runCatching { dav.fetch(item,reader) }.isFailure)

        val broken = item.copy(id=UUID.randomUUID().toString(), size=1)
        val valid = item.copy(id=UUID.randomUUID().toString(), size=3)
        tablet.write(broken)
        tablet.atomic(tablet.file(valid)){ it.write(byteArrayOf(1,2,3)) }
        tablet.write(valid)
        assertTrue(runCatching { dav.sync(c,tablet){false} }.isFailure)
        assertTrue(cloud.keys.any { it.endsWith(valid.id + ".entry") })
        assertFalse(cloud.keys.any { it.contains(broken.id) })
    }
}
