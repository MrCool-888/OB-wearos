package com.openbubbles.wear.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class TransportPresentationTest {
    @Test fun knownTransportLabelsAreHumanReadable() {
        assertEquals("RCS", transportDisplayName("RCS"))
        assertEquals("SMS", transportDisplayName("SMS"))
        assertEquals("MMS", transportDisplayName("MMS"))
        assertEquals("iMessage", transportDisplayName("iMessage"))
        assertEquals(null, transportDisplayName(null))
    }

    @Test fun outgoingColorsKeepBlueImessageAndSeparateGoogleAndCarrierMessaging() {
        assertEquals(Color(0xFF0066CC), outgoingBubbleColor("iMessage"))
        assertEquals(Color(0xFF168552), outgoingBubbleColor("RCS"))
        assertEquals(Color(0xFF087E8B), outgoingBubbleColor("SMS"))
        assertEquals(Color(0xFF087E8B), outgoingBubbleColor("MMS"))
        assertEquals(outgoingBubbleColor("iMessage"), outgoingBubbleColor(null))
    }
}
