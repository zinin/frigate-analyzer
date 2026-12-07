package ru.zinin.frigate.analyzer.core.repository

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.junit.jupiter.SpringExtension
import ru.zinin.frigate.analyzer.core.IntegrationTestBase
import ru.zinin.frigate.analyzer.model.dto.RecordingDto
import ru.zinin.frigate.analyzer.model.persistent.DetectionEntity
import ru.zinin.frigate.analyzer.model.persistent.RecordingEntity
import ru.zinin.frigate.analyzer.service.ObjectTrackerService
import ru.zinin.frigate.analyzer.service.repository.ObjectTrackRepository
import ru.zinin.frigate.analyzer.service.repository.RecordingEntityRepository
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The tracker against a real database on the shape a late backlog has: one parked car seen in every
 * recording of a two-hour outage, the recordings drained newest-first, as `findUnprocessedForUpdate`
 * hands them out. Matching by a window around `last_seen_at` alone — which only moves forward — loses
 * the track every TTL of recording time and announces the same car again each time.
 */
@ExtendWith(SpringExtension::class)
class ObjectTrackerReverseOrderIntegrationTest : IntegrationTestBase() {
    @Autowired
    private lateinit var tracker: ObjectTrackerService

    @Autowired
    private lateinit var tracks: ObjectTrackRepository

    @Autowired
    private lateinit var recordings: RecordingEntityRepository

    @BeforeEach
    fun setUp() {
        runBlocking {
            tracks.deleteAll()
            recordings.deleteAll()
        }
    }

    @Test
    fun `a parked car drained newest-first over two hours stays one track`() {
        runBlocking {
            val newest = Instant.parse("2026-12-03T14:00:00Z")
            // 14:00 back to 12:00 every 10 minutes: four default TTLs (PT30M) of recording time.
            val newTracks =
                (0..12).sumOf { step ->
                    val recording = saveRecording(newest.minus(Duration.ofMinutes(10L * step)))
                    tracker.evaluate(recording, listOf(car(recording.id))).newTracksCount
                }

            assertEquals(1, newTracks, "one car, one notification — however far back the backlog reaches")
            val track = tracks.findAll().toList().single()
            assertEquals(newest.minus(Duration.ofHours(2)), track.creationTimestamp)
            assertEquals(newest, track.lastSeenAt)
        }
    }

    /**
     * Saved because a track's `last_recording_id` references it. Marked processed, so a pipeline running
     * in the same context never picks it up.
     */
    private suspend fun saveRecording(recordTimestamp: Instant): RecordingDto {
        val id = UUID.randomUUID()
        val filePath = "/recordings/$CAMERA/$id.mp4"
        val atZone = recordTimestamp.atZone(ZoneOffset.UTC)
        recordings.save(
            RecordingEntity(
                id = id,
                creationTimestamp = recordTimestamp,
                filePath = filePath,
                fileCreationTimestamp = recordTimestamp,
                camId = CAMERA,
                recordDate = LocalDate.from(atZone),
                recordTime = LocalTime.from(atZone),
                recordTimestamp = recordTimestamp,
                startProcessingTimestamp = recordTimestamp,
                processTimestamp = recordTimestamp,
                processAttempts = 1,
                detectionsCount = 1,
                analyzeTime = 0,
                analyzedFramesCount = 1,
                errorMessage = null,
            ),
        )
        return RecordingDto(
            id = id,
            creationTimestamp = recordTimestamp,
            filePath = filePath,
            fileCreationTimestamp = recordTimestamp,
            camId = CAMERA,
            recordDate = LocalDate.from(atZone),
            recordTime = LocalTime.from(atZone),
            recordTimestamp = recordTimestamp,
            startProcessingTimestamp = recordTimestamp,
            processTimestamp = recordTimestamp,
            processAttempts = 1,
            detectionsCount = 1,
            analyzeTime = 0,
            analyzedFramesCount = 1,
            errorMessage = null,
        )
    }

    private fun car(recordingId: UUID) =
        DetectionEntity(
            id = UUID.randomUUID(),
            creationTimestamp = null,
            recordingId = recordingId,
            detectionTimestamp = null,
            frameIndex = 0,
            model = "yolo",
            classId = 2,
            className = "car",
            confidence = 0.9f,
            x1 = 100f,
            y1 = 100f,
            x2 = 300f,
            y2 = 300f,
        )

    private companion object {
        const val CAMERA = "reverse-cam"
    }
}
