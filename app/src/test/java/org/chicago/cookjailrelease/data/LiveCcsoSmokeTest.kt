package org.chicago.cookjailrelease.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in live integration test against the real Cook County Sheriff's Office discharge board.
 * Run via: ./gradlew testDebugUnitTest -DrunLiveCcsoTest=true
 */
class LiveCcsoSmokeTest {

    @Test
    fun liveCookCountyDischargeBoard_parsesCleanlyEndToEnd() = runTest {
        assumeTrue(
            "Skipping live network smoke test unless -DrunLiveCcsoTest=true is set",
            java.lang.Boolean.getBoolean("runLiveCcsoTest")
        )

        val repo = DischargeRepository(persistence = InMemoryObservationPersistence())
        val result = repo.fetchFullQueueSnapshot()
        assertTrue("Expected live fetch success, got: ${result.exceptionOrNull()}", result.isSuccess)

        val snap = result.getOrThrow()
        println(
            "LIVE CCSO SMOKE: pages=${snap.totalPagesFetched}, total=${snap.records.size}, " +
                "imminent=${snap.statistics.imminentCount}, reviewing=${snap.statistics.activeProcessingCount}, " +
                "noGo=${snap.statistics.noGoHoldCount}, discharged=${snap.statistics.dischargedOnBoardCount}, " +
                "syncMs=${snap.syncDurationMs}, boardClock=${snap.officialBoardTimestamp}"
        )
        assertTrue("Expected at least 1 page fetched", snap.totalPagesFetched >= 1)
    }
}
