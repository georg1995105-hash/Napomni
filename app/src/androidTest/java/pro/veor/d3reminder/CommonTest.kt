package pro.veor.d3reminder

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.io.IOException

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
}
