package com.speakforme.app.sound

import com.speakforme.app.core.AnchorTrial
import com.speakforme.app.core.Answer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `yesno_trials.jsonl` 的格式 —— 写错了要等老设备升级才暴露，必须钉住。 */
class YesNoStoreTest {

    @Test
    fun a_trial_survives_a_round_trip_including_feature_names_that_contain_a_colon() {
        val t = AnchorTrial(
            truth = true, anchor = "beep", pressed = Answer.YES, t = 42L,
            features = mapOf("head:pitch" to 7.25f, "bs:jawOpen" to 0.21f),
        )
        val back = YesNoStore.parse(YesNoStore.line(t))!!
        assertEquals(true, back.truth)
        assertEquals("beep", back.anchor)
        assertEquals(Answer.YES, back.pressed)
        assertEquals(42L, back.t)
        assertEquals(7.25f, back.features["head:pitch"]!!, 1e-3f)
        assertEquals(0.21f, back.features["bs:jawOpen"]!!, 1e-3f)
    }

    @Test
    fun not_seeing_his_face_is_stored_as_no_features_not_as_zeros() {
        val back = YesNoStore.parse(YesNoStore.line(AnchorTrial(false, "beep", emptyMap())))!!
        assertTrue(back.features.isEmpty())
        assertNull(back.pressed)
    }

    @Test
    fun a_half_written_line_is_skipped_rather_than_thrown() {
        assertNull(YesNoStore.parse("{\"t\":1,\"truth\":tr"))
        assertNull(YesNoStore.parse(""))
    }
}
