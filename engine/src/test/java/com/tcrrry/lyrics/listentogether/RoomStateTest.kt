package com.tcrrry.lyrics.listentogether

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomStateTest {
    @Test fun projectsAcrossTransportAndBufferingWithoutOvershooting() {
        assertEquals(12_750L, RoomState.project(10_000L, 30_000L, 5_000L, 7_750L, true, 1.0))
        assertEquals(10_000L, RoomState.project(10_000L, 30_000L, 5_000L, 7_750L, false, 1.0))
        assertEquals(30_000L, RoomState.project(29_000L, 30_000L, 5_000L, 6_500L, true, 1.5))
        assertEquals(10_000L, RoomState.project(10_000L, 30_000L, 5_000L, 4_990L, true, 1.0))
    }

    @Test fun inactiveRoomDoesNotCoerceJsonNullToASong() {
        val state = RoomState(JSONObject("""{"rev":1,"song":null,"at":12345,"playing":false}"""))
        assertNull(state.song)
        assertFalse(state.playing)
    }

    @Test fun parsesGroupControlCommandFlags() {
        val state = RoomState(
            JSONObject("""{"rev":2,"epoch":4,"seekRev":1,"origin":"control","command":"seek","song":"17112233","position":12000,"duration":240000,"at":99999,"playing":true,"rate":1}"""),
        )
        assertTrue(state.controlled)
        assertTrue(state.preciseControl)
        assertEquals(4L, state.epoch)
        assertEquals(1L, state.seekRevision)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOpaqueLocalLibraryIds() {
        RoomState(JSONObject("""{"rev":1,"song":"i.local","at":12345}"""))
    }
}
