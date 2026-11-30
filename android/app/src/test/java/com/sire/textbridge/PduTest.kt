package com.sire.textbridge
import org.junit.Test
import java.io.File
class PduTest {
    @Test fun writePdu() {
        val img = ByteArray(5000) { (it % 251).toByte() }
        File("/tmp/test1.pdu").writeBytes(MmsPdu.sendReq(listOf("+1 (555) 123-4567", "5559876543"), "Hello from the PC, cafe", img to "image/jpeg"))
        File("/tmp/test2.pdu").writeBytes(MmsPdu.sendReq(listOf("5551234567"), "Just text in a group", null))
    }
}
