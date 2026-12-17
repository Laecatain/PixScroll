package com.example.reader.ui.classification

import com.example.reader.data.classification.ClassificationLabel
import com.example.reader.data.classification.ClassificationState
import com.example.reader.data.classification.FixedLabelCorrection
import com.example.reader.data.classification.OpenLabelDecision
import com.example.reader.data.classification.PersonGroup
import com.example.reader.data.classification.VideoClassification
import com.example.reader.data.classification.VideoIdentity
import com.example.reader.data.classification.VideoStamp
import com.example.reader.data.model.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ClassificationFiltersTest {
    @Test fun `filters preserve order and respect edits, rejected aliases and explicit empty groups`() {
        val group = PersonGroup.local()
        val ids = listOf("C", "A", "B").map { VideoIdentity(it, VideoStamp("$it.mp4", "/$it.mp4", 1, 1)) }
        val hd = ClassificationLabel.HD
        val saved = ClassificationState(
            classifications = ids.associate { it.mediaKey to VideoClassification(it, setOf(hd), setOf(group)) },
            corrections = mapOf(ids[0] to FixedLabelCorrection(setOf(hd))),
            personCorrections = mapOf(ids[1] to emptySet()),
            openLabelDecisions = mapOf(
                ids[0] to setOf(OpenLabelDecision("Sky", "Blue"), OpenLabelDecision("Peak", "Hill")),
                ids[1] to setOf(OpenLabelDecision("Sky", "Blue"), OpenLabelDecision("Lake", "BLUE"),
                    OpenLabelDecision("Hill", null)),
                ids[2].copy(stamp = ids[2].stamp.copy(size = 2)) to setOf(OpenLabelDecision("Sky", "Blue")),
            ),
        )
        val rows = ids.map { id ->
            MediaItem(null, id.stamp.name, "video/mp4", 1, 1, id.stamp.path) to saved.classificationFor(id)!!
        }
        fun filter(
            fixed: Set<ClassificationLabel> = emptySet(), open: Set<String> = emptySet(),
            person: PersonGroup? = null, name: String = "",
        ) = filterClassificationRows(rows, saved, fixed, open, person, name)
        assertSame(rows, filter(name = "  "))
        assertEquals(listOf(rows[0], rows[2]), filter(person = group))
        assertEquals(listOf(rows[1], rows[2]), filter(fixed = setOf(hd)))
        assertEquals(rows.take(2), filter(open = setOf("blue")))
        assertEquals(rows.take(1), filter(open = setOf("blue", "hill")))
        assertEquals(listOf(rows[1]), filter(setOf(hd), setOf("blue"), name = " a.MP4 "))
        assertEquals(emptyList<Any>(), filter(open = setOf("sky")))
    }
}
