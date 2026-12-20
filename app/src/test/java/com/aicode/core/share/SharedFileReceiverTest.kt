package com.aicode.core.share

import android.net.Uri
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedFileReceiverTest {

    private fun uri(): Uri = mockk(relaxed = true)

    @Test
    fun `submit then take returns request and clears pending`() {
        val receiver = SharedFileReceiver()
        val image = uri()
        receiver.submit(SharedFileRequest(images = listOf(image), text = "hello"))

        val taken = receiver.take()
        assertEquals(listOf(image), taken?.images)
        assertEquals("hello", taken?.text)
        assertNull(receiver.take())
        assertNull(receiver.pending.value)
    }

    @Test
    fun `take returns null when nothing pending`() {
        val receiver = SharedFileReceiver()
        assertNull(receiver.take())
    }

    @Test
    fun `consecutive submits merge and take returns merged request`() {
        val receiver = SharedFileReceiver()
        val image = uri()
        val file = uri()

        receiver.submit(SharedFileRequest(images = listOf(image), text = "first"))
        receiver.submit(SharedFileRequest(files = listOf(file), text = "second"))

        val taken = receiver.take()
        assertEquals(listOf(image), taken?.images)
        assertEquals(listOf(file), taken?.files)
        assertEquals("first\n\nsecond", taken?.text)
        assertNull(receiver.take())
    }

    @Test
    fun `take only clears the snapshot so later submits remain`() {
        val receiver = SharedFileReceiver()
        val first = uri()
        val second = uri()

        receiver.submit(SharedFileRequest(files = listOf(first)))
        assertEquals(listOf(first), receiver.take()?.files)

        receiver.submit(SharedFileRequest(files = listOf(second)))
        assertEquals(listOf(second), receiver.take()?.files)
    }
}
