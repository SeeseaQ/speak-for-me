package com.speakforme.app.sound

import com.speakforme.app.core.AnchorTrial
import com.speakforme.app.core.Rhythm
import com.speakforme.app.core.VoiceOwner
import com.speakforme.app.core.VoiceSample
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceProfileStoreTest {

    @Test
    fun sample_round_trips() {
        val e = FloatArray(1024) { it / 1024f }
        val line = VoiceProfileStore.line(VoiceOwner.Label.HIS, VoiceSample(e, Rhythm(2, 640)), 123L)
        val (label, s) = VoiceProfileStore.parse(line)!!
        assertEquals(VoiceOwner.Label.HIS, label)
        assertArrayEquals(e, s.embedding, 0f)
        assertEquals(2, s.rhythm!!.pulses)
        assertEquals(640, s.rhythm!!.voicedMs)
    }

    @Test
    fun sample_without_embedding_round_trips() {
        val line = VoiceProfileStore.line(VoiceOwner.Label.NOT_HIS, VoiceSample(null, Rhythm(5, 2400)), 1L)
        val (label, s) = VoiceProfileStore.parse(line)!!
        assertEquals(VoiceOwner.Label.NOT_HIS, label)
        assertNull(s.embedding)
    }

    @Test
    fun bad_line_is_skipped() {
        assertNull(VoiceProfileStore.parse("{\"label\":\"WHO\"}"))
        assertNull(VoiceProfileStore.parse("{半行"))
    }

    @Test
    fun trial_owner_round_trips_and_old_lines_still_read() {
        val t = AnchorTrial(true, "beep", mapOf("pitch:one" to 1f), owner = 0.82f)
        assertEquals(0.82f, YesNoStore.parse(YesNoStore.line(t))!!.owner!!, 1e-3f)
        // 10-10 之前存下的行没有 owner —— 照样读得出
        assertNull(YesNoStore.parse("{\"t\":1,\"anchor\":\"beep\",\"truth\":true,\"f\":\"\"}")!!.owner)
    }
}
